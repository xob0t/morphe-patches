package app.avito.blacklist;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Watches feed {@code RecyclerView}s and, after scrolling settles, extracts ONLY
 * the missing-seller-ID offer IDs currently visible on screen plus {@code N}
 * lookahead rows below, forwarding them per-RecyclerView to {@link SellerIdFetcher}.
 *
 * <p>Lifecycle is bound via {@link View.OnAttachStateChangeListener} so
 * {@link ViewTreeObserver} listeners are never leaked across fragment transitions
 * in Avito's single-Activity architecture, and detached views drop their queued
 * windows cleanly.
 */
final class ViewportSellerWatcher
        implements ViewTreeObserver.OnScrollChangedListener,
        ViewTreeObserver.OnWindowFocusChangeListener,
        View.OnAttachStateChangeListener,
        Runnable {

    private static final int VIEWPORT_WATCHER_TAG = 0x6D6F5276;
    private static final long VIEWPORT_SCAN_DEBOUNCE_MS = 280L;
    private static final int MAX_CLAMPED_SPAN = 4;

    private static final Map<Object, WeakReference<ViewportSellerWatcher>> beduinWatchers =
            Collections.synchronizedMap(new WeakHashMap<Object, WeakReference<ViewportSellerWatcher>>());
    private static final Map<ViewportSellerWatcher, Boolean> liveWatchers =
            Collections.synchronizedMap(new WeakHashMap<ViewportSellerWatcher, Boolean>());
    private static volatile WeakReference<ViewportSellerWatcher> lastActiveWatcher;
    private static volatile Handler mainHandler;
    private static volatile boolean pendingRescanOnFocus;

    private final WeakReference<ViewGroup> recyclerRef;
    private WeakReference<Object> konveyorPresenterRef;
    private WeakReference<Object> beduinAdapterRef;
    private boolean listenersRegistered;

    private ViewportSellerWatcher(
            ViewGroup recyclerView,
            Object konveyorPresenter,
            Object beduinAdapter) {
        this.recyclerRef = new WeakReference<>(recyclerView);
        updateSource(konveyorPresenter, beduinAdapter);
    }

    static synchronized Handler mainHandler() {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        return mainHandler;
    }

    static void attach(
            final View itemView,
            final Object konveyorPresenter,
            final Object beduinAdapter) {
        if (itemView == null || !Blacklist.isSellerIdFetchEnabled()) {
            return;
        }
        ViewGroup rv = findEnclosingRecyclerView(itemView);
        if (rv != null) {
            register(rv, konveyorPresenter, beduinAdapter);
            return;
        }
        // RecyclerView commonly calls onBindViewHolder before attaching itemView.
        itemView.post(new Runnable() {
            @Override
            public void run() {
                if (!Blacklist.isSellerIdFetchEnabled()) {
                    return;
                }
                ViewGroup parentRv = findEnclosingRecyclerView(itemView);
                if (parentRv != null) {
                    register(parentRv, konveyorPresenter, beduinAdapter);
                }
            }
        });
    }

    static void scheduleBeduinScan(Object adapter) {
        if (adapter == null || !Blacklist.isSellerIdFetchEnabled() || !Blacklist.hasRealSellerBlocks()) {
            return;
        }
        WeakReference<ViewportSellerWatcher> ref = beduinWatchers.get(adapter);
        ViewportSellerWatcher watcher = ref == null ? null : ref.get();
        if (watcher != null) {
            watcher.scheduleScan();
        }
    }

    static void triggerActiveScan() {
        if (!Blacklist.isSellerIdFetchEnabled() || !Blacklist.hasRealSellerBlocks()) {
            return;
        }
        boolean scannedVisible = false;
        WeakReference<ViewportSellerWatcher> ref = lastActiveWatcher;
        ViewportSellerWatcher watcher = ref == null ? null : ref.get();
        if (watcher != null && watcher.isVisibleNow()) {
            watcher.scheduleScan();
            scannedVisible = true;
        }
        if (!scannedVisible) {
            // The feed Activity may be stopped behind MorpheSettingsActivity;
            // rescan automatically once the feed window regains focus.
            pendingRescanOnFocus = true;
        }
    }

    static void onSettingChanged(boolean enabled) {
        if (!enabled) {
            pendingRescanOnFocus = false;
            SellerIdFetcher.clearQueue();
        } else {
            SellerIdFetcher.ensureDiskCacheLoadedAsync();
            pendingRescanOnFocus = true;
            triggerActiveScan();
        }
    }

    static void onLookaheadChanged() {
        if (!Blacklist.isSellerIdFetchEnabled() || !Blacklist.hasRealSellerBlocks()) {
            return;
        }
        pendingRescanOnFocus = true;
        triggerActiveScan();
    }

    private static ViewGroup findEnclosingRecyclerView(View view) {
        ViewParent parent = view.getParent();
        int depth = 0;
        while (parent != null && depth++ < 4) {
            if (parent instanceof ViewGroup && isRecyclerViewClass(parent.getClass())) {
                return (ViewGroup) parent;
            }
            parent = parent.getParent();
        }
        return null;
    }

    private static boolean isRecyclerViewClass(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            if ("androidx.recyclerview.widget.RecyclerView".equals(c.getName())) {
                return true;
            }
        }
        return false;
    }

    private static void register(
            ViewGroup recyclerView,
            Object konveyorPresenter,
            Object beduinAdapter) {
        Object existing = recyclerView.getTag(VIEWPORT_WATCHER_TAG);
        ViewportSellerWatcher watcher;
        if (existing instanceof ViewportSellerWatcher) {
            watcher = (ViewportSellerWatcher) existing;
            watcher.updateSource(konveyorPresenter, beduinAdapter);
        } else {
            watcher = new ViewportSellerWatcher(recyclerView, konveyorPresenter, beduinAdapter);
            recyclerView.setTag(VIEWPORT_WATCHER_TAG, watcher);
            recyclerView.addOnAttachStateChangeListener(watcher);
            if (recyclerView.isAttachedToWindow()) {
                watcher.registerTreeListeners(recyclerView);
            }
            liveWatchers.put(watcher, Boolean.TRUE);
        }
        if (beduinAdapter != null) {
            beduinWatchers.put(beduinAdapter, new WeakReference<>(watcher));
        }
        lastActiveWatcher = new WeakReference<>(watcher);
        if (Blacklist.isSellerIdFetchEnabled() && Blacklist.hasRealSellerBlocks()) {
            watcher.scheduleScan();
        }
    }

    private void updateSource(Object konveyorPresenter, Object beduinAdapter) {
        if (konveyorPresenter != null) {
            this.konveyorPresenterRef = new WeakReference<>(konveyorPresenter);
        }
        if (beduinAdapter != null) {
            this.beduinAdapterRef = new WeakReference<>(beduinAdapter);
        }
    }

    private boolean isVisibleNow() {
        ViewGroup rv = recyclerRef.get();
        return rv != null && rv.isAttachedToWindow() && rv.isShown();
    }

    private void registerTreeListeners(ViewGroup rv) {
        if (listenersRegistered || rv == null) {
            return;
        }
        try {
            ViewTreeObserver vto = rv.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.addOnScrollChangedListener(this);
                vto.addOnWindowFocusChangeListener(this);
                listenersRegistered = true;
            }
        } catch (Throwable ignored) {
        }
    }

    private void unregisterTreeListeners(ViewGroup rv) {
        mainHandler().removeCallbacks(this);
        SellerIdFetcher.removeWindow(this);
        if (!listenersRegistered || rv == null) {
            listenersRegistered = false;
            return;
        }
        try {
            ViewTreeObserver vto = rv.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.removeOnScrollChangedListener(this);
                vto.removeOnWindowFocusChangeListener(this);
            }
        } catch (Throwable ignored) {
        }
        listenersRegistered = false;
    }

    @Override
    public void onViewAttachedToWindow(View v) {
        if (v instanceof ViewGroup) {
            registerTreeListeners((ViewGroup) v);
        }
        if (Blacklist.isSellerIdFetchEnabled() && Blacklist.hasRealSellerBlocks()) {
            if (pendingRescanOnFocus) {
                pendingRescanOnFocus = false;
            }
            scheduleScan();
        }
    }

    @Override
    public void onViewDetachedFromWindow(View v) {
        if (v instanceof ViewGroup) {
            unregisterTreeListeners((ViewGroup) v);
        } else {
            mainHandler().removeCallbacks(this);
            SellerIdFetcher.removeWindow(this);
            listenersRegistered = false;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        if (!hasFocus || !pendingRescanOnFocus) {
            return;
        }
        if (!Blacklist.isSellerIdFetchEnabled() || !Blacklist.hasRealSellerBlocks()) {
            pendingRescanOnFocus = false;
            return;
        }
        if (isVisibleNow()) {
            pendingRescanOnFocus = false;
            scheduleScan();
        }
    }

    @Override
    public void onScrollChanged() {
        if (!Blacklist.isSellerIdFetchEnabled() || !Blacklist.hasRealSellerBlocks()) {
            return;
        }
        if (!isVisibleNow()) {
            return;
        }
        pendingRescanOnFocus = false;
        scheduleScan();
    }

    void scheduleScan() {
        Handler h = mainHandler();
        h.removeCallbacks(this);
        h.postDelayed(this, VIEWPORT_SCAN_DEBOUNCE_MS);
    }

    @Override
    public void run() {
        try {
            ViewGroup rv = recyclerRef.get();
            if (rv == null || !rv.isAttachedToWindow() || !rv.isShown()) {
                SellerIdFetcher.removeWindow(this);
                return;
            }
            if (!Blacklist.isSellerIdFetchEnabled()
                    || !Blacklist.hasRealSellerBlocks()
                    || SellerIdFetcher.isCoolingDown()) {
                SellerIdFetcher.clearQueue();
                return;
            }
            Object beduinAdapter = beduinAdapterRef == null ? null : beduinAdapterRef.get();
            Object presenter = konveyorPresenterRef == null ? null : konveyorPresenterRef.get();
            if (beduinAdapter == null && presenter == null) {
                SellerIdFetcher.removeWindow(this);
                return;
            }
            int itemCount = adapterItemCount(rv, beduinAdapter, presenter);
            if (itemCount <= 0) {
                SellerIdFetcher.removeWindow(this);
                return;
            }
            int[] rangeAndSpan = visibleRangeAndSpan(rv, itemCount);
            int firstVisible = rangeAndSpan[0];
            int lastVisible = rangeAndSpan[1];
            int span = rangeAndSpan[2];
            if (firstVisible < 0 || lastVisible < firstVisible) {
                return;
            }
            int lookaheadRows = Blacklist.sellerIdFetchLookaheadRows();
            int lookaheadAdvertsTarget = lookaheadRows * span;
            int maxScanPos = Math.min(itemCount - 1, lastVisible + lookaheadAdvertsTarget + 16);

            List<String> missingIds = new ArrayList<>();
            int lookaheadAdvertsSeen = 0;
            for (int pos = firstVisible; pos <= maxScanPos; pos++) {
                if (pos > lastVisible && lookaheadAdvertsSeen >= lookaheadAdvertsTarget) {
                    break;
                }
                Object item = itemAtPosition(beduinAdapter, presenter, pos);
                if (item == null) {
                    continue;
                }
                if (beduinAdapter != null) {
                    Blacklist.BeduinAdvertItem adv = Blacklist.beduinAdvertOf(item);
                    if (adv == null) {
                        continue;
                    }
                    if (pos > lastVisible) {
                        lookaheadAdvertsSeen++;
                    }
                    if (Blacklist.needsSellerIdFetch(
                            adv.getStringId(),
                            adv.getSellerInfo().getUserKey(),
                            adv.getSellerInfo().getDisplayName())) {
                        missingIds.add(adv.getStringId());
                    }
                } else {
                    if (!Blacklist.isBlockableListingItem(item)) {
                        continue;
                    }
                    if (pos > lastVisible) {
                        lookaheadAdvertsSeen++;
                    }
                    String offerId = Blacklist.offerIdOf(item);
                    String directKey = Blacklist.directSellerUserKeyOnly(item);
                    String sellerName = Blacklist.sellerNameForBlocking(item);
                    if (Blacklist.needsSellerIdFetch(offerId, directKey, sellerName)) {
                        missingIds.add(offerId);
                    }
                }
            }
            SellerIdFetcher.updateWindow(this, missingIds);
        } catch (Throwable ignored) {
        }
    }

    private static int adapterItemCount(
            ViewGroup rv, Object beduinAdapter, Object presenter) {
        if (beduinAdapter != null) {
            try {
                Object count = beduinAdapter.getClass().getMethod("getItemCount").invoke(beduinAdapter);
                if (count instanceof Integer) {
                    return (Integer) count;
                }
            } catch (Throwable ignored) {
            }
            return Blacklist.beduinListSize(beduinAdapter);
        }
        int presenterCount = -1;
        if (presenter != null) {
            try {
                Object count = presenter.getClass().getMethod("getCount").invoke(presenter);
                if (count instanceof Integer) {
                    presenterCount = (Integer) count;
                }
            } catch (Throwable ignored) {
            }
        }
        int adapterCount = -1;
        try {
            Object adapter = rv.getClass().getMethod("getAdapter").invoke(rv);
            if (adapter != null) {
                Object count = adapter.getClass().getMethod("getItemCount").invoke(adapter);
                if (count instanceof Integer) {
                    adapterCount = (Integer) count;
                }
            }
        } catch (Throwable ignored) {
        }
        if (presenterCount >= 0 && adapterCount >= 0) {
            return Math.min(presenterCount, adapterCount);
        }
        return presenterCount >= 0 ? presenterCount : Math.max(0, adapterCount);
    }

    private static Object itemAtPosition(Object beduinAdapter, Object presenter, int pos) {
        if (beduinAdapter != null) {
            return Blacklist.beduinItemAt(beduinAdapter, pos);
        }
        if (presenter == null || pos < 0) {
            return null;
        }
        try {
            return presenter.getClass().getMethod("getItem", int.class).invoke(presenter, pos);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Returns {firstVisiblePos, lastVisiblePos, clampedSpanCount} for any LayoutManager. */
    private static int[] visibleRangeAndSpan(ViewGroup rv, int itemCount) {
        int first = -1;
        int last = -1;
        int span = 2;
        try {
            Object lm = rv.getClass().getMethod("getLayoutManager").invoke(rv);
            if (lm != null) {
                try {
                    Object s = lm.getClass().getMethod("getSpanCount").invoke(lm);
                    if (s instanceof Integer && (Integer) s > 0) {
                        span = (Integer) s;
                    }
                } catch (Throwable ignored) {
                    span = 1;
                }
                try {
                    Object f = lm.getClass().getMethod("findFirstVisibleItemPosition").invoke(lm);
                    Object l = lm.getClass().getMethod("findLastVisibleItemPosition").invoke(lm);
                    if (f instanceof Integer && l instanceof Integer) {
                        first = (Integer) f;
                        last = (Integer) l;
                    }
                } catch (Throwable ignored) {
                    try {
                        int[] fs = (int[]) lm.getClass()
                                .getMethod("findFirstVisibleItemPositions", int[].class)
                                .invoke(lm, (Object) null);
                        int[] ls = (int[]) lm.getClass()
                                .getMethod("findLastVisibleItemPositions", int[].class)
                                .invoke(lm, (Object) null);
                        if (fs != null && ls != null) {
                            int min = Integer.MAX_VALUE;
                            int max = -1;
                            for (int v : fs) {
                                if (v >= 0 && v < min) {
                                    min = v;
                                }
                            }
                            for (int v : ls) {
                                if (v >= 0 && v > max) {
                                    max = v;
                                }
                            }
                            if (min != Integer.MAX_VALUE && max >= min) {
                                first = min;
                                last = max;
                            }
                        }
                    } catch (Throwable ignored2) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (first < 0 || last < first) {
            try {
                Method posMethod = rv.getClass().getMethod("getChildAdapterPosition", View.class);
                int min = Integer.MAX_VALUE;
                int max = -1;
                for (int i = 0; i < rv.getChildCount(); i++) {
                    Object p = posMethod.invoke(rv, rv.getChildAt(i));
                    if (p instanceof Integer) {
                        int val = (Integer) p;
                        if (val >= 0) {
                            if (val < min) min = val;
                            if (val > max) max = val;
                        }
                    }
                }
                if (min != Integer.MAX_VALUE && max >= min) {
                    first = min;
                    last = max;
                    span = 2;
                }
            } catch (Throwable ignored) {
            }
        }
        if (first >= itemCount) {
            first = itemCount - 1;
        }
        if (last >= itemCount) {
            last = itemCount - 1;
        }
        return new int[] {first, last, Math.min(MAX_CLAMPED_SPAN, Math.max(1, span))};
    }
}
