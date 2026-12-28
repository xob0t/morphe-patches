package app.avito.morphe;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

import app.avito.blacklist.Blacklist;

/**
 * Runtime cleanup of the "Реклама скрыта" (ad hidden) empty-ad placeholder.
 *
 * <p>With the ad SDK removed by the Remove-ads patch, Avito's feed still reserves
 * ad slots and renders an empty stub card (id {@code ad_empty}; layouts
 * {@code empty_ad_stub} / {@code ad_avl_unavailable}). That stub is a
 * RecyclerView item whose height is set by the adapter at bind time, so hiding it
 * in the layout XML has no effect. Instead we collapse the bound item view here on
 * every adapter bind, keyed on the stable {@code ad_empty} resource id.
 *
 * <p>The stub has its own RecyclerView view type, so a holder created for it is
 * only ever rebound as a stub — collapsing it per instance is safe and needs no
 * restore. Fully defensive: any failure leaves the row untouched.
 *
 * <p>Server-driven Beduin v2 feeds (the newer search results screen) render the
 * same stub from an ad banner component instead; those are dropped from the list
 * before display by {@link #withoutBeduinAdBanners}, together with the promo
 * banners the feed embeds. The legacy SERP drops the same promo banner models via
 * {@link #withoutSerpBanners}.
 */
public final class AdCleanup {

    /**
     * Beduin v2 ad slots: grid children laid out as {@code itemType=advBanner}, or
     * server ad components ({@code componentType=Adv<Name>}, e.g.
     * {@code AdvUniversalSearchBanner}; not {@code Advert...}). Also the promo
     * banners Beduin v2 search embeds through {@code BuyerFeedNativeWrapper},
     * keyed by their SERP element type: legacy banner models (e.g.
     * {@code itemType=actionPromoBanner}) and server-driven content widgets
     * ({@code itemType=beduinV2ContentWidget}, e.g. "Упростили перепродажу").
     */
    private static final java.util.regex.Pattern BEDUIN_AD_COMPONENT =
            java.util.regex.Pattern.compile(
                    "itemType=advBanner\\b|componentType=Adv[A-Z]"
                            + "|itemType=(?:actionPromoBanner|info_banner|discount_banner|uspBannerWidget"
                            + "|heroBannerWidget|heroBannerSnippetsWidget|brandspaceWidget|beduinV2ContentWidget)\\b");

    /**
     * Personal-banner rows in My listings: either a direct banner item or a
     * stateless Beduin item with the feature's dedicated view-type prefix.
     * Match the stable Kotlin model markers, since their classes are minified.
     */
    private static final java.util.regex.Pattern USER_ADVERTS_BANNER_ITEM =
            java.util.regex.Pattern.compile(
                    "^DirectBeduinBannerItem\\("
                            + "|^BeduinItem\\(stringId=[^,]*, viewType=personal_banner_item");

    private static final String SUGGEST_BANNER_CLASS =
            "com.avito.android.remote.model.search.suggest.BannerSuggestItem";
    private static final String SUGGEST_BUBBLES_CLASS =
            "com.avito.android.remote.model.search.suggest.BubblesSuggestItem";
    private static final String SUGGEST_GAP_CLASS =
            "com.avito.android.remote.model.search.suggest.GapSuggestItem";
    private static final String SUGGEST_TITLE_CLASS =
            "com.avito.android.remote.model.search.suggest.TitleSuggestItem";
    private static final String SUGGEST_ANALYTICS_CLASS =
            "com.avito.android.remote.model.search.suggest.SuggestAnalyticsEvent";
    private static final String SUGGEST_DEEPLINK_CLASS =
            "com.avito.android.remote.model.search.suggest.SuggestDeeplink";
    private static final Object DROPPED_TITLE_SENTINEL = new Object();

    /** Clickstream parameter keys that identify an ad/promo search suggestion. */
    private static final java.util.regex.Pattern SUGGEST_AD_PARAM_KEY =
            java.util.regex.Pattern.compile(
                    "^(?:suggest_)?(?:ad|adv|promo|banner|campaign|brandspace)_id$");

    /** {@code sgt_item_type} / {@code suggest_l1_source} values marking promo/ad rows. */
    private static final java.util.regex.Pattern SUGGEST_AD_TYPE_OR_SOURCE =
            java.util.regex.Pattern.compile(
                    "promo|banner|brandspace|sponsor|custom_deeplink|(?:^|[-_])adv?(?:$|[-_])");

    private static final java.util.concurrent.ConcurrentMap<Class<?>, java.lang.reflect.Method>
            SUGGEST_ACTIONS_METHODS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<Class<?>> NO_SUGGEST_ACTIONS_METHOD =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static volatile java.lang.reflect.Method suggestAnalyticsParamsMethod;
    private static volatile java.lang.reflect.Method suggestDeeplinkGetterMethod;
    private static volatile java.lang.reflect.Method bubblesItemsGetterMethod;
    private static volatile java.lang.reflect.Constructor<?> bubblesCtor;

    /**
     * Returns the obfuscated {@code BrandspaceLink} class name (dot-separated),
     * baked at patch time by {@code RemoveAdsPatch} when present in the target APK.
     */
    public static String brandspaceLinkClassName() {
        return "";
    }

    /**
     * Returns the obfuscated {@code SerpBeduinV2Widget} class name (dot-separated),
     * baked at patch time by {@code RemoveAdsPatch} when present in the target APK.
     */
    public static String serpBeduinV2WidgetClassName() {
        return "";
    }

    /**
     * Filters ad and promotional suggestions out of {@code SuggestResponse.getResult()}
     * before the MVI reducer converts them into {@code SearchSuggestFragment} rows.
     *
     * <p>Resilient across icon/text camouflage (e.g. promo rows disguised with a
     * search-history or reformulation icon) because detection keys on structural
     * server metadata rather than localized copy or icon appearance:
     * <ol>
     *   <li>Dedicated banner/promo {@code SuggestItem} subclasses ({@code BannerSuggestItem}).</li>
     *   <li>Clickstream attribution parameters ({@code suggest_ad_id}, {@code promo_id},
     *       {@code sgt_item_type=static_promo|custom_deeplink|...}).</li>
     *   <li>Promotional deeplink targets ({@code BrandspaceLink}).</li>
     * </ol>
     * Also filters ad bubbles inside {@code BubblesSuggestItem} and collapses
     * leading/duplicate {@code GapSuggestItem}s left behind after removal. Fail-open.
     */
    public static java.util.List<?> withoutSearchSuggestAds(java.util.List<?> items) {
        if (items == null || items.isEmpty()) {
            return items;
        }
        try {
            java.util.ArrayList<Object> kept = null;
            boolean droppedTopLevel = false;
            int lastTitleKeptIndex = -1;
            boolean titleHasKeptContent = false;
            boolean titleHadDroppedContent = false;
            for (int i = 0; i < items.size(); i++) {
                Object item = items.get(i);
                if (item == null) {
                    if (kept != null) {
                        kept.add(null);
                    }
                    continue;
                }
                if (isSuggestTitle(item)) {
                    if (kept != null
                            && lastTitleKeptIndex >= 0
                            && titleHadDroppedContent
                            && !titleHasKeptContent) {
                        kept.set(lastTitleKeptIndex, DROPPED_TITLE_SENTINEL);
                    }
                    lastTitleKeptIndex = kept != null ? kept.size() : i;
                    titleHasKeptContent = false;
                    titleHadDroppedContent = false;
                    if (kept != null) {
                        kept.add(item);
                    }
                    continue;
                }
                Object replacement = filterSuggestItem(item);
                if (replacement != item) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(items.subList(0, i));
                    }
                    if (replacement != null) {
                        kept.add(replacement);
                        if (!isSuggestGap(replacement)) {
                            titleHasKeptContent = true;
                        }
                    } else {
                        droppedTopLevel = true;
                        titleHadDroppedContent = true;
                    }
                } else {
                    if (kept != null) {
                        kept.add(item);
                    }
                    if (!isSuggestGap(item)) {
                        titleHasKeptContent = true;
                    }
                }
            }
            if (kept == null) {
                return items;
            }
            if (lastTitleKeptIndex >= 0 && titleHadDroppedContent && !titleHasKeptContent) {
                kept.set(lastTitleKeptIndex, DROPPED_TITLE_SENTINEL);
            }
            if (!droppedTopLevel) {
                return kept;
            }
            boolean hadLeadingGap = isSuggestGap(items.get(0));
            boolean hadTrailingGap = isSuggestGap(items.get(items.size() - 1));
            return collapseRedundantSuggestGaps(kept, hadLeadingGap, hadTrailingGap);
        } catch (Throwable ignored) {
            return items;
        }
    }

    /** Returns {@code item} unchanged, a filtered replacement, or {@code null} to drop. */
    private static Object filterSuggestItem(Object item) {
        Class<?> cls = item.getClass();
        String clsName = cls.getName();
        if (SUGGEST_BANNER_CLASS.equals(clsName)) {
            return null;
        }
        String simpleName = cls.getSimpleName();
        if (simpleName.contains("Banner")
                || simpleName.contains("Promo")
                || (simpleName.contains("Adv") && !simpleName.contains("Advert"))) {
            return null;
        }
        if (SUGGEST_BUBBLES_CLASS.equals(clsName)) {
            return filterSuggestBubbles(item);
        }
        java.util.List<?> actions = suggestActionsOf(item);
        if (actions != null && isAdSuggestActions(actions)) {
            return null;
        }
        return item;
    }

    private static Object filterSuggestBubbles(Object bubblesItem) {
        try {
            java.lang.reflect.Method getItems = bubblesItemsGetterMethod;
            if (getItems == null) {
                getItems = bubblesItem.getClass().getMethod("getItems");
                bubblesItemsGetterMethod = getItems;
            }
            Object raw = getItems.invoke(bubblesItem);
            if (!(raw instanceof java.util.List)) {
                return bubblesItem;
            }
            java.util.List<?> bubbles = (java.util.List<?>) raw;
            if (bubbles.isEmpty()) {
                return bubblesItem;
            }
            java.util.ArrayList<Object> kept = null;
            for (int i = 0; i < bubbles.size(); i++) {
                Object bubble = bubbles.get(i);
                java.util.List<?> actions = bubble == null ? null : suggestActionsOf(bubble);
                boolean ad = actions != null && isAdSuggestActions(actions);
                if (ad) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(bubbles.subList(0, i));
                    }
                } else if (kept != null) {
                    kept.add(bubble);
                }
            }
            if (kept == null) {
                return bubblesItem;
            }
            if (kept.isEmpty()) {
                return null;
            }
            java.lang.reflect.Constructor<?> ctor = bubblesCtor;
            if (ctor == null) {
                ctor = bubblesItem.getClass().getConstructor(java.util.List.class);
                bubblesCtor = ctor;
            }
            return ctor.newInstance(kept);
        } catch (Throwable ignored) {
            return bubblesItem;
        }
    }

    private static java.util.List<?> suggestActionsOf(Object item) {
        Class<?> cls = item.getClass();
        if (NO_SUGGEST_ACTIONS_METHOD.contains(cls)) {
            return null;
        }
        java.lang.reflect.Method method = SUGGEST_ACTIONS_METHODS.get(cls);
        if (method == null) {
            try {
                method = cls.getMethod("getActions");
                SUGGEST_ACTIONS_METHODS.put(cls, method);
            } catch (NoSuchMethodException e) {
                NO_SUGGEST_ACTIONS_METHOD.add(cls);
                return null;
            } catch (Throwable ignored) {
                return null;
            }
        }
        try {
            Object raw = method.invoke(item);
            return raw instanceof java.util.List ? (java.util.List<?>) raw : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isAdSuggestActions(java.util.List<?> actions) {
        String brandspaceClass = brandspaceLinkClassName();
        for (int i = 0; i < actions.size(); i++) {
            Object action = actions.get(i);
            if (action == null) {
                continue;
            }
            String actionCls = action.getClass().getName();
            if (SUGGEST_ANALYTICS_CLASS.equals(actionCls)) {
                if (isAdSuggestAnalytics(action)) {
                    return true;
                }
            } else if (SUGGEST_DEEPLINK_CLASS.equals(actionCls)) {
                if (isAdSuggestDeeplink(action, brandspaceClass)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isAdSuggestAnalytics(Object analyticsAction) {
        try {
            java.lang.reflect.Method getParams = suggestAnalyticsParamsMethod;
            if (getParams == null) {
                getParams = analyticsAction.getClass().getMethod("getParameters");
                suggestAnalyticsParamsMethod = getParams;
            }
            Object raw = getParams.invoke(analyticsAction);
            if (!(raw instanceof java.util.Map)) {
                return false;
            }
            java.util.Map<?, ?> params = (java.util.Map<?, ?>) raw;
            for (java.util.Map.Entry<?, ?> entry : params.entrySet()) {
                Object rawKey = entry.getKey();
                Object rawVal = entry.getValue();
                if (rawKey == null || rawVal == null) {
                    continue;
                }
                String key = rawKey.toString().trim().toLowerCase(java.util.Locale.ROOT);
                String val = rawVal.toString().trim();
                if (val.isEmpty() || "null".equalsIgnoreCase(val)) {
                    continue;
                }
                if (SUGGEST_AD_PARAM_KEY.matcher(key).matches()) {
                    if (!"0".equals(val) && !"false".equalsIgnoreCase(val)) {
                        return true;
                    }
                } else if ("sgt_item_type".equals(key) || "suggest_l1_source".equals(key)) {
                    if (SUGGEST_AD_TYPE_OR_SOURCE.matcher(val.toLowerCase(java.util.Locale.ROOT)).find()) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isAdSuggestDeeplink(Object deeplinkAction, String brandspaceClass) {
        try {
            java.lang.reflect.Method getDeepLink = suggestDeeplinkGetterMethod;
            if (getDeepLink == null) {
                getDeepLink = deeplinkAction.getClass().getMethod("getDeepLink");
                suggestDeeplinkGetterMethod = getDeepLink;
            }
            Object link = getDeepLink.invoke(deeplinkAction);
            if (link == null) {
                return false;
            }
            Class<?> linkCls = link.getClass();
            if (brandspaceClass != null
                    && !brandspaceClass.isEmpty()
                    && brandspaceClass.equals(linkCls.getName())) {
                return true;
            }
            String simple = linkCls.getSimpleName().toLowerCase(java.util.Locale.ROOT);
            return simple.contains("brandspace")
                    || simple.contains("promo")
                    || simple.contains("banner");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isSuggestGap(Object item) {
        return item != null && SUGGEST_GAP_CLASS.equals(item.getClass().getName());
    }

    private static boolean isSuggestTitle(Object item) {
        return item != null && SUGGEST_TITLE_CLASS.equals(item.getClass().getName());
    }

    private static java.util.List<Object> collapseRedundantSuggestGaps(
            java.util.ArrayList<Object> items, boolean hadLeadingGap, boolean hadTrailingGap) {
        java.util.ArrayList<Object> cleaned = new java.util.ArrayList<>(items.size());
        boolean prevWasGap = !hadLeadingGap; // Drop leading gaps unless the server sent one originally.
        for (int i = 0; i < items.size(); i++) {
            Object item = items.get(i);
            if (item == DROPPED_TITLE_SENTINEL) {
                continue;
            }
            boolean isGap = isSuggestGap(item);
            if (isGap && prevWasGap) {
                continue;
            }
            cleaned.add(item);
            prevWasGap = isGap;
        }
        if (!hadTrailingGap) {
            while (!cleaned.isEmpty() && isSuggestGap(cleaned.get(cleaned.size() - 1))) {
                cleaned.remove(cleaned.size() - 1);
            }
        }
        return cleaned;
    }

    /**
     * Removes both personal-banner renderers before My listings submits its
     * items to the adapter. Ordinary listings and unrelated Beduin items stay
     * in their original order. The input list is never changed. Fail-open.
     */
    public static java.util.List<?> withoutUserAdvertsBanners(java.util.List<?> items) {
        if (items == null || items.isEmpty()) {
            return items;
        }
        try {
            java.util.ArrayList<Object> kept = null;
            for (int i = 0; i < items.size(); i++) {
                Object item = items.get(i);
                boolean banner = item != null
                        && USER_ADVERTS_BANNER_ITEM.matcher(String.valueOf(item)).find();
                if (banner) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(items.subList(0, i));
                    }
                } else if (kept != null) {
                    kept.add(item);
                }
            }
            return kept == null ? items : kept;
        } catch (Throwable ignored) {
            return items;
        }
    }

    /**
     * Legacy SERP promo banner models (network {@code SerpElement}s), matching the
     * Beduin v2 item types above. Alert and map banners are informational and kept.
     *
     * <p>Also Avito's own ads embedded in the search response
     * ({@code embeddedAdvBanner}). They need no ad SDK, so they still load. Each one
     * renders a full Beduin screen into its row on every bind, while the
     * resource patch keeps that row hidden. That cost 1-3 s of main-thread time
     * per ad while scrolling search, so they are dropped before conversion.
     */
    private static final java.util.Set<String> SERP_BANNER_MODELS = new java.util.HashSet<>(java.util.Arrays.asList(
            "com.avito.android.remote.model.advertising.EmbeddedAdvBanner",
            "com.avito.android.remote.model.ActionPromoBanner",
            "com.avito.android.remote.model.InfoBanner",
            "com.avito.android.remote.model.user_adverts.DiscountBanner",
            "com.avito.android.remote.model.vertical_main.UspBannersWidget",
            "com.avito.android.remote.model.vertical_main.BrandspaceWidget",
            "com.avito.android.remote.model.serp.HeroBannerWidget",
            "com.avito.android.remote.model.serp.HeroBannerSnippetsWidget"
    ));

    /**
     * Promotional/raffle markers for {@code SerpBeduinV2Widget} items in legacy SERP
     * and vertical main feeds (e.g. Jobs vertical "Шанс на 1 000 000 ₽"). Scoped
     * carefully so functional Beduin widgets like "Кабинет соискателя" stay intact.
     */
    private static final java.util.regex.Pattern SERP_BEDUIN_PROMO_ID =
            java.util.regex.Pattern.compile(
                    "(?:banner|promo|raffle|giveaway|prize|lottery|campaign|brandspace"
                            + "|cashback|special[_-]?offer|marketing|gigs?[_-]?promo"
                            + "|(?:^|[-_])adv?(?:$|[-_]))",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern SERP_BEDUIN_PROMO_META =
            java.util.regex.Pattern.compile(
                    "\"(?:banner|promo|campaign|raffle|giveaway|adv)_?(?:id|code|name|type)\"\\s*:\\s*(?!null|\"\"|0\\b|false\\b)"
                            + "|\"(?:componentType|scenarioId|tag)\"\\s*:\\s*\"[^\"]*(?:(?-i:Adv(?!ert)[A-Z])|PromoBanner|PromoCard|PromoWidget|RaffleBanner|GiveawayBanner|SalesBanner|ActionBanner|MarketingBanner|Gigs?Promo|SpecialOffer|Brandspace)[^\"]*\""
                            + "|(?:utm_campaign=|/promo/|/raffle\\b|/giveaway\\b|/special/|brandspace)"
                            + "|(?:from_block|widget_name|target_page)\"?\\s*[:=]\\s*\"?[^,}\"\\s]*(?:promo|banner|raffle|giveaway|brandspace|gigs?_promo)",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern SERP_BEDUIN_PROMO_COPY =
            java.util.regex.Pattern.compile(
                    "розыгрыш|шанс[\\s\\u00A0]+на[\\s\\u00A0]+\\d|призовой[\\s\\u00A0]+фонд|выиграй|упростили[\\s\\u00A0]+перепродажу|портал[\\s\\u00A0]+призов",
                    java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

    /**
     * Called at the entry of the legacy SERP element converter: returns the network
     * elements without promo banners, so no adapter row is built for them. The
     * original list is returned when there is nothing to drop. Fail-open.
     */
    public static java.util.List<?> withoutSerpBanners(java.util.List<?> elements) {
        if (elements == null || elements.isEmpty()) {
            return elements;
        }
        try {
            String beduinWidgetClass = serpBeduinV2WidgetClassName();
            java.util.ArrayList<Object> kept = null;
            for (int i = 0; i < elements.size(); i++) {
                Object element = elements.get(i);
                boolean banner = isSerpBannerElement(element, beduinWidgetClass);
                if (banner) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(elements.subList(0, i));
                    }
                } else if (kept != null) {
                    kept.add(element);
                }
            }
            return kept == null ? elements : kept;
        } catch (Throwable ignored) {
            return elements;
        }
    }

    private static boolean isSerpBannerElement(Object element, String beduinWidgetClass) {
        if (element == null) {
            return false;
        }
        String clsName = element.getClass().getName();
        if (SERP_BANNER_MODELS.contains(clsName)) {
            return true;
        }
        boolean isBeduinWidget = (beduinWidgetClass != null && !beduinWidgetClass.isEmpty())
                ? beduinWidgetClass.equals(clsName)
                : clsName.endsWith(".SerpBeduinV2Widget");
        if (!isBeduinWidget) {
            return false;
        }
        return isPromoBeduinSerpWidget(element);
    }

    /**
     * Package-private helper (also testable directly) that distinguishes promo/raffle
     * {@code SerpBeduinV2Widget} banners from functional Beduin vertical widgets
     * (such as "Кабинет соискателя").
     */
    static boolean isPromoBeduinSerpWidget(Object widget) {
        try {
            String id = null;
            try {
                Object rawId = widget.getClass().getMethod("getId").invoke(widget);
                if (rawId instanceof String) {
                    id = (String) rawId;
                }
            } catch (Throwable ignored) {
            }
            if (id != null && !id.isEmpty() && SERP_BEDUIN_PROMO_ID.matcher(id).find()) {
                return true;
            }
            String serialized = String.valueOf(widget);
            if (serialized == null || serialized.isEmpty()) {
                return false;
            }
            return isPromoBeduinSerpPayload(serialized);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isPromoBeduinSerpPayload(String payload) {
        if (payload == null || payload.isEmpty()) {
            return false;
        }
        if (SERP_BEDUIN_PROMO_META.matcher(payload).find()) {
            return true;
        }
        return SERP_BEDUIN_PROMO_COPY.matcher(payload).find();
    }

    /**
     * Called at the entry of Beduin v2's {@code LazyComponentAdapter.submitList}:
     * returns the components without ad banner slots, which only render the
     * "Реклама скрыта" stub once the ad SDK is removed, and without embedded promo
     * banners. The original list is returned when there is nothing to drop. The
     * two-column grid is realigned after removal, since other filters on this list
     * may already have shifted the tiles around the slot. Fail-open.
     */
    public static java.util.List<?> withoutBeduinAdBanners(java.util.List<?> components) {
        if (components == null || components.isEmpty()) {
            return components;
        }
        try {
            java.util.ArrayList<Object> kept = null;
            for (int i = 0; i < components.size(); i++) {
                Object component = components.get(i);
                boolean ad = component != null
                        && BEDUIN_AD_COMPONENT.matcher(String.valueOf(component)).find();
                if (ad) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(components.subList(0, i));
                    }
                } else if (kept != null) {
                    kept.add(component);
                }
            }
            return kept == null ? components : Blacklist.realignBeduinColumns(components, kept);
        } catch (Throwable ignored) {
            return components;
        }
    }

    // -2 = not resolved yet; -1 = resource not found (give up); >0 = the id.
    private static int adEmptyId = -2;

    private AdCleanup() {
    }

    static void onBind(Object viewHolder) {
        try {
            final View itemView = Blacklist.itemViewOf(viewHolder);
            if (itemView == null) {
                return;
            }
            int id = adEmptyId(itemView.getContext());
            if (id <= 0) {
                return;
            }
            if (itemView.getId() != id && itemView.findViewById(id) == null) {
                return;
            }
            collapse(itemView);
            // Re-apply after layout in case the adapter sets the height post-bind.
            itemView.post(new Runnable() {
                @Override
                public void run() {
                    collapse(itemView);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static int adEmptyId(Context ctx) {
        if (adEmptyId != -2) {
            return adEmptyId;
        }
        try {
            adEmptyId = ctx.getResources().getIdentifier("ad_empty", "id", ctx.getPackageName());
            if (adEmptyId == 0) {
                adEmptyId = -1;
            }
        } catch (Throwable t) {
            adEmptyId = -1;
        }
        return adEmptyId;
    }

    private static void collapse(View view) {
        try {
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp != null) {
                // Full-span so the collapsed slot doesn't leave a gap in the
                // 2-column staggered SERP grid (no-op on other LayoutParams).
                try {
                    lp.getClass().getMethod("setFullSpan", boolean.class).invoke(lp, true);
                } catch (Throwable ignored) {
                }
                lp.height = 0;
                view.setLayoutParams(lp);
            }
            view.setVisibility(View.GONE);
        } catch (Throwable ignored) {
        }
    }

}
