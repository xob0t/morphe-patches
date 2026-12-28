package app.avito.blacklist;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Opt-in, rate-limited background resolver that fetches Avito offer cards
 * ({@code GET https://app.avito.ru/api/1/card/items/{offerId}}) to obtain the
 * seller's {@code userKey} when a search or home feed omits it.
 *
 * <p>Request volume is minimized through layered controls:
 * <ul>
 *   <li>Only active when explicitly enabled in Morphe settings (off by default).</li>
 *   <li>Reuses Avito's own {@code OkHttpClient} (session, headers, TLS, HTTP/2 pool, zstd).</li>
 *   <li>Persistent disk + memory LRU cache ({@code offerId -> userKey}) loaded asynchronously
 *       off the UI thread so an offer is never fetched twice across scrolls or restarts.</li>
 *   <li>Per-RecyclerView viewport-windowed queue replacement: only offers currently on screen
 *       plus {@code N} lookahead rows stay queued; scrolled-past offers are dropped before
 *       starting, and nested carousels cannot clobber the main feed's window.</li>
 *   <li>Bounded concurrency (max 2 workers) + polite pacing (~220ms between starts).</li>
 *   <li>Persisted 429 / 439 / captcha circuit breaker (10-minute cooldown, fail-open).</li>
 * </ul>
 */
@SuppressWarnings("unused")
public final class SellerIdFetcher {

    private static final String TAG = "AvitoBlacklistFetch";
    private static final String CACHE_FILE_NAME = "avito_blacklist_seller_cache.tsv";
    private static final String KEY_COOLDOWN_UNTIL = "seller_fetch_cooldown_until";

    private static final int CACHE_LIMIT = 4000;
    private static final int NEGATIVE_CACHE_LIMIT = 512;
    private static final long NEGATIVE_CACHE_TTL_MS = 5 * 60 * 1000L;

    private static final int MAX_CONCURRENCY = 2;
    private static final long MIN_REQUEST_INTERVAL_MS = 220L;
    private static final long RATE_LIMIT_COOLDOWN_MS = 10 * 60 * 1000L;
    private static final long ERROR_BURST_COOLDOWN_MS = 60 * 1000L;
    private static final int ERROR_BURST_THRESHOLD = 3;
    private static final long CACHE_FLUSH_DELAY_MS = 3000L;
    private static final long DISK_LOAD_WAIT_MS = 1500L;
    private static final int MAX_PRIMARY_KEY_INSPECTIONS = 5;

    private static final Pattern USER_KEY_QUERY_PATTERN =
            Pattern.compile("[?&](?:userKey|sellerHash)=([0-9a-fA-F]{16,64})(?:&|#|$)");
    private static final Pattern USER_PROFILE_PATH_PATTERN =
            Pattern.compile("/user/([0-9a-fA-F]{16,64})(?:/|\\?|#|$)");
    private static final Pattern API_KEY_QUERY_PATTERN =
            Pattern.compile("[?&]key=([^&#]+)");

    private static final int MAX_CARD_JSON_CHARS = 4 * 1024 * 1024;
    private static final String[] DIRECT_KEY_FIELDS = {
            "userHash", "userHashId", "sellerHashId", "hashUserId", "userKey", "user_key"
    };
    private static final String[] LINK_KEY_FIELDS = {
            "link", "uri", "profileDeeplink", "publicProfileDeeplink",
            "deeplink", "profileUrl", "profileURL"
    };
    private static final String[] EXPLICIT_SELLER_NAME_FIELDS = {
            "sellerName", "name", "displayName"
    };
    private static final String[] ITEM_ID_FIELDS = {
            "itemId", "advertId", "offerId", "iid"
    };
    private static final String[] NESTED_ITEM_CONTAINERS = {
            "item", "advert", "offer", "analytics"
    };
    private static final String[] SELLER_NAME_SUBOBJECTS = {
            "info", "content", "params"
    };
    private static final String[] BEDUIN_SELLER_BLOCKS = {
            "sellerBottomBlock", "sellerInfoBottom", "sellerTop", "sellerTopBlock",
            "sellerBlock", "seller", "sellerProfile", "sellerInfo",
            "sellerStatusBlock", "employerBlock", "companyBlock"
    };
    private static final int MAX_BEDUIN_PARAM_DEPTH = 6;
    private static final int MAX_BEDUIN_PARAM_NODES = 600;
    private static final int MAX_BEDUIN_COMPONENT_NODES = 2500;

    public static final class SellerIdentity {
        public final String userKey;
        public final String sellerName;

        public SellerIdentity(String userKey, String sellerName) {
            this.userKey = userKey;
            this.sellerName = sellerName;
        }
    }

    public interface SingleCallback {
        void onResult(SellerIdentity identity);
    }

    private static final class WindowEntry {
        final WeakReference<Object> sourceRef;
        final List<String> offerIds;

        WindowEntry(Object sourceKey, List<String> offerIds) {
            this.sourceRef = new WeakReference<>(sourceKey);
            this.offerIds = offerIds;
        }
    }

    // --- Captured OkHttpClient & cached public-API reflection handles ---
    private static final ThreadLocal<Boolean> IN_OWN_CALL = new ThreadLocal<>();
    private static final Object CLIENT_LOCK = new Object();
    private static volatile boolean captureDone;
    private static volatile Object apiClient;
    private static boolean apiClientPrimary;
    private static int primaryInspectCount;
    private static volatile String capturedApiKey;

    private static final Object OKHTTP_LOCK = new Object();
    private static volatile boolean okHttpHandlesReady;
    private static volatile Method requestUrlMethod;
    private static Constructor<?> requestBuilderCtor;
    private static Method requestBuilderUrlMethod;
    private static Method requestBuilderBuildMethod;
    private static Method clientNewCallMethod;
    private static Method callExecuteMethod;
    private static Method responseCodeMethod;
    private static Method responseBodyMethod;
    private static Method responseRequestMethod;
    private static Method responseCloseMethod;
    private static Method responseBodyStringMethod;

    // --- Cache state (memory-only on UI thread, disk I/O serialized on diskExecutor) ---
    private static final Object CACHE_LOCK = new Object();
    private static final Object DISK_LOCK = new Object();
    private static volatile boolean diskLoaded;
    private static final AtomicBoolean diskLoadStarted = new AtomicBoolean(false);
    private static final CountDownLatch diskLoadLatch = new CountDownLatch(1);
    private static final LinkedHashMap<String, SellerIdentity> cache =
            new LinkedHashMap<String, SellerIdentity>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SellerIdentity> eldest) {
                    return size() > CACHE_LIMIT;
                }
            };
    private static final Map<String, Long> negativeCache = new HashMap<>();
    private static final AtomicBoolean flushScheduled = new AtomicBoolean(false);

    // --- Queue, per-source windows, in-flight coalescing & rate-limiting state ---
    private static final Object QUEUE_LOCK = new Object();
    private static final List<WindowEntry> activeWindows = new ArrayList<>();
    private static final ArrayDeque<String> pendingQueue = new ArrayDeque<>();
    private static final Set<String> inFlight = new HashSet<>();
    private static final Map<String, List<SingleCallback>> pendingSingleCallbacks = new HashMap<>();
    private static int activeWorkers = 0;

    private static final Object PACE_LOCK = new Object();
    private static long nextAllowedStartMs = 0L;

    private static final AtomicInteger consecutiveErrors = new AtomicInteger(0);
    private static volatile long cooldownUntilMs = -1L;

    private static volatile ExecutorService workerExecutor;
    private static volatile ExecutorService singleExecutor;
    private static volatile ExecutorService diskExecutor;
    private static volatile Handler mainHandler;
    private static volatile Context appContext;

    private SellerIdFetcher() {
    }

    // ---------------------------------------------------------------------
    // OkHttpClient capture hook (called from patched OkHttpClient.newCall)
    // ---------------------------------------------------------------------

    /**
     * Entry hook injected at {@code okhttp3.OkHttpClient.newCall(Request)}.
     * Captures Avito's primary {@code app.avito.ru/api/} client so our card
     * fetches inherit Avito's real headers, {@code f} fingerprint, cookies,
     * TLS/HTTP2 stack, and zstd decompression transparently.
     *
     * <p>Once the primary client (and optional {@code key} query parameter, if
     * present on the initial request URL) has been inspected, {@link #captureDone}
     * flips to {@code true} and every subsequent call is a single volatile read.
     */
    public static void onNewCall(Object client, Object request) {
        if (captureDone || client == null || request == null || Boolean.TRUE.equals(IN_OWN_CALL.get())) {
            return;
        }
        try {
            Method urlMethod = resolveRequestUrlMethod();
            if (urlMethod == null) {
                return;
            }
            Object urlObj = urlMethod.invoke(request);
            if (urlObj == null) {
                return;
            }
            String url = urlObj.toString();
            if (!url.startsWith("https://app.avito.ru/api/")) {
                return;
            }
            if (url.contains("clickstream") || url.contains("telemetry") || url.contains("metrics")) {
                return;
            }
            boolean isPrimary = url.contains("/api/11/items")
                    || url.contains("/api/3/main/items")
                    || url.contains("/api/1/card/items/")
                    || url.contains("/api/1/main/navigation");
            synchronized (CLIENT_LOCK) {
                if (captureDone) {
                    return;
                }
                if (isPrimary) {
                    apiClient = client;
                    apiClientPrimary = true;
                    primaryInspectCount++;
                    if (capturedApiKey == null) {
                        Matcher keyMatcher = API_KEY_QUERY_PATTERN.matcher(url);
                        if (keyMatcher.find()) {
                            capturedApiKey = keyMatcher.group(1);
                        }
                    }
                    if (capturedApiKey != null || primaryInspectCount >= MAX_PRIMARY_KEY_INSPECTIONS) {
                        captureDone = true;
                    }
                } else if (!apiClientPrimary && apiClient == null) {
                    apiClient = client;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Method resolveRequestUrlMethod() {
        Method m = requestUrlMethod;
        if (m != null) {
            return m;
        }
        try {
            Class<?> reqCls = Class.forName("okhttp3.Request");
            m = reqCls.getMethod("url");
            requestUrlMethod = m;
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean ensureOkHttpHandles() {
        if (okHttpHandlesReady) {
            return true;
        }
        synchronized (OKHTTP_LOCK) {
            if (okHttpHandlesReady) {
                return true;
            }
            try {
                Class<?> requestCls = Class.forName("okhttp3.Request");
                Class<?> builderCls = Class.forName("okhttp3.Request$Builder");
                Class<?> clientCls = Class.forName("okhttp3.OkHttpClient");
                Class<?> callCls = Class.forName("okhttp3.Call");
                Class<?> responseCls = Class.forName("okhttp3.Response");
                Class<?> responseBodyCls = Class.forName("okhttp3.ResponseBody");

                requestUrlMethod = requestCls.getMethod("url");
                requestBuilderCtor = builderCls.getConstructor();
                requestBuilderUrlMethod = builderCls.getMethod("url", String.class);
                requestBuilderBuildMethod = builderCls.getMethod("build");
                clientNewCallMethod = clientCls.getMethod("newCall", requestCls);
                callExecuteMethod = callCls.getMethod("execute");
                responseCodeMethod = responseCls.getMethod("code");
                responseBodyMethod = responseCls.getMethod("body");
                responseRequestMethod = responseCls.getMethod("request");
                responseCloseMethod = responseCls.getMethod("close");
                responseBodyStringMethod = responseBodyCls.getMethod("string");

                okHttpHandlesReady = true;
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    // ---------------------------------------------------------------------
    // Cache API (memory-only on callers; disk I/O runs asynchronously)
    // ---------------------------------------------------------------------

    /** Returns the cached seller {@code userKey} for {@code offerId}, or null. */
    public static String getCachedUserKey(String offerId) {
        SellerIdentity id = getCached(offerId);
        return id == null ? null : id.userKey;
    }

    /** Returns the cached seller display name for {@code offerId}, or null. */
    public static String getCachedSellerName(String offerId) {
        SellerIdentity id = getCached(offerId);
        return id == null ? null : id.sellerName;
    }

    public static SellerIdentity getCached(String offerId) {
        if (offerId == null || offerId.isEmpty()) {
            return null;
        }
        ensureDiskCacheLoadedAsync();
        synchronized (CACHE_LOCK) {
            return cache.get(offerId);
        }
    }

    /**
     * Records a known {@code offerId -> (userKey, sellerName)} mapping in memory
     * and schedules an asynchronous disk flush. Called both from our own card
     * fetches and opportunistically when SERP or {@code AdvertDetails} already
     * gave us the seller id for free while seller-ID fetching is enabled.
     */
    public static void remember(String offerId, String userKey, String sellerName) {
        if (offerId == null || offerId.isEmpty() || !isHexUserKey(userKey)) {
            return;
        }
        ensureDiskCacheLoadedAsync();
        String normalizedKey = userKey.trim().toLowerCase(Locale.ROOT);
        String cleanName = sanitizeName(sellerName);
        boolean changed;
        synchronized (CACHE_LOCK) {
            SellerIdentity existing = cache.get(offerId);
            if (existing != null && normalizedKey.equals(existing.userKey)
                    && (cleanName == null || cleanName.equals(existing.sellerName))) {
                changed = false;
            } else {
                String mergedName = cleanName != null ? cleanName
                        : (existing != null ? existing.sellerName : null);
                cache.put(offerId, new SellerIdentity(normalizedKey, mergedName));
                negativeCache.remove(offerId);
                changed = true;
            }
        }
        if (changed) {
            scheduleDiskFlush();
        }
    }

    private static void markNegative(String offerId) {
        if (offerId == null || offerId.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (CACHE_LOCK) {
            if (negativeCache.size() >= NEGATIVE_CACHE_LIMIT) {
                Iterator<Map.Entry<String, Long>> it = negativeCache.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue() >= NEGATIVE_CACHE_TTL_MS) {
                        it.remove();
                    }
                }
                if (negativeCache.size() >= NEGATIVE_CACHE_LIMIT) {
                    negativeCache.clear();
                }
            }
            negativeCache.put(offerId, now);
        }
    }

    // ---------------------------------------------------------------------
    // Windowed background queue & on-demand single resolution
    // ---------------------------------------------------------------------

    /**
     * Updates the pending viewport window for {@code sourceKey} (one per feed
     * {@code RecyclerView}). Scrolled-past offers for that source are dropped
     * before making a request, while other live sources (e.g. a main feed when
     * a nested carousel reports an empty list) remain intact.
     */
    public static void updateWindow(Object sourceKey, List<String> prioritizedOfferIds) {
        if (sourceKey == null) {
            return;
        }
        if (prioritizedOfferIds == null || prioritizedOfferIds.isEmpty()) {
            removeWindow(sourceKey);
            return;
        }
        if (apiClient == null || isCoolingDown()) {
            return;
        }
        ensureDiskCacheLoadedAsync();
        List<String> copy = new ArrayList<>(prioritizedOfferIds);
        int toSpawn = 0;
        synchronized (QUEUE_LOCK) {
            removeWindowEntryLocked(sourceKey);
            activeWindows.add(0, new WindowEntry(sourceKey, copy));
            rebuildPendingQueueLocked();
            while (activeWorkers < MAX_CONCURRENCY && toSpawn < pendingQueue.size()) {
                activeWorkers++;
                toSpawn++;
            }
        }
        spawnWorkers(toSpawn);
    }

    /** Removes a detached/empty source's window and rebuilds the pending queue. */
    public static void removeWindow(Object sourceKey) {
        if (sourceKey == null) {
            return;
        }
        synchronized (QUEUE_LOCK) {
            removeWindowEntryLocked(sourceKey);
            rebuildPendingQueueLocked();
        }
    }

    /** Clears all pending background fetches (e.g. when the feature is toggled off). */
    public static void clearQueue() {
        synchronized (QUEUE_LOCK) {
            activeWindows.clear();
            pendingQueue.clear();
        }
    }

    private static void removeWindowEntryLocked(Object sourceKey) {
        Iterator<WindowEntry> it = activeWindows.iterator();
        while (it.hasNext()) {
            Object existing = it.next().sourceRef.get();
            if (existing == null || existing == sourceKey) {
                it.remove();
            }
        }
    }

    private static void rebuildPendingQueueLocked() {
        pendingQueue.clear();
        Set<String> added = new HashSet<>();
        Iterator<WindowEntry> it = activeWindows.iterator();
        while (it.hasNext()) {
            WindowEntry entry = it.next();
            if (entry.sourceRef.get() == null) {
                it.remove();
                continue;
            }
            for (String offerId : entry.offerIds) {
                if (!isNumericOfferId(offerId) || !added.add(offerId)) {
                    continue;
                }
                if (inFlight.contains(offerId) || isCachedOrNegative(offerId)) {
                    continue;
                }
                pendingQueue.addLast(offerId);
            }
        }
    }

    private static void spawnWorkers(int toSpawn) {
        for (int i = 0; i < toSpawn; i++) {
            try {
                workerExecutor().execute(new Runnable() {
                    @Override
                    public void run() {
                        workerLoop();
                    }
                });
            } catch (Throwable ignored) {
                synchronized (QUEUE_LOCK) {
                    activeWorkers--;
                }
            }
        }
    }

    /**
     * Resolves a single offer's seller identity on demand (used when the user
     * long-presses a tile whose feed omitted {@code userKey} and chooses to
     * block the seller). Coalesces with any in-flight fetch for the same
     * {@code offerId} and delivers the result (or null) on the main thread.
     */
    public static void resolveSingle(final String offerId, final SingleCallback callback) {
        if (callback == null) {
            return;
        }
        if (!isNumericOfferId(offerId)) {
            postSingleResult(callback, null);
            return;
        }
        SellerIdentity cached = getCached(offerId);
        if (cached != null) {
            postSingleResult(callback, cached);
            return;
        }
        if (apiClient == null || isCoolingDown()) {
            postSingleResult(callback, null);
            return;
        }
        boolean shouldLaunch;
        synchronized (QUEUE_LOCK) {
            List<SingleCallback> waiters = pendingSingleCallbacks.get(offerId);
            if (waiters == null) {
                waiters = new ArrayList<>(1);
                pendingSingleCallbacks.put(offerId, waiters);
            }
            waiters.add(callback);
            if (inFlight.contains(offerId)) {
                shouldLaunch = false;
            } else {
                inFlight.add(offerId);
                pendingQueue.remove(offerId);
                shouldLaunch = true;
            }
        }
        if (!shouldLaunch) {
            return;
        }
        try {
            singleExecutor().execute(new Runnable() {
                @Override
                public void run() {
                    SellerIdentity resolved = null;
                    try {
                        awaitDiskCacheLoaded();
                        synchronized (CACHE_LOCK) {
                            resolved = cache.get(offerId);
                        }
                        if (resolved == null) {
                            resolved = fetchOne(offerId);
                            if (resolved != null) {
                                remember(offerId, resolved.userKey, resolved.sellerName);
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        finishInFlightAndNotify(offerId, resolved);
                    }
                }
            });
        } catch (Throwable ignored) {
            finishInFlightAndNotify(offerId, null);
        }
    }

    private static void postSingleResult(final SingleCallback callback, final SellerIdentity result) {
        postMain(new Runnable() {
            @Override
            public void run() {
                callback.onResult(result);
            }
        });
    }

    private static void finishInFlightAndNotify(String offerId, final SellerIdentity result) {
        final List<SingleCallback> waiters;
        synchronized (QUEUE_LOCK) {
            inFlight.remove(offerId);
            waiters = pendingSingleCallbacks.remove(offerId);
        }
        if (waiters != null && !waiters.isEmpty()) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    for (SingleCallback cb : waiters) {
                        try {
                            cb.onResult(result);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        }
    }

    private static boolean isCachedOrNegative(String offerId) {
        synchronized (CACHE_LOCK) {
            if (cache.containsKey(offerId)) {
                return true;
            }
            Long ts = negativeCache.get(offerId);
            if (ts != null) {
                if (System.currentTimeMillis() - ts < NEGATIVE_CACHE_TTL_MS) {
                    return true;
                }
                negativeCache.remove(offerId);
            }
            return false;
        }
    }

    private static void workerLoop() {
        boolean counted = true;
        try {
            awaitDiskCacheLoaded();
            while (true) {
                synchronized (QUEUE_LOCK) {
                    if (isCoolingDown()
                            || !Blacklist.isSellerIdFetchEnabled()
                            || !Blacklist.hasRealSellerBlocks()) {
                        activeWindows.clear();
                        pendingQueue.clear();
                        activeWorkers--;
                        counted = false;
                        return;
                    }
                    if (pendingQueue.isEmpty()) {
                        activeWorkers--;
                        counted = false;
                        return;
                    }
                }

                // Pace BEFORE claiming an offerId so scrolled-past items are dropped
                // while sleeping and an interrupted worker never calls OkHttp.execute().
                if (!paceBeforeRequest()) {
                    return;
                }

                final String offerId;
                synchronized (QUEUE_LOCK) {
                    if (isCoolingDown()
                            || !Blacklist.isSellerIdFetchEnabled()
                            || !Blacklist.hasRealSellerBlocks()) {
                        activeWindows.clear();
                        pendingQueue.clear();
                        activeWorkers--;
                        counted = false;
                        return;
                    }
                    String next = null;
                    while (!pendingQueue.isEmpty()) {
                        String candidate = pendingQueue.pollFirst();
                        if (isNumericOfferId(candidate)
                                && !inFlight.contains(candidate)
                                && !isCachedOrNegative(candidate)) {
                            next = candidate;
                            inFlight.add(candidate);
                            break;
                        }
                    }
                    if (next == null) {
                        activeWorkers--;
                        counted = false;
                        return;
                    }
                    offerId = next;
                }

                SellerIdentity resolved = null;
                try {
                    resolved = fetchOne(offerId);
                    if (resolved != null) {
                        remember(offerId, resolved.userKey, resolved.sellerName);
                        Blacklist.onSellerIdResolved(offerId, resolved.userKey, resolved.sellerName);
                    }
                } catch (Throwable ignored) {
                } finally {
                    finishInFlightAndNotify(offerId, resolved);
                }
            }
        } finally {
            if (counted) {
                int respawn = 0;
                synchronized (QUEUE_LOCK) {
                    activeWorkers--;
                    if (activeWorkers == 0
                            && !pendingQueue.isEmpty()
                            && !isCoolingDown()
                            && Blacklist.isSellerIdFetchEnabled()
                            && Blacklist.hasRealSellerBlocks()) {
                        activeWorkers++;
                        respawn = 1;
                    }
                }
                if (respawn > 0) {
                    spawnWorkers(respawn);
                }
            }
        }
    }

    /** Returns false if interrupted while sleeping (clearing the interrupt flag). */
    private static boolean paceBeforeRequest() {
        long sleepMs;
        synchronized (PACE_LOCK) {
            long now = android.os.SystemClock.uptimeMillis();
            long jitter = (long) (Math.random() * 60.0);
            long scheduled = Math.max(now, nextAllowedStartMs);
            nextAllowedStartMs = scheduled + MIN_REQUEST_INTERVAL_MS + jitter;
            sleepMs = scheduled - now;
        }
        if (sleepMs > 0) {
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException ignored) {
                return false;
            }
        }
        return !Thread.interrupted();
    }

    // ---------------------------------------------------------------------
    // Network call via Avito's captured OkHttpClient
    // ---------------------------------------------------------------------

    private static SellerIdentity fetchOne(String offerId) {
        if (!isNumericOfferId(offerId)) {
            return null;
        }
        Object client = apiClient;
        if (client == null || isCoolingDown() || !ensureOkHttpHandles()) {
            return null;
        }
        Object response = null;
        try {
            String url = "https://app.avito.ru/api/1/card/items/" + offerId;
            String key = capturedApiKey;
            if (key != null && !key.isEmpty()) {
                url = url + "?key=" + key;
            }
            Object builder = requestBuilderCtor.newInstance();
            requestBuilderUrlMethod.invoke(builder, url);
            Object request = requestBuilderBuildMethod.invoke(builder);

            Object call;
            IN_OWN_CALL.set(Boolean.TRUE);
            try {
                call = clientNewCallMethod.invoke(client, request);
            } finally {
                IN_OWN_CALL.remove();
            }

            response = callExecuteMethod.invoke(call);
            int code = (Integer) responseCodeMethod.invoke(response);
            String finalUrl = "";
            try {
                Object finalReq = responseRequestMethod.invoke(response);
                Object finalUrlObj = finalReq == null ? null : requestUrlMethod.invoke(finalReq);
                if (finalUrlObj != null) {
                    finalUrl = finalUrlObj.toString();
                }
            } catch (Throwable ignored) {
            }
            Object bodyObj = responseBodyMethod.invoke(response);
            String body = bodyObj == null
                    ? ""
                    : String.valueOf(responseBodyStringMethod.invoke(bodyObj));

            if (isRateLimitOrBlock(code, finalUrl, body)) {
                armCooldown(RATE_LIMIT_COOLDOWN_MS, "HTTP " + code);
                return null;
            }
            if (code == 404 || code == 410) {
                consecutiveErrors.set(0);
                markNegative(offerId);
                return null;
            }
            if (code >= 500 || code < 200 || code >= 300) {
                if (consecutiveErrors.incrementAndGet() >= ERROR_BURST_THRESHOLD) {
                    armCooldown(ERROR_BURST_COOLDOWN_MS, "error burst HTTP " + code);
                }
                return null;
            }

            consecutiveErrors.set(0);
            SellerIdentity identity = parseSellerFromCardJson(body, offerId);
            if (identity == null) {
                markNegative(offerId);
                return null;
            }
            return identity;
        } catch (Throwable t) {
            if (consecutiveErrors.incrementAndGet() >= ERROR_BURST_THRESHOLD) {
                armCooldown(ERROR_BURST_COOLDOWN_MS, "network error burst");
            }
            return null;
        } finally {
            closeQuietly(response);
        }
    }

    private static boolean isRateLimitOrBlock(int code, String finalUrl, String body) {
        if (code == 429 || code == 439) {
            return true;
        }
        if (finalUrl != null && !finalUrl.isEmpty()) {
            String lowerUrl = finalUrl.toLowerCase(Locale.ROOT);
            if (lowerUrl.contains("/firewall/captcha")
                    || lowerUrl.contains("firewallcaptcha")
                    || lowerUrl.contains("/blocked")) {
                return true;
            }
        }
        String sample = body == null ? "" : (body.length() > 16384 ? body.substring(0, 16384) : body);
        String lower = sample.toLowerCase(Locale.ROOT);
        if (lower.contains("/firewall/captcha")
                || lower.contains("firewallcaptcha")
                || lower.contains("\"status\":\"too-many-requests\"")
                || lower.contains("\"status\": \"too-many-requests\"")) {
            return true;
        }
        boolean htmlOrError = code == 403
                || lower.startsWith("<")
                || (!lower.isEmpty() && !lower.contains("\"success\""));
        if (htmlOrError && (lower.contains("too-many-requests")
                || lower.contains("captcha")
                || lower.contains("firewall")
                || lower.contains("доступ ограничен")
                || lower.contains("проблема с ip"))) {
            return true;
        }
        return false;
    }

    static SellerIdentity parseSellerFromCardJson(String jsonText) {
        return parseSellerFromCardJson(jsonText, null);
    }

    static SellerIdentity parseSellerFromCardJson(String jsonText, String expectedOfferId) {
        if (jsonText == null || jsonText.isEmpty() || jsonText.length() > MAX_CARD_JSON_CHARS) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(jsonText);
            JSONObject success = root.optJSONObject("success");

            // 1. Legacy mobile & mobile-web card formats:
            //    success.mobile.seller, root.seller, or success.mav.v*.seller
            SellerIdentity legacy = parseLegacySeller(root, success);
            if (legacy != null) {
                return legacy;
            }

            // 2. Beduin v2 item cards (Вакансии, Мотоциклы, Готовый бизнес,
            //    A/B-bucketed Автомобили, etc.): success.view.scenario.beduin.main
            if (success != null) {
                return parseBeduinCardSeller(success, expectedOfferId);
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static SellerIdentity parseLegacySeller(JSONObject root, JSONObject success) {
        if (success != null) {
            JSONObject mobile = success.optJSONObject("mobile");
            SellerIdentity id = extractIdentityFromSellerObject(
                    mobile != null ? mobile.optJSONObject("seller") : null, true);
            if (id != null) {
                return id;
            }
            JSONObject mav = success.optJSONObject("mav");
            if (mav != null) {
                Iterator<String> keys = mav.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    if (k != null && k.startsWith("v")) {
                        JSONObject ver = mav.optJSONObject(k);
                        id = extractIdentityFromSellerObject(
                                ver != null ? ver.optJSONObject("seller") : null, true);
                        if (id != null) {
                            return id;
                        }
                    }
                }
            }
        }
        return extractIdentityFromSellerObject(root.optJSONObject("seller"), true);
    }

    private static SellerIdentity extractIdentityFromSellerObject(
            JSONObject seller, boolean allowTitleAsName) {
        if (seller == null) {
            return null;
        }
        String userKey = extractUserKey(seller);
        if (userKey == null) {
            return null;
        }
        String name = extractSellerName(seller, allowTitleAsName);
        return new SellerIdentity(userKey, name);
    }

    private static SellerIdentity parseBeduinCardSeller(
            JSONObject success, String expectedOfferId) {
        JSONObject view = success.optJSONObject("view");
        if (view == null) {
            return null;
        }
        JSONObject scenario = view.optJSONObject("scenario");
        JSONObject beduin = scenario != null ? scenario.optJSONObject("beduin") : null;
        return parseSellerFromBeduinRoot(beduin, expectedOfferId);
    }

    static SellerIdentity parseSellerFromBeduinRoot(
            JSONObject beduin, String expectedOfferId) {
        JSONObject main = beduin != null ? beduin.optJSONObject("main") : null;
        if (main == null) {
            return null;
        }

        String userKey = null;
        String sellerName = null;
        boolean sawNamedSellerBlock = false;

        JSONObject params = main.optJSONObject("params");
        if (params != null) {
            // 2a. Named seller blocks (Вакансии sellerBottomBlock/sellerStatusBlock,
            //     Транспорт sellerInfoBottom/sellerTop, Бизнес seller/sellerProfile, etc.).
            for (String blockName : BEDUIN_SELLER_BLOCKS) {
                JSONObject block = params.optJSONObject(blockName);
                if (block == null) {
                    continue;
                }
                sawNamedSellerBlock = true;
                if (userKey == null) {
                    userKey = extractUserKeyDeep(block, 0, expectedOfferId, new int[] {80});
                }
                if (sellerName == null) {
                    boolean allowTitle = !"sellerStatusBlock".equals(blockName);
                    sellerName = extractSellerName(block, allowTitle);
                }
                if (userKey != null && sellerName != null) {
                    return new SellerIdentity(userKey, sellerName);
                }
            }

            // 2b. Analytics / metadata blocks (e.g. analytics.user_key, metadata.sellerHashId).
            if (userKey == null) {
                userKey = extractUserKey(params.optJSONObject("analytics"));
            }
            if (userKey == null) {
                userKey = extractUserKey(params.optJSONObject("metadata"));
            }

            // 2c. Minified (a/b/c) or renamed Beduin params scan — only when userKey is
            //     still missing, skipping recommendations/complementary/viewer/buyer and
            //     foreign-item subtrees.
            if (userKey == null) {
                String[] found = new String[] {null, sellerName};
                int[] budget = new int[] {MAX_BEDUIN_PARAM_NODES};
                scanBeduinParams(params, null, 0, expectedOfferId, budget, found);
                userKey = found[0];
                if (sellerName == null) {
                    sellerName = found[1];
                }
            }
        }

        // 2d. Inlined Beduin seller widgets inside main.rootComponent (BFS so top-level
        //     ItemCardSellerTop / ItemCardSellerBottom are reached before deep subtrees).
        //     Only runs when userKey is missing, or when sellerName is missing on a
        //     minified card that had no named seller blocks in main.params.
        if (userKey == null || (sellerName == null && !sawNamedSellerBlock)) {
            JSONObject rootComponent = main.optJSONObject("rootComponent");
            if (rootComponent != null) {
                String[] found = new String[] {userKey, sellerName};
                scanBeduinSellerComponentsBfs(rootComponent, expectedOfferId, found);
                userKey = found[0];
                sellerName = found[1];
            }
        }

        return userKey == null ? null : new SellerIdentity(userKey, sellerName);
    }

    private static void scanBeduinParams(
            Object node,
            String parentKey,
            int depth,
            String expectedOfferId,
            int[] budget,
            String[] found) {
        if (node == null || depth > MAX_BEDUIN_PARAM_DEPTH || budget[0] <= 0 || found[0] != null) {
            return;
        }
        budget[0]--;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            if (isForeignItemObject(obj, expectedOfferId)) {
                return;
            }
            String localKey = extractUserKey(obj);
            if (localKey != null) {
                found[0] = localKey;
            }
            if (found[1] == null) {
                String explicitSellerName = sanitizeName(optTextStrict(obj, "sellerName"));
                if (explicitSellerName != null) {
                    found[1] = explicitSellerName;
                } else if (isSellerBlockKey(parentKey)) {
                    found[1] = extractSellerName(obj, true);
                }
            }
            if (found[0] != null) {
                return;
            }
            // Visit seller-named keys before generic/minified keys.
            List<String> priorityKeys = null;
            List<String> otherKeys = null;
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (key == null || isSkippedBeduinParamKey(key)) {
                    continue;
                }
                Object child = obj.opt(key);
                if (child instanceof JSONObject) {
                    if (isSellerBlockKey(key)) {
                        if (priorityKeys == null) priorityKeys = new ArrayList<>(4);
                        priorityKeys.add(key);
                    } else {
                        if (otherKeys == null) otherKeys = new ArrayList<>(8);
                        otherKeys.add(key);
                    }
                } else if (child instanceof org.json.JSONArray && depth > 0) {
                    if (otherKeys == null) otherKeys = new ArrayList<>(8);
                    otherKeys.add(key);
                }
            }
            if (priorityKeys != null) {
                for (int i = 0; i < priorityKeys.size() && budget[0] > 0 && found[0] == null; i++) {
                    String key = priorityKeys.get(i);
                    scanBeduinParams(obj.opt(key), key, depth + 1, expectedOfferId, budget, found);
                }
            }
            if (otherKeys != null) {
                for (int i = 0; i < otherKeys.size() && budget[0] > 0 && found[0] == null; i++) {
                    String key = otherKeys.get(i);
                    scanBeduinParams(obj.opt(key), key, depth + 1, expectedOfferId, budget, found);
                }
            }
        } else if (node instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) node;
            int limit = Math.min(arr.length(), 12);
            for (int i = 0; i < limit && budget[0] > 0 && found[0] == null; i++) {
                Object child = arr.opt(i);
                if (child instanceof JSONObject) {
                    scanBeduinParams(child, parentKey, depth + 1, expectedOfferId, budget, found);
                }
            }
        }
    }

    private static boolean isSellerBlockKey(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        boolean mentionsSeller = lower.contains("seller")
                || lower.contains("employer")
                || lower.contains("company");
        if (!mentionsSeller) {
            return false;
        }
        return !lower.contains("button")
                && !lower.contains("action")
                && !lower.contains("badge")
                && !lower.contains("rating")
                && !lower.contains("review")
                && !lower.contains("subscribe")
                && !lower.contains("notif")
                && !lower.contains("status")
                && !lower.contains("online")
                && !lower.contains("avatar")
                && !lower.contains("icon")
                && !lower.contains("style")
                && !lower.contains("analytics")
                && !lower.contains("tariff")
                && !lower.contains("offer")
                && !lower.contains("phone")
                && !lower.contains("chat")
                && !lower.contains("message")
                && !lower.contains("banner")
                && !lower.contains("promo")
                && !lower.contains("teaser");
    }

    private static boolean isSkippedBeduinParamKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        String compact = lower.replace("_", "").replace("-", "");
        return compact.contains("recommend")
                || compact.contains("complementary")
                || compact.contains("similar")
                || compact.contains("related")
                || compact.contains("suggest")
                || compact.contains("viewer")
                || compact.contains("buyer")
                || compact.contains("review")
                || compact.contains("comment")
                || compact.contains("feedback")
                || compact.contains("currentuser")
                || compact.contains("myprofile")
                || compact.contains("snippet")
                || compact.contains("carousel")
                || compact.contains("otheritem")
                || compact.contains("moreitem")
                || compact.contains("crosssell")
                || compact.contains("upsell")
                || compact.contains("alternative")
                || compact.contains("promo")
                || compact.contains("banner")
                || compact.startsWith("abuse")
                || compact.startsWith("seo")
                || compact.startsWith("gallery")
                || compact.startsWith("description")
                || compact.startsWith("parameter")
                || compact.startsWith("address")
                || compact.startsWith("geo")
                || compact.startsWith("credit")
                || compact.startsWith("delivery")
                || compact.startsWith("journal")
                || compact.startsWith("badge")
                || compact.startsWith("auth")
                || compact.startsWith("account")
                || compact.startsWith("session")
                || compact.startsWith("chat")
                || compact.startsWith("messenger")
                || compact.equals("author")
                || compact.equals("items")
                || compact.equals("adverts")
                || compact.equals("offers")
                || compact.equals("functions")
                || compact.equals("components");
    }

    private static boolean isForeignItemObject(JSONObject obj, String expectedOfferId) {
        if (expectedOfferId == null || expectedOfferId.isEmpty() || obj == null) {
            return false;
        }
        if (hasForeignItemId(obj, expectedOfferId)) {
            return true;
        }
        for (String container : NESTED_ITEM_CONTAINERS) {
            JSONObject nested = obj.optJSONObject(container);
            if (nested != null && hasForeignItemId(nested, expectedOfferId)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasForeignItemId(JSONObject obj, String expectedOfferId) {
        for (String field : ITEM_ID_FIELDS) {
            Object raw = obj.opt(field);
            if (raw == null || raw == JSONObject.NULL) {
                continue;
            }
            String candidate = null;
            if (raw instanceof Number) {
                long v = ((Number) raw).longValue();
                if (v >= 10000L) {
                    candidate = String.valueOf(v);
                }
            } else if (raw instanceof String) {
                String s = ((String) raw).trim();
                if (s.length() >= 5 && isNumericOfferId(s)) {
                    candidate = s;
                }
            }
            if (candidate != null && !expectedOfferId.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static void scanBeduinSellerComponentsBfs(
            JSONObject rootComponent, String expectedOfferId, String[] found) {
        ArrayDeque<Object> queue = new ArrayDeque<>();
        queue.add(rootComponent);
        int budget = MAX_BEDUIN_COMPONENT_NODES;
        while (!queue.isEmpty() && budget-- > 0 && (found[0] == null || found[1] == null)) {
            Object node = queue.pollFirst();
            if (node instanceof JSONObject) {
                JSONObject obj = (JSONObject) node;
                if (isForeignItemObject(obj, expectedOfferId)) {
                    continue;
                }
                String compType = optStringStrict(obj, "componentType");
                if (compType != null && !compType.isEmpty()) {
                    String lowerType = compType.toLowerCase(Locale.ROOT);
                    if (isSkippedComponentType(lowerType)) {
                        continue;
                    }
                    if (isSellerComponentType(lowerType)) {
                        if (found[0] == null) {
                            found[0] = extractUserKeyDeep(obj, 0, expectedOfferId, new int[] {80});
                        }
                        if (found[1] == null) {
                            found[1] = extractSellerName(obj, true);
                        }
                        if (found[0] != null && found[1] != null) {
                            return;
                        }
                    }
                }
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    if (key == null || isSkippedComponentField(key)
                            || (!"components".equals(key) && !"items".equals(key)
                                    && isSkippedBeduinParamKey(key))) {
                        continue;
                    }
                    Object child = obj.opt(key);
                    if (child instanceof JSONObject || child instanceof org.json.JSONArray) {
                        queue.addLast(child);
                    }
                }
            } else if (node instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) node;
                int limit = Math.min(arr.length(), 40);
                for (int i = 0; i < limit; i++) {
                    Object child = arr.opt(i);
                    if (child instanceof JSONObject || child instanceof org.json.JSONArray) {
                        queue.addLast(child);
                    }
                }
            }
        }
    }

    private static boolean isSkippedComponentType(String lowerType) {
        String compact = lowerType.replace("_", "").replace("-", "");
        return compact.contains("complementary")
                || compact.contains("recommend")
                || compact.contains("similar")
                || compact.contains("related")
                || compact.contains("suggest")
                || compact.contains("carousel")
                || compact.contains("snippet")
                || compact.contains("crosssell")
                || compact.contains("upsell")
                || compact.contains("review")
                || compact.contains("comment")
                || compact.contains("viewer")
                || compact.contains("buyer")
                || compact.contains("gallery")
                || compact.contains("description")
                || compact.contains("parameter")
                || compact.contains("address")
                || compact.contains("credit")
                || compact.contains("delivery")
                || compact.contains("qna");
    }

    private static boolean isSellerComponentType(String lowerType) {
        if (!lowerType.contains("seller") && !lowerType.contains("employer")) {
            return false;
        }
        return !lowerType.contains("button")
                && !lowerType.contains("action")
                && !lowerType.contains("badge")
                && !lowerType.contains("rating")
                && !lowerType.contains("star")
                && !lowerType.contains("subscribe")
                && !lowerType.contains("avatar")
                && !lowerType.contains("icon")
                && !lowerType.contains("status")
                && !lowerType.contains("notif")
                && !lowerType.contains("banner")
                && !lowerType.contains("promo");
    }

    private static boolean isSkippedComponentField(String key) {
        return "styles".equals(key)
                || "padding".equals(key)
                || "margin".equals(key)
                || "theme".equals(key)
                || "avatarSrc".equals(key)
                || "imageSrcSet".equals(key)
                || "images".equals(key)
                || "badges".equals(key)
                || "conditions".equals(key)
                || "layoutParams".equals(key)
                || "analyticsSnapshot".equals(key);
    }

    private static String extractUserKeyDeep(
            Object node, int depth, String expectedOfferId, int[] budget) {
        if (node == null || depth > 5 || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            if (isForeignItemObject(obj, expectedOfferId)) {
                return null;
            }
            String direct = extractUserKey(obj);
            if (direct != null) {
                return direct;
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext() && budget[0] > 0) {
                String key = keys.next();
                if (key == null || "badges".equals(key) || isSkippedBeduinParamKey(key)) {
                    continue;
                }
                Object child = obj.opt(key);
                if (child instanceof JSONObject) {
                    String nested = extractUserKeyDeep(child, depth + 1, expectedOfferId, budget);
                    if (nested != null) {
                        return nested;
                    }
                } else if (child instanceof org.json.JSONArray) {
                    // Don't charge an extra depth level for array wrappers (e.g. onTap/actions[]).
                    String nested = extractUserKeyDeep(child, depth, expectedOfferId, budget);
                    if (nested != null) {
                        return nested;
                    }
                }
            }
        } else if (node instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) node;
            int limit = Math.min(arr.length(), 10);
            for (int i = 0; i < limit && budget[0] > 0; i++) {
                Object child = arr.opt(i);
                if (child instanceof JSONObject) {
                    String nested = extractUserKeyDeep(child, depth + 1, expectedOfferId, budget);
                    if (nested != null) {
                        return nested;
                    }
                }
            }
        }
        return null;
    }

    private static String extractSellerName(JSONObject obj, boolean allowTitle) {
        if (obj == null) {
            return null;
        }
        // Prefer explicit seller name fields across obj and info/content/params before "title".
        for (String field : EXPLICIT_SELLER_NAME_FIELDS) {
            String value = sanitizeName(optTextStrict(obj, field));
            if (value != null) {
                return value;
            }
        }
        for (String subKey : SELLER_NAME_SUBOBJECTS) {
            JSONObject sub = obj.optJSONObject(subKey);
            if (sub != null) {
                for (String field : EXPLICIT_SELLER_NAME_FIELDS) {
                    String value = sanitizeName(optTextStrict(sub, field));
                    if (value != null) {
                        return value;
                    }
                }
            }
        }
        if (allowTitle) {
            String title = sanitizeName(optTextStrict(obj, "title"));
            if (title != null) {
                return title;
            }
            for (String subKey : SELLER_NAME_SUBOBJECTS) {
                JSONObject sub = obj.optJSONObject(subKey);
                if (sub != null) {
                    String subTitle = sanitizeName(optTextStrict(sub, "title"));
                    if (subTitle != null) {
                        return subTitle;
                    }
                }
            }
        }
        return null;
    }

    private static String optStringStrict(JSONObject obj, String key) {
        if (obj == null || key == null) {
            return null;
        }
        Object value = obj.opt(key);
        return value instanceof String ? (String) value : null;
    }

    private static String optTextStrict(JSONObject obj, String key) {
        if (obj == null || key == null) {
            return null;
        }
        Object value = obj.opt(key);
        if (value instanceof String) {
            return (String) value;
        }
        if (value instanceof JSONObject) {
            Object text = ((JSONObject) value).opt("text");
            if (text instanceof String) {
                return (String) text;
            }
        }
        return null;
    }

    static String extractUserKey(JSONObject seller) {
        if (seller == null) {
            return null;
        }
        for (String field : DIRECT_KEY_FIELDS) {
            String value = optStringStrict(seller, field);
            if (isHexUserKey(value)) {
                return value.trim().toLowerCase(Locale.ROOT);
            }
        }
        for (String field : LINK_KEY_FIELDS) {
            String key = extractUserKeyFromLink(optStringStrict(seller, field));
            if (key != null) {
                return key;
            }
        }
        JSONObject publicProfile = seller.optJSONObject("publicProfile");
        if (publicProfile != null) {
            String key = extractUserKeyFromLink(optStringStrict(publicProfile, "link"));
            if (key != null) {
                return key;
            }
        }
        return null;
    }

    static String extractUserKeyFromLink(String link) {
        if (link == null || link.isEmpty()) {
            return null;
        }
        Matcher query = USER_KEY_QUERY_PATTERN.matcher(link);
        if (query.find()) {
            return query.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher path = USER_PROFILE_PATH_PATTERN.matcher(link);
        if (path.find()) {
            return path.group(1).toLowerCase(Locale.ROOT);
        }
        return null;
    }

    static boolean isHexUserKey(String value) {
        if (value == null) {
            return false;
        }
        String s = value.trim();
        if (s.length() < 16 || s.length() > 64) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    static boolean isNumericOfferId(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String sanitizeName(String name) {
        if (name == null) {
            return null;
        }
        String cleaned = name.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.isEmpty()
                || "null".equalsIgnoreCase(cleaned)
                || cleaned.startsWith("{")
                || cleaned.startsWith("[")
                || cleaned.contains("{{")
                || cleaned.contains("@{")
                || cleaned.contains("${")) {
            return null;
        }
        return cleaned;
    }

    // ---------------------------------------------------------------------
    // Cooldown circuit breaker
    // ---------------------------------------------------------------------

    public static boolean isCoolingDown() {
        long now = System.currentTimeMillis();
        long until = cooldownUntilMs;
        if (until < 0L) {
            SharedPreferences prefs = prefs();
            if (prefs == null) {
                // Retry once Application context is ready rather than caching 0L.
                return false;
            }
            until = prefs.getLong(KEY_COOLDOWN_UNTIL, 0L);
            long maxAllowed = now + RATE_LIMIT_COOLDOWN_MS;
            if (until > maxAllowed) {
                until = maxAllowed;
                prefs.edit().putLong(KEY_COOLDOWN_UNTIL, until).apply();
            }
            cooldownUntilMs = until;
        }
        return until > now;
    }

    private static void armCooldown(long durationMs, String reason) {
        long until = System.currentTimeMillis() + durationMs;
        cooldownUntilMs = until;
        consecutiveErrors.set(0);
        clearQueue();
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            prefs.edit().putLong(KEY_COOLDOWN_UNTIL, until).apply();
        }
        Log.w(TAG, "Pausing seller ID fetches for " + (durationMs / 1000L) + "s (" + reason + ")");
    }

    // ---------------------------------------------------------------------
    // Persistent disk LRU cache (strictly off-UI-thread, single-threaded I/O)
    // ---------------------------------------------------------------------

    static void ensureDiskCacheLoadedAsync() {
        if (diskLoaded) {
            return;
        }
        if (!diskLoadStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            diskExecutor().execute(new Runnable() {
                @Override
                public void run() {
                    loadDiskCache();
                }
            });
        } catch (Throwable ignored) {
            diskLoadStarted.set(false);
        }
    }

    private static void awaitDiskCacheLoaded() {
        ensureDiskCacheLoadedAsync();
        if (diskLoaded) {
            return;
        }
        try {
            diskLoadLatch.await(DISK_LOAD_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void loadDiskCache() {
        Context ctx = context();
        if (ctx == null) {
            diskLoadStarted.set(false);
            return;
        }
        LinkedHashMap<String, SellerIdentity> loadedEntries = new LinkedHashMap<>();
        synchronized (DISK_LOCK) {
            File file = new File(ctx.getCacheDir(), CACHE_FILE_NAME);
            if (file.isFile()) {
                BufferedReader reader = null;
                try {
                    reader = new BufferedReader(new InputStreamReader(
                            new FileInputStream(file), StandardCharsets.UTF_8));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        int tab1 = line.indexOf('\t');
                        if (tab1 <= 0) {
                            continue;
                        }
                        int tab2 = line.indexOf('\t', tab1 + 1);
                        String offerId = line.substring(0, tab1);
                        String userKey = tab2 > 0
                                ? line.substring(tab1 + 1, tab2)
                                : line.substring(tab1 + 1);
                        String sellerName = tab2 > 0 && tab2 + 1 < line.length()
                                ? line.substring(tab2 + 1)
                                : null;
                        if (isNumericOfferId(offerId) && isHexUserKey(userKey)) {
                            loadedEntries.put(
                                    offerId,
                                    new SellerIdentity(
                                            userKey.trim().toLowerCase(Locale.ROOT),
                                            sanitizeName(sellerName)));
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    closeIo(reader);
                }
            }
        }

        if (!loadedEntries.isEmpty()) {
            synchronized (CACHE_LOCK) {
                // Insert disk entries first, then re-apply fresher in-memory entries
                // at the MRU tail so cold-start entries are never evicted by older disk data.
                if (cache.isEmpty()) {
                    cache.putAll(loadedEntries);
                } else {
                    LinkedHashMap<String, SellerIdentity> fresher = new LinkedHashMap<>(cache);
                    cache.clear();
                    cache.putAll(loadedEntries);
                    cache.putAll(fresher);
                }
            }
        }
        diskLoaded = true;
        diskLoadLatch.countDown();
        if (!loadedEntries.isEmpty()
                && Blacklist.isSellerIdFetchEnabled()
                && Blacklist.hasRealSellerBlocks()) {
            Blacklist.onDiskCacheLoaded();
        }
    }

    private static void scheduleDiskFlush() {
        if (!flushScheduled.compareAndSet(false, true)) {
            return;
        }
        mainHandler().postDelayed(new Runnable() {
            @Override
            public void run() {
                flushScheduled.set(false);
                try {
                    diskExecutor().execute(new Runnable() {
                        @Override
                        public void run() {
                            flushDiskCache();
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        }, CACHE_FLUSH_DELAY_MS);
    }

    private static void flushDiskCache() {
        Context ctx = context();
        if (ctx == null) {
            return;
        }
        List<Map.Entry<String, SellerIdentity>> snapshot;
        synchronized (CACHE_LOCK) {
            if (cache.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<>(cache.entrySet());
        }
        int start = Math.max(0, snapshot.size() - CACHE_LIMIT);
        synchronized (DISK_LOCK) {
            File target = new File(ctx.getCacheDir(), CACHE_FILE_NAME);
            File tmp = new File(ctx.getCacheDir(), CACHE_FILE_NAME + ".tmp");
            BufferedWriter writer = null;
            boolean renamed = false;
            try {
                writer = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(tmp), StandardCharsets.UTF_8));
                for (int i = start; i < snapshot.size(); i++) {
                    Map.Entry<String, SellerIdentity> entry = snapshot.get(i);
                    SellerIdentity id = entry.getValue();
                    if (id == null || id.userKey == null) {
                        continue;
                    }
                    writer.write(entry.getKey());
                    writer.write('\t');
                    writer.write(id.userKey);
                    if (id.sellerName != null && !id.sellerName.isEmpty()) {
                        writer.write('\t');
                        writer.write(id.sellerName);
                    }
                    writer.newLine();
                }
                writer.flush();
                writer.close();
                writer = null;
                renamed = tmp.renameTo(target);
            } catch (Throwable ignored) {
            } finally {
                closeIo(writer);
                if (!renamed && tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static ExecutorService workerExecutor() {
        ExecutorService exec = workerExecutor;
        if (exec != null) {
            return exec;
        }
        synchronized (SellerIdFetcher.class) {
            if (workerExecutor == null) {
                workerExecutor = Executors.newFixedThreadPool(MAX_CONCURRENCY, new ThreadFactory() {
                    private final AtomicInteger seq = new AtomicInteger(1);

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "MorpheSellerFetch-" + seq.getAndIncrement());
                        t.setDaemon(true);
                        t.setPriority(Thread.NORM_PRIORITY - 1);
                        return t;
                    }
                });
            }
            return workerExecutor;
        }
    }

    private static ExecutorService singleExecutor() {
        ExecutorService exec = singleExecutor;
        if (exec != null) {
            return exec;
        }
        synchronized (SellerIdFetcher.class) {
            if (singleExecutor == null) {
                singleExecutor = Executors.newFixedThreadPool(2, new ThreadFactory() {
                    private final AtomicInteger seq = new AtomicInteger(1);

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "MorpheSellerSingle-" + seq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
            }
            return singleExecutor;
        }
    }

    private static ExecutorService diskExecutor() {
        ExecutorService exec = diskExecutor;
        if (exec != null) {
            return exec;
        }
        synchronized (SellerIdFetcher.class) {
            if (diskExecutor == null) {
                diskExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "MorpheSellerDisk");
                        t.setDaemon(true);
                        t.setPriority(Thread.NORM_PRIORITY - 1);
                        return t;
                    }
                });
            }
            return diskExecutor;
        }
    }

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h != null) {
            return h;
        }
        synchronized (SellerIdFetcher.class) {
            if (mainHandler == null) {
                mainHandler = new Handler(Looper.getMainLooper());
            }
            return mainHandler;
        }
    }

    private static void postMain(Runnable r) {
        mainHandler().post(r);
    }

    @SuppressLint("PrivateApi")
    private static Context context() {
        if (appContext != null) {
            return appContext;
        }
        try {
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication")
                    .invoke(null);
            if (app instanceof Context) {
                appContext = ((Context) app).getApplicationContext();
            }
        } catch (Throwable ignored) {
        }
        return appContext;
    }

    private static SharedPreferences prefs() {
        Context ctx = context();
        return ctx == null ? null : ctx.getSharedPreferences(Blacklist.PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static void closeQuietly(Object response) {
        if (response == null) {
            return;
        }
        try {
            if (response instanceof Closeable) {
                ((Closeable) response).close();
            } else if (responseCloseMethod != null) {
                responseCloseMethod.invoke(response);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void closeIo(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
