package app.avito.morphe;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;

import java.lang.reflect.Field;

import app.avito.blacklist.Blacklist;

/**
 * Adds block / unblock actions to Avito's advert-detail and seller toolbars.
 *
 * <p>The advert toolbar setup method runs inside the advert-detail presenter's
 * reactive build pipeline, and triggering this class's first-time initialization
 * on that thread silently stalls the page at its skeleton. So the bytecode hook
 * lives on the always-loaded {@link Blacklist} class
 * ({@code Blacklist.onAdvertToolbar}), which stashes references and bounces to the
 * main thread; only there — fully off the reactive stack — does it call into this
 * class. We then pull the offer id + seller userKey from the model, locate the
 * toolbar via the presenter's view tree, and add menu items rendered as action
 * icons (Avito's own {@code common_ic_block_24} / {@code common_ic_block_user_24}).
 * Tapping toggles the blacklist and recolours the icon. Fully defensive — any
 * failure leaves the toolbar untouched.
 */
public final class MorpheBlockMenu {

    // Arbitrary, app-unique menu/view ids (Avito's are 0x7f……).
    private static final int ID_BLOCK_OFFER = 0x6D6F0001;
    private static final int ID_BLOCK_SELLER = 0x6D6F0002;
    private static final int ID_BEDUIN_BLOCK_OVERLAY = 0x6D6F0003;

    private MorpheBlockMenu() {
    }

    /**
     * Builds the advert toolbar's block actions. Called on the MAIN thread from
     * {@code Blacklist.onAdvertToolbar}'s deferred runnable — never directly from
     * the presenter's reactive build stack (see class doc).
     */
    public static void installAdvert(Object presenter, final Object advertDetails) {
        try {
            if (advertDetails == null || presenter == null) {
                return;
            }
            final String offerId = Blacklist.callString(advertDetails, "getId");
            final String offerTitle = Blacklist.callString(advertDetails, "getTitle");
            Object seller = callObject(advertDetails, "getSeller");
            String key = seller == null ? null : Blacklist.callString(seller, "getUserKey");
            String name = seller == null ? null : Blacklist.callString(seller, "getName");
            if (key == null || key.isEmpty()) {
                key = Blacklist.sellerKeyForBlocking(advertDetails);
            }
            if (name == null || name.isEmpty()) {
                name = Blacklist.sellerNameForBlocking(advertDetails);
            }
            final String userKey = key;
            final String sellerName = name;
            Blacklist.rememberAdvertSeller(advertDetails);
            final boolean sellerResolvedWithoutDetailSeller = seller == null && userKey != null && !userKey.isEmpty();
            if ((offerId == null || offerId.isEmpty()) && (userKey == null || userKey.isEmpty())) {
                return;
            }

            // Reach the toolbar from the currently-resumed Activity (we are on the
            // main thread), independent of the presenter's per-version field layout.
            View decor = currentDecorView();
            if (decor == null) {
                View anyView = findView(presenter);
                decor = anyView == null ? null : anyView.getRootView();
            }
            if (decor == null) {
                return;
            }
            android.view.ViewGroup navBarActions = visibleNavBarActions(decor);
            Menu menu = navBarActions == null ? toolbarMenu(decor) : null;
            if (navBarActions == null && menu == null) {
                return;
            }
            if (navBarActions != null) {
                clearNavBarToggle(navBarActions, ID_BLOCK_OFFER);
                clearNavBarToggle(navBarActions, ID_BLOCK_SELLER);
            }
            Context ctx = decor.getContext();
            if (!sellerResolvedWithoutDetailSeller && offerId != null && !offerId.isEmpty()) {
                final Toggle offerToggle = new Toggle() {
                    @Override
                    public boolean blocked() {
                        return Blacklist.isOfferBlocked(offerId);
                    }

                    @Override
                    public void toggle() {
                        if (Blacklist.isOfferBlocked(offerId)) {
                            Blacklist.removeOffer(offerId);
                        } else {
                            Blacklist.addOffer(offerId, offerTitle, sellerName);
                        }
                    }
                };
                if (navBarActions != null) {
                    addNavBarToggle(navBarActions, ctx, ID_BLOCK_OFFER, "common_ic_block_24",
                            "Скрыть объявление",
                            "Объявление в чёрном списке — скрыто из ленты",
                            "Объявление убрано из чёрного списка",
                            offerToggle);
                } else {
                    addToggle(menu, ctx, ID_BLOCK_OFFER, "common_ic_block_24",
                        "Скрыть объявление",
                        "Объявление в чёрном списке — скрыто из ленты",
                        "Объявление убрано из чёрного списка",
                            offerToggle);
                }
            }
            if (userKey != null && !userKey.isEmpty()) {
                final String sellerLabel = sellerName == null || sellerName.isEmpty() ? "Продавец" : sellerName;
                final Toggle sellerToggle = new Toggle() {
                    @Override
                    public boolean blocked() {
                        return Blacklist.isSellerBlocked(userKey, sellerName);
                    }

                    @Override
                    public void toggle() {
                        if (Blacklist.isSellerBlocked(userKey, sellerName)) {
                            Blacklist.removeSeller(userKey, sellerName);
                        } else {
                            Blacklist.addSeller(userKey, sellerName);
                            Blacklist.putSellerLinkForBlocking(userKey, advertDetails);
                        }
                    }
                };
                if (navBarActions != null) {
                    addNavBarToggle(navBarActions, ctx, ID_BLOCK_SELLER, "common_ic_block_user_24",
                            "Скрыть продавца",
                            sellerLabel + " в чёрном списке — его объявления скрыты",
                            sellerLabel + " убран из чёрного списка",
                            sellerToggle);
                } else {
                    addToggle(menu, ctx, ID_BLOCK_SELLER, "common_ic_block_user_24",
                        "Скрыть продавца",
                        sellerLabel + " в чёрном списке — его объявления скрыты",
                        sellerLabel + " убран из чёрного списка",
                            sellerToggle);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static final int BEDUIN_INSTALL_MAX_ATTEMPTS = 10;
    private static final long BEDUIN_INSTALL_RETRY_MS = 250L;
    private static final int RECENT_BEDUIN_OFFERS_LIMIT = 16;
    private static final java.util.List<BeduinOfferMeta> recentBeduinOffers =
            new java.util.ArrayList<>();

    private static final class BeduinOfferMeta {
        final String offerId;
        final String offerTitle;
        final String userKey;
        final String sellerName;

        BeduinOfferMeta(String offerId, String offerTitle, String userKey, String sellerName) {
            this.offerId = offerId;
            this.offerTitle = offerTitle;
            this.userKey = userKey;
            this.sellerName = sellerName;
        }
    }

    private static void rememberRecentBeduinOffer(
            String offerId, String offerTitle, String userKey, String sellerName) {
        if ((offerId == null || offerId.isEmpty()) && (userKey == null || userKey.isEmpty())) {
            return;
        }
        synchronized (recentBeduinOffers) {
            for (int i = recentBeduinOffers.size() - 1; i >= 0; i--) {
                BeduinOfferMeta m = recentBeduinOffers.get(i);
                if (offerId != null && offerId.equals(m.offerId)) {
                    recentBeduinOffers.remove(i);
                }
            }
            recentBeduinOffers.add(0, new BeduinOfferMeta(offerId, offerTitle, userKey, sellerName));
            while (recentBeduinOffers.size() > RECENT_BEDUIN_OFFERS_LIMIT) {
                recentBeduinOffers.remove(recentBeduinOffers.size() - 1);
            }
        }
    }

    private static final Runnable BEDUIN_BACKSTACK_RESTORE = new Runnable() {
        @Override
        public void run() {
            restoreBeduinOverlayOnBack(0);
        }
    };

    private static void scheduleBeduinBackstackRestore() {
        undoHandler.removeCallbacks(BEDUIN_BACKSTACK_RESTORE);
        undoHandler.postDelayed(BEDUIN_BACKSTACK_RESTORE, 400L);
    }

    private static void restoreBeduinOverlayOnBack(final int attempt) {
        try {
            View decor = currentDecorView();
            BeduinToolbarViews toolbar = decor == null ? null : findBeduinToolbar(decor);
            if (toolbar == null || toolbar.overlayHost == null || toolbar.trailingActions == null) {
                if (attempt < 3) {
                    undoHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            restoreBeduinOverlayOnBack(attempt + 1);
                        }
                    }, 350L);
                }
                return;
            }
            // Already has an active overlay (e.g. a newly opened offer installed its own).
            if (toolbar.overlayHost.findViewById(ID_BEDUIN_BLOCK_OVERLAY) != null) {
                return;
            }
            BeduinOfferMeta matched = matchRecentBeduinOffer(toolbar.overlayHost);
            if (matched == null) {
                return;
            }
            attachBeduinOverlay(
                    toolbar, matched.offerId, matched.offerTitle, matched.userKey, matched.sellerName);
        } catch (Throwable ignored) {
        }
    }

    private static BeduinOfferMeta matchRecentBeduinOffer(android.view.ViewGroup host) {
        java.util.List<BeduinOfferMeta> snapshot;
        synchronized (recentBeduinOffers) {
            if (recentBeduinOffers.isEmpty()) {
                return null;
            }
            snapshot = new java.util.ArrayList<>(recentBeduinOffers);
        }
        java.util.HashSet<String> texts = new java.util.HashSet<>();
        collectVisibleTexts(host, texts, 0);
        if (texts.isEmpty()) {
            return null;
        }
        for (int i = 0; i < snapshot.size(); i++) {
            BeduinOfferMeta meta = snapshot.get(i);
            if (meta.offerId != null && !meta.offerId.isEmpty()) {
                for (String t : texts) {
                    if (t.replace(" ", "").replace("\u00A0", "").contains(meta.offerId)) {
                        return meta;
                    }
                }
            }
        }
        for (int i = 0; i < snapshot.size(); i++) {
            BeduinOfferMeta meta = snapshot.get(i);
            if (meta.offerTitle != null && !meta.offerTitle.isEmpty()
                    && texts.contains(meta.offerTitle)) {
                return meta;
            }
        }
        return null;
    }

    private static void collectVisibleTexts(View view, java.util.Set<String> out, int depth) {
        if (view == null || depth > 20 || out.size() >= 80) {
            return;
        }
        if (view instanceof android.widget.TextView) {
            CharSequence cs = ((android.widget.TextView) view).getText();
            if (cs != null) {
                String s = cs.toString().trim();
                if (!s.isEmpty() && s.length() <= 200) {
                    out.add(s);
                }
            }
            return;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) view;
            for (int i = 0; i < g.getChildCount() && out.size() < 80; i++) {
                collectVisibleTexts(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    /**
     * Builds the block-offer / block-seller actions on a Beduin v2 offer card's
     * custom toolbar ({@code ItemCardToolbarWithNavbar} / {@code VacancyToolbar})
     * inside {@code #beduin_container}. Called on the MAIN thread from
     * {@code Blacklist.onBeduinAdvertView}'s background parse completion.
     */
    public static void installBeduinAdvert(
            final long seq,
            final String offerId,
            final String offerTitle,
            final String userKey,
            final String sellerName) {
        undoHandler.removeCallbacks(BEDUIN_BACKSTACK_RESTORE);
        rememberRecentBeduinOffer(offerId, offerTitle, userKey, sellerName);
        installBeduinAdvertAttempt(seq, offerId, offerTitle, userKey, sellerName, 0);
    }

    private static void installBeduinAdvertAttempt(
            final long seq,
            final String offerId,
            final String offerTitle,
            final String userKey,
            final String sellerName,
            final int attempt) {
        try {
            if (!Blacklist.isCurrentBeduinToolbarSeq(seq)) {
                return;
            }
            if ((offerId == null || offerId.isEmpty()) && (userKey == null || userKey.isEmpty())) {
                return;
            }
            View decor = currentDecorView();
            BeduinToolbarViews toolbar = decor == null ? null : findBeduinToolbar(decor);
            if (toolbar == null || toolbar.overlayHost == null || toolbar.trailingActions == null) {
                if (attempt + 1 < BEDUIN_INSTALL_MAX_ATTEMPTS) {
                    undoHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            installBeduinAdvertAttempt(
                                    seq, offerId, offerTitle, userKey, sellerName, attempt + 1);
                        }
                    }, BEDUIN_INSTALL_RETRY_MS);
                }
                return;
            }
            attachBeduinOverlay(toolbar, offerId, offerTitle, userKey, sellerName);
        } catch (Throwable ignored) {
        }
    }

    private static void attachBeduinOverlay(
            BeduinToolbarViews toolbar,
            final String offerId,
            final String offerTitle,
            final String userKey,
            final String sellerName) {
        try {
            // Host our block buttons in a sibling overlay inside #new_beduin_container
            // (OUTSIDE BeduinView). Beduin's ContainerHelper.onSaveInstanceState()
            // iterates every child View inside BeduinView and dereferences its
            // internal Beduin component tag — adding foreign Views inside BeduinView
            // causes a NullPointerException when navigating away or saving state.
            clearBeduinOverlay(toolbar.overlayHost);

            Context ctx = toolbar.overlayHost.getContext();
            Toggle offerToggle = null;
            if (offerId != null && !offerId.isEmpty()) {
                offerToggle = new Toggle() {
                    @Override
                    public boolean blocked() {
                        return Blacklist.isOfferBlocked(offerId);
                    }

                    @Override
                    public void toggle() {
                        if (Blacklist.isOfferBlocked(offerId)) {
                            Blacklist.removeOffer(offerId);
                        } else {
                            Blacklist.addOffer(offerId, offerTitle, sellerName);
                        }
                    }
                };
            }
            Toggle sellerToggle = null;
            String sellerLabel = sellerName == null || sellerName.isEmpty() ? "Продавец" : sellerName;
            if (userKey != null && !userKey.isEmpty()) {
                sellerToggle = new Toggle() {
                    @Override
                    public boolean blocked() {
                        return Blacklist.isSellerBlocked(userKey, sellerName);
                    }

                    @Override
                    public void toggle() {
                        if (Blacklist.isSellerBlocked(userKey, sellerName)) {
                            Blacklist.removeSeller(userKey, sellerName);
                        } else {
                            Blacklist.addSeller(userKey, sellerName);
                        }
                    }
                };
            }
            if (offerToggle == null && sellerToggle == null) {
                return;
            }
            BeduinOverlayController controller = new BeduinOverlayController(
                    toolbar.overlayHost,
                    toolbar.toolbarRow,
                    toolbar.leadingContainer,
                    toolbar.centerContainer,
                    toolbar.trailingActions,
                    ctx,
                    offerToggle,
                    sellerToggle,
                    sellerLabel);
            toolbar.overlayHost.setTag(ID_BEDUIN_BLOCK_OVERLAY, controller);
            controller.install();
        } catch (Throwable ignored) {
        }
    }

    private static final class BeduinToolbarViews {
        final android.view.ViewGroup overlayHost;
        final android.view.ViewGroup toolbarRow;
        final View leadingContainer;
        final View centerContainer;
        final android.view.ViewGroup trailingActions;

        BeduinToolbarViews(
                android.view.ViewGroup overlayHost,
                android.view.ViewGroup toolbarRow,
                View leadingContainer,
                View centerContainer,
                android.view.ViewGroup trailingActions) {
            this.overlayHost = overlayHost;
            this.toolbarRow = toolbarRow;
            this.leadingContainer = leadingContainer;
            this.centerContainer = centerContainer;
            this.trailingActions = trailingActions;
        }
    }

    /**
     * Locates the frontmost visible Beduin v2 offer toolbar inside
     * {@code #new_beduin_container} / {@code #beduin_container}.
     *
     * <p>Beduin v2 offer cards render a 48dp horizontal {@link android.widget.LinearLayout}
     * row at the top of {@code #beduin_container} with a leading back-button container,
     * an optional center title column, and a trailing right-aligned action container
     * holding Share/Favorite icons. Scanning fragment containers in reverse child order
     * ensures the foreground offer wins when multiple offers are on the backstack.
     */
    private static BeduinToolbarViews findBeduinToolbar(View decor) {
        try {
            Context ctx = decor.getContext();
            int beduinId = ctx.getResources().getIdentifier(
                    "beduin_container", "id", ctx.getPackageName());
            int hostId = ctx.getResources().getIdentifier(
                    "new_beduin_container", "id", ctx.getPackageName());
            View host = hostId == 0 ? null : findFrontmostVisibleViewById(decor, hostId);
            if (hostId != 0 && host == null) {
                // new_beduin_container is unique to AdvertDetailsFragment; never fall back
                // to unrelated @id/beduin_container screens (Search/Profile) if the user
                // already navigated back off the offer screen.
                return null;
            }
            View beduin;
            if (host != null) {
                beduin = beduinId == 0 ? null : findFrontmostVisibleViewById(host, beduinId);
            } else {
                beduin = beduinId == 0 ? null : findFrontmostVisibleViewById(decor, beduinId);
            }
            if (!(beduin instanceof android.view.ViewGroup)
                    || beduin.getWidth() <= 0
                    || beduin.getHeight() <= 0) {
                return null;
            }
            android.view.ViewGroup overlayHost = null;
            if (host instanceof android.widget.FrameLayout) {
                overlayHost = (android.view.ViewGroup) host;
            } else if (beduin.getParent() instanceof android.widget.FrameLayout) {
                overlayHost = (android.view.ViewGroup) beduin.getParent();
            }
            if (overlayHost == null) {
                return null;
            }
            return locateToolbarInsideHost(overlayHost, (android.view.ViewGroup) beduin);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static BeduinToolbarViews locateToolbarInsideHost(
            android.view.ViewGroup overlayHost, android.view.ViewGroup beduin) {
        Context ctx = overlayHost.getContext();
        float d = ctx.getResources().getDisplayMetrics().density;
        int[] beduinLoc = new int[2];
        beduin.getLocationOnScreen(beduinLoc);
        android.widget.LinearLayout row = findBeduinToolbarRow(
                beduin, beduinLoc[1], beduin.getWidth(), d, 0);
        if (row == null) {
            return null;
        }
        int rowWidth = row.getWidth();
        android.view.ViewGroup trailing = null;
        View leading = null;
        View center = null;
        java.util.ArrayList<View> visibleChildren = new java.util.ArrayList<>();
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            if (child == null || !child.isShown() || child.getWidth() <= 0) {
                continue;
            }
            visibleChildren.add(child);
            if (leading == null) {
                leading = child;
            }
            if (child instanceof android.view.ViewGroup
                    && child.getLeft() >= rowWidth / 2
                    && child.getWidth() >= (int) (32 * d)) {
                trailing = (android.view.ViewGroup) child;
            }
        }
        if (trailing == null) {
            return null;
        }
        if (leading == trailing) {
            leading = null;
        }
        if (visibleChildren.size() >= 3) {
            for (int i = 0; i < visibleChildren.size(); i++) {
                View c = visibleChildren.get(i);
                if (c != leading && c != trailing) {
                    center = c;
                    break;
                }
            }
        }
        return new BeduinToolbarViews(overlayHost, row, leading, center, trailing);
    }

    private static boolean containsVisibleTextView(View view) {
        if (view == null || !view.isShown()) {
            return false;
        }
        if (view instanceof android.widget.TextView) {
            CharSequence text = ((android.widget.TextView) view).getText();
            if (text != null && text.toString().trim().length() > 0) {
                return true;
            }
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsVisibleTextView(g.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static View findFrontmostVisibleViewById(View view, int id) {
        if (view == null || !view.isShown()) {
            return null;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View found = findFrontmostVisibleViewById(group.getChildAt(i), id);
                if (found != null) {
                    return found;
                }
            }
        }
        return view.getId() == id && view.getWidth() > 0 && view.getHeight() > 0 ? view : null;
    }

    private static android.widget.LinearLayout findBeduinToolbarRow(
            android.view.ViewGroup group, int beduinTopY, int beduinWidth, float density, int depth) {
        if (group == null || !group.isShown() || depth > 8) {
            return null;
        }
        int minH = (int) (32 * density);
        int maxH = (int) (72 * density);
        int maxTopOffset = (int) (64 * density);
        int minRowWidth = (int) (beduinWidth * 0.75f);

        if (group instanceof android.widget.LinearLayout) {
            android.widget.LinearLayout ll = (android.widget.LinearLayout) group;
            if (ll.getOrientation() == android.widget.LinearLayout.HORIZONTAL
                    && ll.getChildCount() >= 2
                    && ll.getWidth() >= minRowWidth
                    && ll.getHeight() >= minH
                    && ll.getHeight() <= maxH) {
                int[] loc = new int[2];
                ll.getLocationOnScreen(loc);
                int relTop = loc[1] - beduinTopY;
                if (relTop >= -4 && relTop <= maxTopOffset && hasRightSideActionGroup(ll, density)) {
                    return ll;
                }
            }
        }

        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (!(child instanceof android.view.ViewGroup) || !child.isShown()) {
                continue;
            }
            // Skip scrollable feed bodies below the header.
            if (child.getTop() > maxTopOffset + maxH) {
                continue;
            }
            android.widget.LinearLayout found = findBeduinToolbarRow(
                    (android.view.ViewGroup) child, beduinTopY, beduinWidth, density, depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static boolean hasRightSideActionGroup(android.widget.LinearLayout row, float density) {
        int half = row.getWidth() / 2;
        int minBtn = (int) (32 * density);
        for (int i = row.getChildCount() - 1; i >= 0; i--) {
            View child = row.getChildAt(i);
            if (child instanceof android.view.ViewGroup
                    && child.isShown()
                    && child.getLeft() >= half
                    && child.getWidth() >= minBtn
                    && ((android.view.ViewGroup) child).getChildCount() >= 1) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds the seller-profile toolbar's single "block seller" action. Called on
     * the MAIN thread from {@code Blacklist.onSellerToolbar}'s deferred runnable.
     * The name is read here (off the reactive stack) from the profile model:
     * {@code ExtendedProfile.getData().getName()}.
     */
    public static void installSeller(Object userKeyObj, final Object profile) {
        try {
            final String userKey = (userKeyObj instanceof String) ? (String) userKeyObj : null;
            if (userKey == null || userKey.isEmpty()) {
                return;
            }
            String name = null;
            Object data = callObject(profile, "getData");
            if (data != null) {
                name = Blacklist.callString(data, "getName");
            }
            final String sellerName = name;

            View decor = currentDecorView();
            if (decor == null) {
                return;
            }
            Menu menu = toolbarMenu(decor);
            if (menu == null) {
                return;
            }
            Context ctx = decor.getContext();
            final String sellerLabel = sellerName == null || sellerName.isEmpty() ? "Продавец" : sellerName;
            addToggle(menu, ctx, ID_BLOCK_SELLER, "common_ic_block_user_24",
                    "Скрыть продавца",
                    sellerLabel + " в чёрном списке — его объявления скрыты",
                    sellerLabel + " убран из чёрного списка",
                    new Toggle() {
                        @Override
                        public boolean blocked() {
                            return Blacklist.isSellerBlocked(userKey, sellerName);
                        }

                        @Override
                        public void toggle() {
                            if (Blacklist.isSellerBlocked(userKey, sellerName)) {
                                Blacklist.removeSeller(userKey, sellerName);
                            } else {
                                Blacklist.addSeller(userKey, sellerName);
                            }
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    /**
     * Returns the action container used by Avito's newer advert NavBar. Realty
     * adverts commonly use this bar and hide the legacy Toolbar entirely.
     */
    private static android.view.ViewGroup visibleNavBarActions(View root) {
        try {
            Context ctx = root.getContext();
            int id = ctx.getResources().getIdentifier(
                    "nav_bar_actions_container", "id", ctx.getPackageName());
            View actions = id == 0 ? null : findVisibleViewById(root, id);
            return actions instanceof android.view.ViewGroup
                    ? (android.view.ViewGroup) actions : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static View findVisibleViewById(View view, int id) {
        if (view == null) {
            return null;
        }
        if (view.getId() == id && view.isShown()) {
            return view;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findVisibleViewById(group.getChildAt(i), id);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * Locates the advert toolbar's Menu within the window's view tree. Tries the
     * {@code @id/toolbar} first, then falls back to the first {@code Toolbar}-typed
     * view found — both reach the same {@code getMenu()}. Main thread only.
     */
    private static Menu toolbarMenu(View root) {
        try {
            Context ctx = root.getContext();
            int tbId = ctx.getResources().getIdentifier("toolbar", "id", ctx.getPackageName());
            View toolbar = tbId == 0 ? null : root.findViewById(tbId);
            if (toolbar == null) {
                toolbar = findToolbarView(root);
            }
            if (toolbar == null) {
                return null;
            }
            Object menuObj = toolbar.getClass().getMethod("getMenu").invoke(toolbar);
            return menuObj instanceof Menu ? (Menu) menuObj : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Depth-first search for the first {@code Toolbar}-typed view. */
    private static View findToolbarView(View v) {
        if (v == null) {
            return null;
        }
        if (isToolbar(v)) {
            return v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findToolbarView(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean isToolbar(View v) {
        for (Class<?> c = v.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
            if (c.getName().endsWith("Toolbar")) {
                return true;
            }
        }
        return false;
    }

    /** The decor view of the currently-resumed Activity, via the ActivityThread. */
    private static View currentDecorView() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object inst = at.getMethod("currentActivityThread").invoke(null);
            Field activitiesF = at.getDeclaredField("mActivities");
            activitiesF.setAccessible(true);
            Object activities = activitiesF.get(inst);
            if (!(activities instanceof java.util.Map)) {
                return null;
            }
            for (Object record : ((java.util.Map<?, ?>) activities).values()) {
                if (record == null) {
                    continue;
                }
                try {
                    Field pausedF = record.getClass().getDeclaredField("paused");
                    pausedF.setAccessible(true);
                    if (pausedF.getBoolean(record)) {
                        continue;
                    }
                    Field activityF = record.getClass().getDeclaredField("activity");
                    activityF.setAccessible(true);
                    Object activity = activityF.get(record);
                    if (activity instanceof android.app.Activity) {
                        android.view.Window w = ((android.app.Activity) activity).getWindow();
                        if (w != null) {
                            return w.getDecorView();
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---------------------------------------------------------------------

    private interface Toggle {
        boolean blocked();

        void toggle();
    }

    private static void addToggle(Menu menu, final Context ctx, final int id, String iconName,
                                  String title, final String blockedMsg, final String unblockedMsg,
                                  final Toggle toggle) {
        try {
            if (menu.findItem(id) != null) {
                return;
            }
            // order 1 → placed before Avito's items (which start later).
            MenuItem item = menu.add(Menu.NONE, id, 1, title);
            item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
            Drawable icon = drawableByName(ctx, iconName);
            if (icon != null) {
                item.setIcon(applyTint(icon, toggle.blocked(), iconColor(ctx)));
            }
            item.setOnMenuItemClickListener(new MenuItem.OnMenuItemClickListener() {
                @Override
                public boolean onMenuItemClick(final MenuItem mi) {
                    toggle.toggle();
                    boolean nowBlocked = toggle.blocked();
                    mi.setIcon(applyTint(mi.getIcon(), nowBlocked, iconColor(ctx)));
                    if (nowBlocked) {
                        // Offer one-tap undo of the block (no grid tiles on the
                        // detail page, so just re-toggle and recolour the icon).
                        undoBar(ctx, blockedMsg, iconName, true, new Runnable() {
                            @Override
                            public void run() {
                                toggle.toggle();
                                mi.setIcon(applyTint(mi.getIcon(), toggle.blocked(), iconColor(ctx)));
                            }
                        });
                    } else {
                        undoBar(ctx, unblockedMsg, iconName, false, null);
                    }
                    return true;
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void clearBeduinOverlay(android.view.ViewGroup overlayHost) {
        try {
            Object old = overlayHost.getTag(ID_BEDUIN_BLOCK_OVERLAY);
            if (old instanceof BeduinOverlayController) {
                ((BeduinOverlayController) old).detach();
            }
            overlayHost.setTag(ID_BEDUIN_BLOCK_OVERLAY, null);
            View existing = overlayHost.findViewById(ID_BEDUIN_BLOCK_OVERLAY);
            if (existing != null && existing.getParent() == overlayHost) {
                overlayHost.removeView(existing);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Manages the sibling overlay bar inside {@code #new_beduin_container} that
     * holds the block-offer / block-seller buttons for a Beduin v2 offer page.
     *
     * <p>Lives strictly outside {@code BeduinView} so Beduin's internal
     * {@code ContainerHelper.onSaveInstanceState()} never encounters foreign
     * child views. Tracks the Beduin toolbar's position and visibility via
     * layout/attach/window-focus listeners and cleans up all listeners on detach.
     */
    private static final class BeduinOverlayController
            implements View.OnLayoutChangeListener,
            View.OnAttachStateChangeListener,
            android.view.ViewTreeObserver.OnWindowFocusChangeListener,
            Runnable {
        private final android.view.ViewGroup overlayHost;
        private android.view.ViewGroup toolbarRow;
        private View leadingContainer;
        private View centerContainer;
        private android.view.ViewGroup trailingActions;
        private final Context context;
        private final Toggle offerToggle;
        private final Toggle sellerToggle;
        private final String sellerLabel;
        private android.widget.LinearLayout overlayBar;
        private android.widget.ImageButton offerButton;
        private android.widget.ImageButton sellerButton;
        private android.view.ViewTreeObserver registeredVto;
        private boolean detached;

        BeduinOverlayController(
                android.view.ViewGroup overlayHost,
                android.view.ViewGroup toolbarRow,
                View leadingContainer,
                View centerContainer,
                android.view.ViewGroup trailingActions,
                Context context,
                Toggle offerToggle,
                Toggle sellerToggle,
                String sellerLabel) {
            this.overlayHost = overlayHost;
            this.toolbarRow = toolbarRow;
            this.leadingContainer = leadingContainer;
            this.centerContainer = centerContainer;
            this.trailingActions = trailingActions;
            this.context = context;
            this.offerToggle = offerToggle;
            this.sellerToggle = sellerToggle;
            this.sellerLabel = sellerLabel;
        }

        void install() {
            overlayBar = new android.widget.LinearLayout(context);
            overlayBar.setId(ID_BEDUIN_BLOCK_OVERLAY);
            overlayBar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            overlayBar.setGravity(android.view.Gravity.CENTER_VERTICAL);
            overlayBar.setElevation(Math.max(dp(8), toolbarRow.getElevation() + dp(1)));

            int btnSize = dp(40);
            if (offerToggle != null) {
                offerButton = buildActionButton(
                        context, ID_BLOCK_OFFER, "common_ic_block_24",
                        "Скрыть объявление",
                        "Объявление в чёрном списке — скрыто из ленты",
                        "Объявление убрано из чёрного списка",
                        offerToggle);
                overlayBar.addView(offerButton,
                        new android.widget.LinearLayout.LayoutParams(btnSize, btnSize));
            }
            if (sellerToggle != null) {
                sellerButton = buildActionButton(
                        context, ID_BLOCK_SELLER, "common_ic_block_user_24",
                        "Скрыть продавца",
                        sellerLabel + " в чёрном списке — его объявления скрыты",
                        sellerLabel + " убран из чёрного списка",
                        sellerToggle);
                overlayBar.addView(sellerButton,
                        new android.widget.LinearLayout.LayoutParams(btnSize, btnSize));
            }

            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    Math.max(btnSize, toolbarRow.getHeight()),
                    android.view.Gravity.TOP | android.view.Gravity.END);
            overlayHost.addView(overlayBar, lp);

            overlayHost.addOnLayoutChangeListener(this);
            bindToolbarListeners();
            overlayHost.addOnAttachStateChangeListener(this);
            if (overlayHost.isAttachedToWindow()) {
                registerVto();
            }
            syncPositionAndClearance();
        }

        private void bindToolbarListeners() {
            if (trailingActions != null) {
                trailingActions.addOnLayoutChangeListener(this);
            }
            if (toolbarRow != null) {
                toolbarRow.addOnLayoutChangeListener(this);
            }
        }

        private void unbindToolbarListeners() {
            if (trailingActions != null) {
                trailingActions.removeOnLayoutChangeListener(this);
            }
            if (toolbarRow != null) {
                toolbarRow.removeOnLayoutChangeListener(this);
            }
        }

        private boolean rebindToolbarViews() {
            try {
                int beduinId = context.getResources().getIdentifier(
                        "beduin_container", "id", context.getPackageName());
                View beduin = beduinId == 0 ? null
                        : findFrontmostVisibleViewById(overlayHost, beduinId);
                if (!(beduin instanceof android.view.ViewGroup)) {
                    return false;
                }
                BeduinToolbarViews fresh = locateToolbarInsideHost(
                        overlayHost, (android.view.ViewGroup) beduin);
                if (fresh == null || fresh.toolbarRow == null || fresh.trailingActions == null) {
                    return false;
                }
                unbindToolbarListeners();
                toolbarRow = fresh.toolbarRow;
                leadingContainer = fresh.leadingContainer;
                centerContainer = fresh.centerContainer;
                trailingActions = fresh.trailingActions;
                bindToolbarListeners();
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        void detach() {
            detached = true;
            overlayHost.removeOnLayoutChangeListener(this);
            unbindToolbarListeners();
            overlayHost.removeOnAttachStateChangeListener(this);
            overlayHost.removeCallbacks(this);
            unregisterVto();
            if (overlayBar != null && overlayBar.getParent() == overlayHost) {
                overlayHost.removeView(overlayBar);
            }
        }

        private void registerVto() {
            if (detached) {
                return;
            }
            unregisterVto();
            android.view.ViewTreeObserver vto = overlayHost.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.addOnWindowFocusChangeListener(this);
                registeredVto = vto;
            }
        }

        private void unregisterVto() {
            android.view.ViewTreeObserver vto = registeredVto;
            registeredVto = null;
            if (vto != null && vto.isAlive()) {
                vto.removeOnWindowFocusChangeListener(this);
            }
        }

        @Override
        public void onViewAttachedToWindow(View v) {
            registerVto();
            if (!detached) {
                refreshButtons();
                syncPositionAndClearance();
            }
        }

        @Override
        public void onViewDetachedFromWindow(View v) {
            unregisterVto();
            overlayHost.removeCallbacks(this);
            if (!detached) {
                scheduleBeduinBackstackRestore();
            }
        }

        @Override
        public void onWindowFocusChanged(boolean hasFocus) {
            if (hasFocus && !detached) {
                refreshButtons();
                syncPositionAndClearance();
            }
        }

        @Override
        public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                   int oldLeft, int oldTop, int oldRight, int oldBottom) {
            if (detached) {
                return;
            }
            overlayHost.removeCallbacks(this);
            overlayHost.post(this);
        }

        @Override
        public void run() {
            if (detached) {
                return;
            }
            syncPositionAndClearance();
        }

        private void refreshButtons() {
            try {
                if (offerButton != null && offerToggle != null) {
                    offerButton.setImageDrawable(applyTint(
                            drawableByName(context, "common_ic_block_24"),
                            offerToggle.blocked(),
                            iconColor(context)));
                }
                if (sellerButton != null && sellerToggle != null) {
                    sellerButton.setImageDrawable(applyTint(
                            drawableByName(context, "common_ic_block_user_24"),
                            sellerToggle.blocked(),
                            iconColor(context)));
                }
            } catch (Throwable ignored) {
            }
        }

        private void syncPositionAndClearance() {
            try {
                if (overlayBar == null || detached) {
                    return;
                }
                if (!overlayHost.isShown() || overlayHost.getWidth() <= 0) {
                    overlayBar.setVisibility(View.GONE);
                    return;
                }
                if (toolbarRow == null || !toolbarRow.isShown()
                        || trailingActions == null || !trailingActions.isShown()
                        || trailingActions.getWidth() <= 0) {
                    if (!rebindToolbarViews()
                            || !toolbarRow.isShown()
                            || !trailingActions.isShown()
                            || trailingActions.getWidth() <= 0) {
                        overlayBar.setVisibility(View.GONE);
                        return;
                    }
                }
                int[] hostLoc = new int[2];
                int[] rowLoc = new int[2];
                int[] trailingLoc = new int[2];
                overlayHost.getLocationOnScreen(hostLoc);
                toolbarRow.getLocationOnScreen(rowLoc);
                trailingActions.getLocationOnScreen(trailingLoc);

                int topMargin = Math.max(0, rowLoc[1] - hostLoc[1] - overlayHost.getPaddingTop());
                int trailingLeftInHost = trailingLoc[0] - hostLoc[0];
                int rightMargin = Math.max(0,
                        overlayHost.getWidth() - overlayHost.getPaddingRight() - trailingLeftInHost);
                int rowHeight = Math.max(dp(40), toolbarRow.getHeight());
                float targetElev = Math.max(dp(8), toolbarRow.getElevation() + dp(1));
                if (overlayBar.getElevation() < targetElev) {
                    overlayBar.setElevation(targetElev);
                }

                android.view.ViewGroup.LayoutParams rawLp = overlayBar.getLayoutParams();
                if (rawLp instanceof android.widget.FrameLayout.LayoutParams) {
                    android.widget.FrameLayout.LayoutParams lp =
                            (android.widget.FrameLayout.LayoutParams) rawLp;
                    if (lp.topMargin != topMargin
                            || lp.rightMargin != rightMargin
                            || lp.height != rowHeight) {
                        lp.topMargin = topMargin;
                        lp.rightMargin = rightMargin;
                        lp.height = rowHeight;
                        overlayBar.setLayoutParams(lp);
                    }
                }
                if (overlayBar.getVisibility() != View.VISIBLE) {
                    overlayBar.setVisibility(View.VISIBLE);
                }

                // Keep the scrolled title clear of our overlay buttons without adding
                // any child Views inside BeduinView's ContainerHelper tree. Only shrink
                // leadingContainer on 3-column toolbars where it is solely a spacer.
                int buttonCount = (offerToggle != null ? 1 : 0) + (sellerToggle != null ? 1 : 0);
                int neededEndPad = buttonCount * dp(40) + dp(4);
                if (centerContainer != null
                        && leadingContainer != null
                        && !containsVisibleTextView(leadingContainer)) {
                    android.view.ViewGroup.LayoutParams leadLp = leadingContainer.getLayoutParams();
                    int targetWidth = dp(48);
                    if (leadLp != null && leadLp.width > dp(56)) {
                        leadLp.width = targetWidth;
                        leadingContainer.setLayoutParams(leadLp);
                    }
                }
                if (centerContainer != null && centerContainer.getPaddingRight() < neededEndPad) {
                    centerContainer.setPadding(
                            centerContainer.getPaddingLeft(),
                            centerContainer.getPaddingTop(),
                            neededEndPad,
                            centerContainer.getPaddingBottom());
                }
            } catch (Throwable ignored) {
            }
        }

        private int dp(int value) {
            return Math.max(1, (int) (value
                    * context.getResources().getDisplayMetrics().density + 0.5f));
        }
    }

    private static android.widget.ImageButton buildActionButton(
            final Context context,
            final int id,
            final String iconName,
            final String title,
            final String blockedMsg,
            final String unblockedMsg,
            final Toggle toggle) {
        final android.widget.ImageButton button = new android.widget.ImageButton(context);
        int pad = Math.max(1, (int) (8 * context.getResources().getDisplayMetrics().density + 0.5f));
        button.setId(id);
        button.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        button.setPadding(pad, pad, pad, pad);
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        button.setContentDescription(title);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            button.setTooltipText(title);
        }
        try {
            android.util.TypedValue value = new android.util.TypedValue();
            if (context.getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless, value, true)
                    && value.resourceId != 0) {
                button.setBackgroundResource(value.resourceId);
            } else {
                button.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            }
        } catch (Throwable ignored) {
            button.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        }
        button.setImageDrawable(applyTint(
                drawableByName(context, iconName), toggle.blocked(), iconColor(context)));
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    toggle.toggle();
                    final boolean nowBlocked = toggle.blocked();
                    button.setImageDrawable(applyTint(
                            drawableByName(context, iconName), nowBlocked, iconColor(context)));
                    if (nowBlocked) {
                        undoBar(context, blockedMsg, iconName, true, new Runnable() {
                            @Override
                            public void run() {
                                toggle.toggle();
                                button.setImageDrawable(applyTint(
                                        drawableByName(context, iconName),
                                        toggle.blocked(),
                                        iconColor(context)));
                            }
                        });
                    } else {
                        undoBar(context, unblockedMsg, iconName, false, null);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        return button;
    }

    private static void clearNavBarToggle(android.view.ViewGroup container, int id) {
        try {
            Object old = container.getTag(id);
            if (old instanceof NavBarToggleInstaller) {
                NavBarToggleInstaller installer = (NavBarToggleInstaller) old;
                container.removeOnLayoutChangeListener(installer);
                container.removeCallbacks(installer);
            }
            container.setTag(id, null);
            View existing = container.findViewById(id);
            if (existing != null && existing.getParent() == container) {
                container.removeView(existing);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void addNavBarToggle(android.view.ViewGroup container, Context ctx, int id,
                                        String iconName, String title, String blockedMsg,
                                        String unblockedMsg, Toggle toggle) {
        try {
            NavBarToggleInstaller installer = new NavBarToggleInstaller(
                    container, ctx, id, iconName, title, blockedMsg, unblockedMsg, toggle);
            container.setTag(id, installer);
            container.addOnLayoutChangeListener(installer);
            installer.run();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Avito rebuilds the custom NavBar's children when favorite/share state
     * changes. Keep each injected action bound to the persistent container and
     * restore it after such a rebuild.
     */
    private static final class NavBarToggleInstaller
            implements View.OnLayoutChangeListener, Runnable {
        private final android.view.ViewGroup container;
        private final Context context;
        private final int id;
        private final String iconName;
        private final String title;
        private final String blockedMsg;
        private final String unblockedMsg;
        private final Toggle toggle;

        NavBarToggleInstaller(android.view.ViewGroup container, Context context, int id,
                              String iconName, String title, String blockedMsg,
                              String unblockedMsg, Toggle toggle) {
            this.container = container;
            this.context = context;
            this.id = id;
            this.iconName = iconName;
            this.title = title;
            this.blockedMsg = blockedMsg;
            this.unblockedMsg = unblockedMsg;
            this.toggle = toggle;
        }

        @Override
        public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                   int oldLeft, int oldTop, int oldRight, int oldBottom) {
            try {
                if (container.findViewById(id) == null) {
                    container.removeCallbacks(this);
                    container.post(this);
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void run() {
            try {
                if (!container.isShown()) {
                    return;
                }
                View existing = container.findViewById(id);
                android.widget.ImageButton button;
                if (existing instanceof android.widget.ImageButton
                        && existing.getParent() == container) {
                    button = (android.widget.ImageButton) existing;
                } else {
                    if (existing != null && existing.getParent() == container) {
                        container.removeView(existing);
                    }
                    button = createButton();
                    int size = dp(40);
                    android.widget.LinearLayout.LayoutParams params =
                            new android.widget.LinearLayout.LayoutParams(size, size);
                    container.addView(button, params);
                }
                bind(button);
            } catch (Throwable ignored) {
            }
        }

        private android.widget.ImageButton createButton() {
            android.widget.ImageButton button = new android.widget.ImageButton(context);
            button.setId(id);
            button.setScaleType(android.widget.ImageView.ScaleType.CENTER);
            button.setPadding(dp(8), dp(8), dp(8), dp(8));
            button.setMinimumWidth(0);
            button.setMinimumHeight(0);
            button.setContentDescription(title);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                button.setTooltipText(title);
            }
            try {
                android.util.TypedValue value = new android.util.TypedValue();
                if (context.getTheme().resolveAttribute(
                        android.R.attr.selectableItemBackgroundBorderless, value, true)
                        && value.resourceId != 0) {
                    button.setBackgroundResource(value.resourceId);
                } else {
                    button.setBackgroundColor(android.graphics.Color.TRANSPARENT);
                }
            } catch (Throwable ignored) {
                button.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            }
            return button;
        }

        private void bind(final android.widget.ImageButton button) {
            refresh(button);
            button.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        toggle.toggle();
                        final boolean nowBlocked = toggle.blocked();
                        refresh(button);
                        if (nowBlocked) {
                            undoBar(context, blockedMsg, iconName, true, new Runnable() {
                                @Override
                                public void run() {
                                    toggle.toggle();
                                    refresh(button);
                                }
                            });
                        } else {
                            undoBar(context, unblockedMsg, iconName, false, null);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        private void refresh(android.widget.ImageButton button) {
            try {
                button.setImageDrawable(applyTint(
                        drawableByName(context, iconName), toggle.blocked(), iconColor(context)));
            } catch (Throwable ignored) {
            }
        }

        private int dp(int value) {
            return Math.max(1, (int) (value
                    * context.getResources().getDisplayMetrics().density + 0.5f));
        }
    }

    /**
     * Blocked → red, not blocked → {@code unblockedColor}. The toolbar icon sits on the
     * themed app bar (white on the light theme), so it passes an adaptive colour
     * ({@link #iconColor}); the dark toast/undo popups pass white.
     */
    private static Drawable applyTint(Drawable icon, boolean blocked, int unblockedColor) {
        if (icon == null) {
            return null;
        }
        try {
            int color = blocked ? 0xFFFF4053 : unblockedColor;
            Drawable d = icon.mutate();
            // SRC_IN forces a solid recolour even on multi-colour assets, so both the
            // synthesized glyph and Avito's own icons render as a flat single-colour shape.
            d.setColorFilter(new android.graphics.PorterDuffColorFilter(
                    color, android.graphics.PorterDuff.Mode.SRC_IN));
            return d;
        } catch (Throwable ignored) {
            return icon;
        }
    }

    /**
     * Adaptive colour for the un-blocked toolbar icon: Avito's primary content colour
     * ("black" attr — dark on the light theme, light on the dark theme), so the icon
     * stays visible on both. (A hardcoded white vanished on the white theme.) Falls
     * back to the platform primary text colour, then white as a last resort.
     */
    private static int iconColor(Context ctx) {
        try {
            int id = ctx.getResources().getIdentifier("black", "attr", ctx.getPackageName());
            if (id != 0) {
                android.util.TypedValue tv = new android.util.TypedValue();
                if (ctx.getTheme().resolveAttribute(id, tv, true)) {
                    return tv.resourceId != 0
                            ? ctx.getResources().getColor(tv.resourceId, ctx.getTheme())
                            : tv.data;
                }
            }
            android.util.TypedValue tv = new android.util.TypedValue();
            if (ctx.getTheme().resolveAttribute(android.R.attr.textColorPrimary, tv, true)) {
                return tv.resourceId != 0
                        ? ctx.getResources().getColor(tv.resourceId, ctx.getTheme())
                        : tv.data;
            }
        } catch (Throwable ignored) {
        }
        return 0xFFFFFFFF;
    }

    private static Drawable drawableByName(Context ctx, String name) {
        try {
            int id = ctx.getResources().getIdentifier(name, "drawable", ctx.getPackageName());
            if (id != 0) {
                return ctx.getResources().getDrawable(id, ctx.getTheme());
            }
        } catch (Throwable ignored) {
        }
        // Older builds may not ship the named asset — synthesize a no-entry glyph so
        // the action still renders as an icon (and not as bare text in the bar).
        return synthBlockIcon(ctx);
    }

    /** A white "no-entry" (circle + slash) icon, drawn in code; tinted by the caller. */
    private static Drawable synthBlockIcon(Context ctx) {
        try {
            float d = ctx.getResources().getDisplayMetrics().density;
            int size = Math.max(1, (int) (24 * d));
            android.graphics.Bitmap bmp =
                    android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(2f * d);
            paint.setColor(0xFFFFFFFF);
            float cx = size / 2f, cy = size / 2f;
            float r = size / 2f - 2f * d;
            canvas.drawCircle(cx, cy, r, paint);
            double a = Math.PI / 4;
            float dx = (float) (r * Math.cos(a)), dy = (float) (r * Math.sin(a));
            canvas.drawLine(cx - dx, cy + dy, cx + dx, cy - dy, paint);
            return new android.graphics.drawable.BitmapDrawable(ctx.getResources(), bmp);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Finds a View reachable from the presenter so we can reach the window's
     * toolbar. Surgical (no deep graph walk): the presenter's navbar holder is a
     * field whose type *declares* a View field; we read only that holder and its
     * View. Avoids traversing the presenter's whole DI graph on the main thread.
     */
    private static View findView(Object presenter) {
        try {
            Class<?> pc = presenter.getClass();
            // A direct View field on the presenter, if any.
            for (Field f : pc.getDeclaredFields()) {
                if (View.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object v = f.get(presenter);
                    if (v instanceof View) {
                        return (View) v;
                    }
                }
            }
            // Otherwise the navbar holder: an Avito-typed field whose class declares
            // a View field. Only that holder + its View are read.
            for (Field f : pc.getDeclaredFields()) {
                Class<?> t = f.getType();
                if (t.isPrimitive() || t.isInterface() || !t.getName().startsWith("com.avito")) {
                    continue;
                }
                Field viewField = null;
                for (Field inner : t.getDeclaredFields()) {
                    if (View.class.isAssignableFrom(inner.getType())) {
                        viewField = inner;
                        break;
                    }
                }
                if (viewField == null) {
                    continue;
                }
                f.setAccessible(true);
                Object holder = f.get(presenter);
                if (holder == null) {
                    continue;
                }
                viewField.setAccessible(true);
                Object v = viewField.get(holder);
                if (v instanceof View) {
                    return (View) v;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object callObject(Object target, String method) {
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---------------------------------------------------------------------
    // Undo bar — a Snackbar-style transient bar (a real, touchable View added
    // to the Activity, unlike a Toast which can't carry a tappable button).
    // Shown after a block so the action can be reversed with one tap, instead
    // of putting an undo control on every hidden tile.
    // ---------------------------------------------------------------------

    private static final long UNDO_BAR_MS = 5000L;
    private static final android.os.Handler undoHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static android.view.View activeUndoBar;
    private static final Runnable autoDismiss = new Runnable() {
        @Override
        public void run() {
            dismissUndoBar();
        }
    };

    /**
     * Shows a dark pill as a real bottom-anchored View with an optional action.
     * Auto-dismisses after a few seconds.
     * Falls back to a plain toast (no undo) if no hosting Activity is reachable.
     */
    public static void undoBar(Context ctx, String message, String iconName,
                               boolean blocked, final Runnable onUndo) {
        try {
            android.app.Activity activity = activityOf(ctx);
            android.view.ViewGroup content = activity == null
                    ? null : (android.view.ViewGroup) activity.findViewById(android.R.id.content);
            if (content == null) {
                android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            dismissUndoBar();

            float d = ctx.getResources().getDisplayMetrics().density;
            android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xFF2B2B2B);
            bg.setCornerRadius(24f * d);
            row.setBackground(bg);
            row.setElevation(8f * d);
            row.setPadding((int) (20 * d), (int) (13 * d), (int) (12 * d), (int) (13 * d));

            Drawable icon = drawableByName(ctx, iconName);
            if (icon != null) {
                android.widget.ImageView iv = new android.widget.ImageView(ctx);
                iv.setImageDrawable(applyTint(icon, blocked, 0xFFFFFFFF));
                int size = (int) (20 * d);
                android.widget.LinearLayout.LayoutParams ip =
                        new android.widget.LinearLayout.LayoutParams(size, size);
                ip.rightMargin = (int) (12 * d);
                row.addView(iv, ip);
            }

            android.widget.TextView tv = new android.widget.TextView(ctx);
            tv.setText(message);
            tv.setTextColor(0xFFFFFFFF);
            tv.setTextSize(14f);
            android.widget.LinearLayout.LayoutParams tp = new android.widget.LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tp.rightMargin = (int) (8 * d);
            row.addView(tv, tp);

            if (onUndo != null) {
                android.widget.TextView undo = new android.widget.TextView(ctx);
                undo.setText("Отменить");
                undo.setAllCaps(true);
                undo.setTextSize(14f);
                undo.setTextColor(accentColor(ctx));
                undo.setPadding((int) (12 * d), (int) (8 * d), (int) (8 * d), (int) (8 * d));
                undo.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        try {
                            onUndo.run();
                        } catch (Throwable ignored) {
                        }
                        dismissUndoBar();
                    }
                });
                row.addView(undo);
            }

            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
            int m = (int) (16 * d);
            // Sit above Avito's bottom navigation bar.
            lp.setMargins(m, m, m, (int) (72 * d));
            content.addView(row, lp);
            activeUndoBar = row;

            undoHandler.removeCallbacks(autoDismiss);
            undoHandler.postDelayed(autoDismiss, UNDO_BAR_MS);
        } catch (Throwable ignored) {
            try {
                android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_LONG).show();
            } catch (Throwable t2) {
            }
        }
    }

    private static void dismissUndoBar() {
        undoHandler.removeCallbacks(autoDismiss);
        android.view.View bar = activeUndoBar;
        activeUndoBar = null;
        try {
            if (bar != null && bar.getParent() instanceof android.view.ViewGroup) {
                ((android.view.ViewGroup) bar.getParent()).removeView(bar);
            }
        } catch (Throwable ignored) {
        }
    }

    private static android.app.Activity activityOf(Context ctx) {
        while (ctx instanceof android.content.ContextWrapper) {
            if (ctx instanceof android.app.Activity) {
                return (android.app.Activity) ctx;
            }
            ctx = ((android.content.ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }

    /** Avito's accent ("blue") for the undo action, with a light-blue fallback. */
    private static int accentColor(Context ctx) {
        try {
            int id = ctx.getResources().getIdentifier("blue", "attr", ctx.getPackageName());
            if (id != 0) {
                android.util.TypedValue tv = new android.util.TypedValue();
                if (ctx.getTheme().resolveAttribute(id, tv, true)) {
                    if (tv.resourceId != 0) {
                        return ctx.getResources().getColor(tv.resourceId, ctx.getTheme());
                    }
                    return tv.data;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0xFF6CB4FF;
    }
}
