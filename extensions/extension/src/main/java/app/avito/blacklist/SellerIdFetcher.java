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
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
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
 *   <li>Persistent disk + memory LRU cache ({@code offerId -> userKey}) so an offer is never
 *       fetched twice across scrolls, searches, or restarts.</li>
 *   <li>Viewport-windowed queue replacement: only offers currently on screen plus {@code N}
 *       lookahead rows stay queued; scrolled-past offers are dropped before starting.</li>
 *   <li>Bounded concurrency (max 2 workers) + polite pacing (~220ms between starts).</li>
 *   <li>Persisted 429 / 439 / captcha circuit breaker (10-minute cooldown, fail-open).</li>
 * </ul>
 */
@SuppressWarnings("unused")
public final class SellerIdFetcher {

    private static final String TAG = "AvitoBlacklistFetch";
    private static final String CACHE_FILE_NAME = "avito_blacklist_seller_cache.tsv";
    private static final String KEY_COOLDOWN_UNTIL = "seller_fetch_cooldown_until";

    private static final int MEMORY_CACHE_LIMIT = 2048;
    private static final int DISK_CACHE_LIMIT = 4000;
    private static final int NEGATIVE_CACHE_LIMIT = 512;
    private static final long NEGATIVE_CACHE_TTL_MS = 5 * 60 * 1000L;

    private static final int MAX_CONCURRENCY = 2;
    private static final long MIN_REQUEST_INTERVAL_MS = 220L;
    private static final long RATE_LIMIT_COOLDOWN_MS = 10 * 60 * 1000L;
    private static final long ERROR_BURST_COOLDOWN_MS = 60 * 1000L;
    private static final int ERROR_BURST_THRESHOLD = 3;
    private static final long CACHE_FLUSH_DELAY_MS = 3000L;

    private static final Pattern USER_KEY_QUERY_PATTERN =
            Pattern.compile("[?&]userKey=([0-9a-fA-F]{16,64})");
    private static final Pattern USER_PROFILE_PATH_PATTERN =
            Pattern.compile("/user/([0-9a-fA-F]{16,64})(?:/|\\?|$)");
    private static final Pattern API_KEY_QUERY_PATTERN =
            Pattern.compile("[?&]key=([^&]+)");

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

    // --- Captured OkHttpClient & reflected handles ---
    private static final ThreadLocal<Boolean> IN_OWN_CALL = new ThreadLocal<>();
    private static volatile Object apiClient;
    private static volatile boolean apiClientPrimary;
    private static volatile String capturedApiKey;
    private static volatile Method requestUrlMethod;

    // --- Cache state ---
    private static final Object CACHE_LOCK = new Object();
    private static volatile boolean diskLoaded;
    private static final LinkedHashMap<String, SellerIdentity> cache =
            new LinkedHashMap<String, SellerIdentity>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SellerIdentity> eldest) {
                    return size() > MEMORY_CACHE_LIMIT;
                }
            };
    private static final Map<String, Long> negativeCache = new HashMap<>();
    private static final AtomicBoolean flushScheduled = new AtomicBoolean(false);

    // --- Queue & rate-limiting state ---
    private static final Object QUEUE_LOCK = new Object();
    private static final ArrayDeque<String> pendingQueue = new ArrayDeque<>();
    private static final Set<String> inFlight = new HashSet<>();
    private static int activeWorkers = 0;

    private static final Object PACE_LOCK = new Object();
    private static long nextAllowedStartMs = 0L;

    private static final AtomicInteger consecutiveErrors = new AtomicInteger(0);
    private static volatile long cooldownUntilMs = -1L;

    private static volatile ExecutorService executor;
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
     */
    public static void onNewCall(Object client, Object request) {
        if (client == null || request == null || Boolean.TRUE.equals(IN_OWN_CALL.get())) {
            return;
        }
        if (apiClientPrimary && capturedApiKey != null) {
            return;
        }
        try {
            Method urlMethod = requestUrlMethod;
            if (urlMethod == null) {
                urlMethod = request.getClass().getMethod("url");
                requestUrlMethod = urlMethod;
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
            if (capturedApiKey == null) {
                Matcher keyMatcher = API_KEY_QUERY_PATTERN.matcher(url);
                if (keyMatcher.find()) {
                    capturedApiKey = keyMatcher.group(1);
                }
            }
            boolean isPrimary = url.contains("/api/11/items")
                    || url.contains("/api/3/main/items")
                    || url.contains("/api/1/card/items/")
                    || url.contains("/api/1/main/navigation");
            if (isPrimary) {
                apiClient = client;
                apiClientPrimary = true;
            } else if (apiClient == null) {
                apiClient = client;
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // Cache API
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
        ensureDiskCacheLoaded();
        synchronized (CACHE_LOCK) {
            return cache.get(offerId);
        }
    }

    /**
     * Records a known {@code offerId -> (userKey, sellerName)} mapping in memory
     * and schedules an asynchronous disk flush. Called both from our own card
     * fetches and opportunistically when SERP or {@code AdvertDetails} already
     * gave us the seller id for free.
     */
    public static void remember(String offerId, String userKey, String sellerName) {
        if (offerId == null || offerId.isEmpty() || !isHexUserKey(userKey)) {
            return;
        }
        ensureDiskCacheLoaded();
        String cleanName = sanitizeName(sellerName);
        boolean changed;
        synchronized (CACHE_LOCK) {
            SellerIdentity existing = cache.get(offerId);
            if (existing != null && userKey.equals(existing.userKey)
                    && (cleanName == null || cleanName.equals(existing.sellerName))) {
                changed = false;
            } else {
                String mergedName = cleanName != null ? cleanName
                        : (existing != null ? existing.sellerName : null);
                cache.put(offerId, new SellerIdentity(userKey, mergedName));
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

    private static boolean isNegativeCached(String offerId) {
        synchronized (CACHE_LOCK) {
            Long ts = negativeCache.get(offerId);
            if (ts == null) {
                return false;
            }
            if (System.currentTimeMillis() - ts >= NEGATIVE_CACHE_TTL_MS) {
                negativeCache.remove(offerId);
                return false;
            }
            return true;
        }
    }

    // ---------------------------------------------------------------------
    // Windowed background queue & on-demand single resolution
    // ---------------------------------------------------------------------

    /**
     * Replaces the pending background fetch queue with {@code prioritizedOfferIds}
     * (on-screen offers first, followed by lookahead rows below). Any previously
     * queued offer that has since scrolled out of the window is dropped without
     * making a request.
     */
    public static void updateWindow(List<String> prioritizedOfferIds) {
        if (prioritizedOfferIds == null || prioritizedOfferIds.isEmpty()) {
            synchronized (QUEUE_LOCK) {
                pendingQueue.clear();
            }
            return;
        }
        if (apiClient == null || isCoolingDown()) {
            return;
        }
        ensureDiskCacheLoaded();
        int toSpawn = 0;
        synchronized (QUEUE_LOCK) {
            pendingQueue.clear();
            Set<String> added = new HashSet<>();
            for (String offerId : prioritizedOfferIds) {
                if (offerId == null || offerId.isEmpty() || !added.add(offerId)) {
                    continue;
                }
                if (inFlight.contains(offerId)) {
                    continue;
                }
                if (isCachedOrNegative(offerId)) {
                    continue;
                }
                pendingQueue.addLast(offerId);
            }
            while (activeWorkers < MAX_CONCURRENCY && activeWorkers < pendingQueue.size()) {
                activeWorkers++;
                toSpawn++;
            }
        }
        for (int i = 0; i < toSpawn; i++) {
            executor().execute(new Runnable() {
                @Override
                public void run() {
                    workerLoop();
                }
            });
        }
    }

    /** Clears all pending background fetches (e.g. when the feature is toggled off). */
    public static void clearQueue() {
        synchronized (QUEUE_LOCK) {
            pendingQueue.clear();
        }
    }

    /**
     * Resolves a single offer's seller identity on demand (used when the user
     * long-presses a tile whose feed omitted {@code userKey} and chooses to
     * block the seller). Delivers the result (or null) on the main thread.
     */
    public static void resolveSingle(final String offerId, final SingleCallback callback) {
        if (callback == null) {
            return;
        }
        if (offerId == null || offerId.isEmpty()) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    callback.onResult(null);
                }
            });
            return;
        }
        SellerIdentity cached = getCached(offerId);
        if (cached != null) {
            final SellerIdentity hit = cached;
            postMain(new Runnable() {
                @Override
                public void run() {
                    callback.onResult(hit);
                }
            });
            return;
        }
        if (apiClient == null || isCoolingDown()) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    callback.onResult(null);
                }
            });
            return;
        }
        executor().execute(new Runnable() {
            @Override
            public void run() {
                final SellerIdentity resolved = fetchOne(offerId);
                if (resolved != null) {
                    remember(offerId, resolved.userKey, resolved.sellerName);
                }
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        callback.onResult(resolved);
                    }
                });
            }
        });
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
        while (true) {
            final String offerId;
            synchronized (QUEUE_LOCK) {
                if (isCoolingDown() || !Blacklist.isSellerIdFetchEnabled() || !Blacklist.hasRealSellerBlocks()) {
                    pendingQueue.clear();
                    activeWorkers--;
                    return;
                }
                String next = null;
                while (!pendingQueue.isEmpty()) {
                    String candidate = pendingQueue.pollFirst();
                    if (candidate != null && !inFlight.contains(candidate) && !isCachedOrNegative(candidate)) {
                        next = candidate;
                        inFlight.add(candidate);
                        break;
                    }
                }
                if (next == null) {
                    activeWorkers--;
                    return;
                }
                offerId = next;
            }

            try {
                paceBeforeRequest();
                if (isCoolingDown() || !Blacklist.isSellerIdFetchEnabled()) {
                    synchronized (QUEUE_LOCK) {
                        pendingQueue.clear();
                    }
                    continue;
                }
                SellerIdentity resolved = fetchOne(offerId);
                if (resolved != null) {
                    remember(offerId, resolved.userKey, resolved.sellerName);
                    Blacklist.onSellerIdResolved(offerId, resolved.userKey, resolved.sellerName);
                }
            } catch (Throwable ignored) {
            } finally {
                synchronized (QUEUE_LOCK) {
                    inFlight.remove(offerId);
                }
            }
        }
    }

    private static void paceBeforeRequest() {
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
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---------------------------------------------------------------------
    // Network call via Avito's captured OkHttpClient
    // ---------------------------------------------------------------------

    private static SellerIdentity fetchOne(String offerId) {
        Object client = apiClient;
        if (client == null || isCoolingDown()) {
            return null;
        }
        Object response = null;
        try {
            String url = "https://app.avito.ru/api/1/card/items/" + offerId;
            String key = capturedApiKey;
            if (key != null && !key.isEmpty()) {
                url = url + "?key=" + key;
            }
            Class<?> builderCls = Class.forName("okhttp3.Request$Builder");
            Object builder = builderCls.getConstructor().newInstance();
            builderCls.getMethod("url", String.class).invoke(builder, url);
            Object request = builderCls.getMethod("build").invoke(builder);

            Class<?> requestCls = Class.forName("okhttp3.Request");
            Method newCall = client.getClass().getMethod("newCall", requestCls);

            Object call;
            IN_OWN_CALL.set(Boolean.TRUE);
            try {
                call = newCall.invoke(client, request);
            } finally {
                IN_OWN_CALL.remove();
            }

            response = call.getClass().getMethod("execute").invoke(call);
            int code = (Integer) response.getClass().getMethod("code").invoke(response);
            Object bodyObj = response.getClass().getMethod("body").invoke(response);
            String body = bodyObj == null
                    ? ""
                    : String.valueOf(bodyObj.getClass().getMethod("string").invoke(bodyObj));

            if (isRateLimitOrBlock(code, body)) {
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
            SellerIdentity identity = parseSellerFromCardJson(body);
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

    private static boolean isRateLimitOrBlock(int code, String body) {
        if (code == 429 || code == 439) {
            return true;
        }
        String sample = body == null ? "" : (body.length() > 4096 ? body.substring(0, 4096) : body);
        String lower = sample.toLowerCase(java.util.Locale.ROOT);
        if (code == 403 && (lower.contains("too-many-requests")
                || lower.contains("captcha")
                || lower.contains("firewall")
                || lower.contains("доступ ограничен"))) {
            return true;
        }
        return lower.contains("/firewall/captcha") || lower.contains("firewallcaptcha");
    }

    static SellerIdentity parseSellerFromCardJson(String jsonText) {
        if (jsonText == null || jsonText.isEmpty()) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(jsonText);
            JSONObject mobile = null;
            JSONObject success = root.optJSONObject("success");
            if (success != null) {
                mobile = success.optJSONObject("mobile");
            }
            JSONObject seller = mobile != null ? mobile.optJSONObject("seller") : null;
            if (seller == null) {
                seller = root.optJSONObject("seller");
            }
            if (seller == null) {
                return null;
            }
            String userKey = extractUserKey(seller);
            if (userKey == null) {
                return null;
            }
            String name = sanitizeName(seller.optString("name", null));
            if (name == null) {
                name = sanitizeName(seller.optString("displayName", null));
            }
            return new SellerIdentity(userKey, name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String extractUserKey(JSONObject seller) {
        if (seller == null) {
            return null;
        }
        String[] directFields = {"userHash", "userHashId", "userKey", "user_key"};
        for (String field : directFields) {
            String value = seller.optString(field, null);
            if (isHexUserKey(value)) {
                return value.trim().toLowerCase(java.util.Locale.ROOT);
            }
        }
        String[] linkFields = {"link", "uri", "profileUrl", "profileURL"};
        for (String field : linkFields) {
            String key = extractUserKeyFromLink(seller.optString(field, null));
            if (key != null) {
                return key;
            }
        }
        JSONObject publicProfile = seller.optJSONObject("publicProfile");
        if (publicProfile != null) {
            String key = extractUserKeyFromLink(publicProfile.optString("link", null));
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
            return query.group(1).toLowerCase(java.util.Locale.ROOT);
        }
        Matcher path = USER_PROFILE_PATH_PATTERN.matcher(link);
        if (path.find()) {
            return path.group(1).toLowerCase(java.util.Locale.ROOT);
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

    private static String sanitizeName(String name) {
        if (name == null) {
            return null;
        }
        String cleaned = name.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim();
        return cleaned.isEmpty() || "null".equalsIgnoreCase(cleaned) ? null : cleaned;
    }

    // ---------------------------------------------------------------------
    // Cooldown circuit breaker
    // ---------------------------------------------------------------------

    public static boolean isCoolingDown() {
        long until = cooldownUntilMs;
        if (until < 0L) {
            SharedPreferences prefs = prefs();
            until = prefs == null ? 0L : prefs.getLong(KEY_COOLDOWN_UNTIL, 0L);
            cooldownUntilMs = until;
        }
        return until > System.currentTimeMillis();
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
    // Persistent disk LRU cache
    // ---------------------------------------------------------------------

    private static void ensureDiskCacheLoaded() {
        if (diskLoaded) {
            return;
        }
        synchronized (CACHE_LOCK) {
            if (diskLoaded) {
                return;
            }
            Context ctx = context();
            if (ctx == null) {
                return;
            }
            diskLoaded = true;
            File file = new File(ctx.getCacheDir(), CACHE_FILE_NAME);
            if (!file.isFile()) {
                return;
            }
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
                    if (isHexUserKey(userKey)) {
                        cache.put(offerId, new SellerIdentity(userKey, sanitizeName(sellerName)));
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                closeIo(reader);
            }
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
                executor().execute(new Runnable() {
                    @Override
                    public void run() {
                        flushDiskCache();
                    }
                });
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
        int start = Math.max(0, snapshot.size() - DISK_CACHE_LIMIT);
        File target = new File(ctx.getCacheDir(), CACHE_FILE_NAME);
        File tmp = new File(ctx.getCacheDir(), CACHE_FILE_NAME + ".tmp");
        BufferedWriter writer = null;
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
            if (!tmp.renameTo(target)) {
                // Fallback if target cannot be atomically replaced.
                if (target.delete()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.renameTo(target);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeIo(writer);
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static ExecutorService executor() {
        ExecutorService exec = executor;
        if (exec != null) {
            return exec;
        }
        synchronized (SellerIdFetcher.class) {
            if (executor == null) {
                executor = Executors.newFixedThreadPool(MAX_CONCURRENCY + 1, new ThreadFactory() {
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
            return executor;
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
            response.getClass().getMethod("close").invoke(response);
        } catch (Throwable ignored) {
        }
    }

    private static void closeIo(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
