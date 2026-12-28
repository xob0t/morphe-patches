package app.avito.morphe;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import app.avito.blacklist.Blacklist;

/**
 * Runtime host for the "Настройки Morphe" screen and the framework other Avito
 * patches plug into.
 *
 * <ul>
 *   <li>{@link #config()} returns a JSON description of every registered settings
 *       entry (toggles + sub-screens). It is baked at build time by the
 *       morpheSettings patch (feature patches register via the patch-layer
 *       {@code MorpheSettingsRegistry}); the default below is used only if no
 *       patch overwrote it.</li>
 *   <li>{@link #isEnabled} / {@link #setEnabled} read/write toggle state in the
 *       {@code avito_morphe_settings} SharedPreferences — feature patches inject a
 *       call to {@code isEnabled(key, default)} to gate their behaviour live.</li>
 *   <li>{@link #onBind} is the konveyor bind hook target: it wires the injected
 *       Settings row to open {@link MorpheSettingsActivity}, and delegates advert
 *       binds to the blacklist feature.</li>
 * </ul>
 */
@SuppressWarnings("unused")
public final class MorpheSettings {

    public static final String PREFS_NAME = "avito_morphe_settings";
    /** Marker id of the single row injected into Avito's Settings screen. */
    public static final String SETTINGS_ENTRY_ID = "morphe_settings";
    public static final String SETTINGS_ENTRY_TITLE = "Настройки Morphe";
    public static final String SETTINGS_ACTIVITY = "app.avito.morphe.MorpheSettingsActivity";
    private static final int FAVORITES_SUBSCRIPTIONS_TAB_ID = 3;
    private static final int FAVORITES_COLLECTIONS_TAB_ID = 5;
    private static final java.util.Map<android.view.View, HiddenKindnessViewState> HIDDEN_KINDNESS_VIEWS =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<android.view.View, HiddenKindnessViewState>());
    private static final java.util.concurrent.ConcurrentMap<Class<?>, java.lang.reflect.Method>
            RESERVED_ACCESSORS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<Class<?>> NO_RESERVED_ACCESSOR =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static Context appContext;

    private MorpheSettings() {
    }

    /**
     * JSON array of registered entries. Overwritten at build time by the patch
     * (its body is replaced with a {@code const-string} of the real config).
     */
    public static String config() {
        return "[]";
    }

    /** Morphe patch-bundle version, replaced with the MPP manifest version when
     *  the settings patch is applied. */
    public static String patchVersion() {
        return "неизвестна";
    }

    public static boolean isEnabled(String key, boolean defaultValue) {
        SharedPreferences prefs = prefs();
        if (prefs == null || key == null) {
            return defaultValue;
        }
        try {
            return prefs.getBoolean(key, defaultValue);
        } catch (Throwable t) {
            return defaultValue;
        }
    }

    public static void setEnabled(String key, boolean value) {
        SharedPreferences prefs = prefs();
        if (prefs == null || key == null) {
            return;
        }
        try {
            prefs.edit().putBoolean(key, value).apply();
        } catch (Throwable ignored) {
        }
    }

    public static int getInt(String key, int defaultValue) {
        SharedPreferences prefs = prefs();
        if (prefs == null || key == null) {
            return defaultValue;
        }
        try {
            return prefs.getInt(key, defaultValue);
        } catch (Throwable t) {
            return defaultValue;
        }
    }

    public static void setInt(String key, int value) {
        SharedPreferences prefs = prefs();
        if (prefs == null || key == null) {
            return;
        }
        try {
            prefs.edit().putInt(key, value).apply();
        } catch (Throwable ignored) {
        }
    }

    /** Restores every Morphe toggle to its registered default. Feature data such
     *  as the blacklist is stored separately and is intentionally preserved. */
    public static void resetPreferences() {
        SharedPreferences prefs = prefs();
        if (prefs == null) {
            return;
        }
        try {
            prefs.edit().clear().apply();
        } catch (Throwable ignored) {
        }
        Blacklist.onSellerIdFetchSettingChanged(false);
    }

    /**
     * Cold-restarts the app to apply settings that only take effect at startup.
     * Schedules a relaunch of the launcher activity via AlarmManager (so it fires
     * after this process dies — more reliable than start-then-exit) and kills the
     * process.
     */
    public static void restart(Context ctx) {
        try {
            if (ctx == null) {
                ctx = context();
            }
            if (ctx != null) {
                Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    int flags = android.app.PendingIntent.FLAG_CANCEL_CURRENT
                            | android.app.PendingIntent.FLAG_IMMUTABLE;
                    android.app.PendingIntent pending =
                            android.app.PendingIntent.getActivity(ctx, 0, launch, flags);
                    android.app.AlarmManager am =
                            (android.app.AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
                    if (am != null && pending != null) {
                        am.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 250, pending);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        Runtime.getRuntime().exit(0);
    }

    /**
     * Gate helper for the "hide Avi tab" feature, injected after the tab's field
     * load: returns {@code null} (so the bottom-nav builder drops the tab) while
     * the toggle is on, otherwise the tab unchanged. Needs an app restart to take
     * effect because the nav bar is built once at startup.
     */
    public static Object aviTabOrNull(Object tab) {
        return isEnabled("avito_hide_avi_tab", true) ? null : tab;
    }

    /**
     * Gate for the "hide installments (Рассрочка)" tweak, injected at the return of
     * {@code AdvertDetails.getCreditInfo()} — the single source every installment
     * surface reads (the offer-page block, the contact-bar row, …). Returns
     * {@code null} (a value the field is already nullable to, so each consumer
     * natively renders nothing) while the toggle is on, otherwise the value
     * unchanged.
     */
    /** Badge id of the offer page's "Можно купить в рассрочку" badge. */
    private static final int INSTALLMENT_BADGE_ID = 2558;

    /**
     * Gate for the offer page's badge bar, injected at the return of
     * {@code AdvertBadgeBar.getBadges()}: while "hide installments" is on, drops
     * the installments badge ("Можно купить в рассрочку"), matched by its badge
     * id or a title mentioning рассрочка. Other badges are kept.
     */
    public static java.util.List<?> withoutInstallmentBadges(java.util.List<?> badges) {
        if (badges == null || badges.isEmpty() || !isEnabled("avito_hide_installments", true)) {
            return badges;
        }
        try {
            java.util.ArrayList<Object> kept = null;
            for (int i = 0; i < badges.size(); i++) {
                Object badge = badges.get(i);
                if (isInstallmentBadge(badge)) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(badges.subList(0, i));
                    }
                } else if (kept != null) {
                    kept.add(badge);
                }
            }
            return kept == null ? badges : kept;
        } catch (Throwable ignored) {
            return badges;
        }
    }

    /**
     * Drops the installments ("Рассрочка") chip from the offer page's anchor
     * row (AdvertDetails.anchorTrustFactors items), which jumps to the credit
     * block hidden by the same toggle. Anchors are data classes; their
     * toString() carries the target blockIdentifier and the title text.
     */
    public static java.util.List<?> withoutInstallmentAnchors(java.util.List<?> anchors) {
        if (anchors == null || anchors.isEmpty() || !isEnabled("avito_hide_installments", true)) {
            return anchors;
        }
        try {
            java.util.ArrayList<Object> kept = new java.util.ArrayList<>(anchors.size());
            for (Object anchor : anchors) {
                String text = String.valueOf(anchor).toLowerCase(java.util.Locale.ROOT);
                boolean negatedHistory = text.contains("не в кредит")
                        || text.contains("без кредит")
                        || text.contains("не в лизинг")
                        || text.contains("без лизинг");
                boolean installment = !negatedHistory && (text.contains("рассрочк")
                        || text.contains("кредит")
                        || text.contains("лизинг")
                        || text.contains("blockidentifier=credit")
                        || text.contains("blockidentifier=leasing")
                        || text.contains("installment")
                        || text.contains("leasing"));
                if (!installment) {
                    kept.add(anchor);
                }
            }
            return kept.size() == anchors.size() ? anchors : kept;
        } catch (Throwable ignored) {
            return anchors;
        }
    }

    private static boolean isInstallmentBadge(Object badge) {
        if (badge == null) {
            return false;
        }
        try {
            Object id = badge.getClass().getMethod("getId").invoke(badge);
            if (id instanceof Integer && (Integer) id == INSTALLMENT_BADGE_ID) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object title = badge.getClass().getMethod("getTitle").invoke(badge);
            if (!(title instanceof String)) {
                return false;
            }
            String lower = ((String) title).toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("не в кредит")
                    || lower.contains("без кредит")
                    || lower.contains("не в лизинг")
                    || lower.contains("без лизинг")) {
                return false;
            }
            return lower.contains("рассрочк")
                    || lower.contains("в кредит")
                    || lower.contains("лизинг");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Object creditInfoOrNull(Object creditInfo) {
        return isEnabled("avito_hide_installments", true) ? null : creditInfo;
    }

    /**
     * Gate for the offer page's "А это наш Журнал" (Avito Auto/Moto Journal)
     * carousel ({@code AdvertDetails.getAutoMedia()}). Returns {@code null}
     * while the toggle is on.
     */
    public static Object offerJournalOrNull(Object autoMedia) {
        return isEnabled("avito_hide_offer_journal", true) ? null : autoMedia;
    }

    /**
     * Gate for paid Autoteka / Domoteka report upsell teasers on offer pages
     * ({@code getAutotekaTeaser}, {@code getAutotekaTeaserSelect},
     * {@code getAutotekaContactPurchaseAction}, {@code getDomotekaReportTeaser}).
     */
    public static Object reportTeaserOrNull(Object teaser) {
        return isEnabled("avito_hide_report_upsell", true) ? null : teaser;
    }

    /** Gate for {@code AdvertDetails.getShouldShowDomotekaTeaser()}. */
    public static Boolean showReportTeaserOrFalse(Boolean show) {
        return isEnabled("avito_hide_report_upsell", true) ? Boolean.FALSE : show;
    }

    /** Gate for the "Портал призов" countdown incuts on the Favorites screen and
     *  offer pages, under the same toggle as the profile prize-portal surfaces. */
    public static Object rewardsIncutOrNull(Object rewardsIncut) {
        return isEnabled("avito_hide_profile_raffle", true) ? null : rewardsIncut;
    }

    /**
     * Gate for the prize-portal coin balance chip in the search and favorites
     * toolbars (TicketNavbarEntryComposeView.setHostVisible). The view starts
     * GONE and only shows once its host reports visible, so passing false keeps
     * it hidden while the raffle toggle is on.
     */
    public static boolean ticketNavbarEntryVisible(boolean visible) {
        return visible && !isEnabled("avito_hide_profile_raffle", true);
    }

    /**
     * Gate for the "hide ask-seller (Спросите у продавца / icebreakers)" tweak,
     * injected at the return of {@code AdvertDetails.getIcebreakers()} — the single
     * source the block reads. Returns {@code null} (already a valid value for offers
     * without icebreakers) while the toggle is on, otherwise the value unchanged.
     */
    public static Object icebreakersOrNull(Object icebreakers) {
        return isEnabled("avito_hide_ask_seller", true) ? null : icebreakers;
    }

    /**
     * Gate for the "expand description by default" tweak, injected at the entry of
     * {@code ExpandablePanelLayout.setCollapsedLineCount(Integer)} — the single
     * threshold every "Читать далее" description panel funnels through. While the
     * toggle is on it returns an effectively-unlimited line count, so the text shows
     * in full and the read-more handle stays hidden; off → the value unchanged (stock
     * collapse). Re-evaluated on each (re)bind, so no restart is required.
     */
    public static Integer expandedLineCount(Integer count) {
        return isEnabled("avito_expand_description", true) ? Integer.valueOf(Integer.MAX_VALUE) : count;
    }

    /** Gate for the offer-page complementary recommendations loader. Returning
     *  true before its coroutine starts leaves the entire section absent. */
    public static boolean hideOfferRecommendations() {
        return isEnabled("avito_hide_offer_recommendations", true);
    }

    /**
     * Removes promo sections from the Profile Pro widget list before it is
     * converted into screen items, so each section's heading and rows go away
     * together: the standalone "Портал призов" rewards banner and any group or
     * widget group carrying the prize portal or the "Авито Pro" promo, and the
     * discounts-and-offers promo carousel (239.1+), whose widget only holds an
     * analytics type and makes the screen fetch the carousel cards itself.
     * Widgets are recognised by their data-class toString(), which keeps the
     * source names through obfuscation. Returns the input or a filtered ArrayList.
     */
    public static java.util.List<?> withoutProfilePromoSections(java.util.List<?> widgets) {
        if (widgets == null || widgets.isEmpty()) {
            return widgets;
        }
        try {
            boolean hideRaffle = isEnabled("avito_hide_profile_raffle", true);
            boolean hideAvitoPro = isEnabled("avito_hide_profile_avito_pro", true);
            boolean hidePromoCarousel = isEnabled("avito_hide_profile_promo_carousel", true);
            if (!hideRaffle && !hideAvitoPro && !hidePromoCarousel) {
                return widgets;
            }
            java.util.ArrayList<Object> kept = new java.util.ArrayList<>(widgets.size());
            for (Object widget : widgets) {
                String text = String.valueOf(widget);
                boolean group = text.startsWith("Group(") || text.startsWith("WidgetsGroup(");
                boolean hidden = (hideRaffle && text.startsWith("RewardsEntryPoint("))
                        || (hidePromoCarousel && text.startsWith("DiscountsAndOffers("))
                        || (group && hideRaffle && text.contains("Портал призов"))
                        || (group && hideAvitoPro && text.contains("Авито Pro"));
                if (!hidden) {
                    kept.add(widget);
                }
            }
            return kept.size() == widgets.size() ? widgets : kept;
        } catch (Throwable ignored) {
            return widgets;
        }
    }

    /**
     * Removes configured promo rows from the converted Profile Pro screen items,
     * for groups that are otherwise kept: the referral widget, prize-portal rows
     * and the "Работайте как профи" promo. Only group and widget rows are
     * checked. Disabling a toggle restores the matching stock row on the next
     * profile load. Returns the input or a filtered ArrayList.
     */
    public static java.util.List<?> withoutProfilePromoRows(java.util.List<?> items) {
        if (items == null || items.isEmpty()) {
            return items;
        }
        try {
            boolean hideRaffle = isEnabled("avito_hide_profile_raffle", true);
            boolean hideReferrals = isEnabled("avito_hide_profile_referrals", true);
            boolean hideAvitoPro = isEnabled("avito_hide_profile_avito_pro", true);
            if (!hideRaffle && !hideReferrals && !hideAvitoPro) {
                return items;
            }
            java.util.ArrayList<Object> kept = new java.util.ArrayList<>(items.size());
            for (Object item : items) {
                String type = item != null ? item.getClass().getName() : "";
                boolean widgetRow = PROFILE_PRO_WIDGET_ITEM.equals(type);
                if (!widgetRow && !PROFILE_PRO_GROUP_ROW_ITEM.equals(type)) {
                    kept.add(item);
                    continue;
                }
                boolean hiddenRaffle = hideRaffle && containsStringValue(item, "Портал призов");
                boolean hiddenReferral = hideReferrals && widgetRow && hasStringValue(item, "referral");
                boolean hiddenAvitoPro = hideAvitoPro
                        && (containsStringValue(item, "Работайте как профи")
                        || containsStringValue(item, "Авито Pro"));
                if (!hiddenRaffle && !hiddenReferral && !hiddenAvitoPro) {
                    kept.add(item);
                }
            }
            return kept.size() == items.size() ? items : kept;
        } catch (Throwable ignored) {
            return items;
        }
    }

    private static final String PROFILE_PRO_WIDGET_ITEM =
            "com.avito.android.profile.pro.impl.screen.item.widget_group.widget.ProfileProWidgetItem";
    private static final String PROFILE_PRO_GROUP_ROW_ITEM =
            "com.avito.android.profile.pro.impl.screen.item.group.row.ProfileProGroupRowItem";

    /**
     * Removes configurable promotional items from the profile API result. Referral
     * cards have a dedicated stable model. The prize portal uses the broader
     * RewardsItem model, so its exact title is checked as well.
     */
    public static java.util.List<?> withoutProfilePromoItems(java.util.List<?> items) {
        if (items == null || items.isEmpty()) {
            return items;
        }
        try {
            boolean hideRaffle = isEnabled("avito_hide_profile_raffle", true);
            boolean hideReferrals = isEnabled("avito_hide_profile_referrals", true);
            boolean hideAvitoPro = isEnabled("avito_hide_profile_avito_pro", true);
            if (!hideRaffle && !hideReferrals && !hideAvitoPro) {
                return items;
            }
            java.util.ArrayList<Object> kept = null;
            for (int index = 0; index < items.size(); index++) {
                Object item = items.get(index);
                String type = item != null ? item.getClass().getName() : "";
                boolean hiddenReferral = hideReferrals
                        && "com.avito.android.remote.model.user_profile.items.ReferralEntryPoint".equals(type);
                boolean hiddenRaffle = hideRaffle
                        && "com.avito.android.remote.model.user_profile.items.RewardsItem".equals(type)
                        && containsStringValue(item, "Портал призов");
                boolean hiddenAvitoPro = hideAvitoPro
                        && "com.avito.android.remote.model.user_profile.items.AvitoProItem".equals(type);
                boolean hidden = hiddenReferral || hiddenRaffle || hiddenAvitoPro;
                if (hidden) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(items.size() - 1);
                        kept.addAll(items.subList(0, index));
                    }
                } else if (kept != null) {
                    kept.add(item);
                }
            }
            return kept != null ? kept : items;
        } catch (Throwable ignored) {
            return items;
        }
    }

    /**
     * Drops whole profile sections before the Profile Pro converter turns the
     * widget list into screen items, so each section's heading and rows go away
     * together. Returns a filtered copy; the loaded profile model is left intact.
     * The server sends these groups without ids, so they are matched by their
     * exact title; recommendations also carry a stable analytics type. The
     * result is either the input or an ArrayList, so callers whose parameter is
     * an ArrayList can cast it back.
     */
    public static java.util.List<?> withoutHiddenProfileSections(java.util.List<?> widgets) {
        if (widgets == null || widgets.isEmpty()) {
            return widgets;
        }
        try {
            boolean hideRecommendations = isEnabled("avito_hide_profile_recommendations", false);
            boolean hideTools = isEnabled("avito_hide_profile_tools", false);
            boolean hideServices = isEnabled("avito_hide_profile_services", false);
            boolean hideJobs = isEnabled("avito_hide_profile_jobs", false);
            boolean hideCharity = isEnabled("avito_hide_profile_charity", false);
            if (!hideRecommendations && !hideTools && !hideServices && !hideJobs && !hideCharity) {
                return widgets;
            }
            java.util.ArrayList<Object> kept = new java.util.ArrayList<>(widgets.size());
            for (Object widget : widgets) {
                boolean hidden = widget != null
                        && ((hideRecommendations && (hasStringValue(widget, "recommendationBlock")
                        || hasStringValue(widget, "Может быть интересно")))
                        || (hideTools && hasStringValue(widget, "Инструменты"))
                        || (hideServices && hasStringValue(widget, "Сервисы"))
                        || (hideJobs && hasStringValue(widget, "Работа и подработка"))
                        || (hideCharity && hasStringValue(widget, "Благотворительность")));
                if (!hidden) {
                    kept.add(widget);
                }
            }
            return kept.size() == widgets.size() ? widgets : kept;
        } catch (Throwable ignored) {
            return widgets;
        }
    }

    /**
     * Gate for the "single-row home categories" feature, injected into the
     * rubricator tile's getRowLine(): when on, every tile reports row 1 so the
     * category rubricator collapses to one row. Off → stock (two rows).
     */
    public static boolean singleRowCategories() {
        return isEnabled("avito_single_row_categories", true);
    }

    /**
     * Applied to the rubricator item's getRowLine() result: every tile reports row
     * 1 while single-row categories are enabled. Filtering the return value keeps
     * the hook register-neutral (the getter can have `this` as its only register).
     */
    public static Integer categoryRowLine(Integer rowLine) {
        return singleRowCategories() ? Integer.valueOf(1) : rowLine;
    }

    /**
     * Suppresses Avito's server-driven onboarding carousel drawers before their
     * first rendered frame. The dialog is returned unchanged so disabling the
     * setting restores stock behaviour without rebuilding.
     */
    public static android.app.Dialog suppressOnboardingDrawer(android.app.Dialog dialog) {
        if (dialog == null || !isEnabled("avito_hide_launch_drawers", true)) {
            return dialog;
        }
        try {
            dialog.setOnShowListener(shown -> {
                try {
                    shown.dismiss();
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
        return dialog;
    }

    /**
     * Called right after super.onCreate() in the Beduin v2 onboarding and
     * bottom-sheet activities. When the activity was opened for a server-driven
     * onboarding page (the push-notification opt-in and similar launch sheets)
     * and launch drawers are hidden, finishes it and returns a non-null saved
     * state so the base class skips showing its sheet. Other Beduin pages and
     * errors pass the original state through.
     */
    public static android.os.Bundle onboardingActivityState(
            android.app.Activity activity, android.os.Bundle savedState) {
        try {
            if (activity == null
                    || !isEnabled("avito_hide_launch_drawers", true)
                    || !isOnboardingPage(activity)) {
                return savedState;
            }
            activity.finish();
            activity.overridePendingTransition(0, 0);
            return savedState != null ? savedState : new android.os.Bundle();
        } catch (Throwable ignored) {
            return savedState;
        }
    }

    private static boolean isOnboardingPage(android.app.Activity activity) {
        if (activity.getClass().getName().endsWith(".BeduinV2OnboardingActivity")) {
            return true;
        }
        android.content.Intent intent = activity.getIntent();
        if (intent == null) {
            return false;
        }
        String pagePath = intent.getStringExtra("pagePath");
        String screenName = intent.getStringExtra("screenName");
        return (pagePath != null && pagePath.contains("onboarding/beduin"))
                || (screenName != null && screenName.startsWith("OnboardingRequest"));
    }

    /**
     * Removes reserved adverts from a SERP model or adapter-item list. Avito
     * exposes the reservation state as a nullable Boolean getReserved() on both
     * SerpAdvert and SerpConstructorAdvertItem, so the same fail-open filter can
     * run before and after conversion without depending on obfuscated classes.
     */
    public static java.util.List<?> withoutReservedOffers(java.util.List<?> items) {
        if (items == null || items.isEmpty() || !isEnabled("avito_hide_reserved_offers", false)) {
            return items;
        }
        try {
            java.util.ArrayList<Object> kept = null;
            for (int index = 0; index < items.size(); index++) {
                Object item = items.get(index);
                boolean hidden = isReservedOffer(item);
                if (hidden) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(items.size());
                        kept.addAll(items.subList(0, index));
                    }
                } else if (kept != null) {
                    kept.add(item);
                }
            }
            return kept != null ? kept : items;
        } catch (Throwable ignored) {
            return items;
        }
    }

    /**
     * Removes reserved advert tiles from a Beduin v2 list (the newer search results
     * screen), which bypasses the SERP converter. The two-column grid is realigned
     * after removal like the blacklist's Beduin filter. Fail-open.
     */
    public static java.util.List<?> withoutReservedBeduinTiles(java.util.List<?> components) {
        if (components == null || components.isEmpty() || !isEnabled("avito_hide_reserved_offers", false)) {
            return components;
        }
        try {
            java.util.ArrayList<Object> kept = null;
            for (int index = 0; index < components.size(); index++) {
                Object component = components.get(index);
                if (app.avito.blacklist.Blacklist.isBeduinTileReserved(component)) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(components.subList(0, index));
                    }
                } else if (kept != null) {
                    kept.add(component);
                }
            }
            return kept == null
                    ? components
                    : app.avito.blacklist.Blacklist.realignBeduinColumns(components, kept);
        } catch (Throwable ignored) {
            return components;
        }
    }

    private static boolean isReservedOffer(Object item) {
        if (item == null) {
            return false;
        }
        Class<?> itemClass = item.getClass();
        java.lang.reflect.Method accessor = RESERVED_ACCESSORS.get(itemClass);
        if (accessor == null) {
            if (NO_RESERVED_ACCESSOR.contains(itemClass)) {
                return false;
            }
            try {
                accessor = itemClass.getMethod("getReserved");
                Class<?> returnType = accessor.getReturnType();
                if (returnType != Boolean.class && returnType != Boolean.TYPE) {
                    NO_RESERVED_ACCESSOR.add(itemClass);
                    return false;
                }
                java.lang.reflect.Method existing =
                        RESERVED_ACCESSORS.putIfAbsent(itemClass, accessor);
                if (existing != null) {
                    accessor = existing;
                }
            } catch (Throwable ignored) {
                NO_RESERVED_ACCESSOR.add(itemClass);
                return false;
            }
        }
        try {
            Object reserved = accessor.invoke(item);
            return Boolean.TRUE.equals(reserved);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Removes the server-driven "Знак добра" cards from a SERP list. Both the
     * compact header card and the larger in-feed card carry the same campaign
     * marker in their Beduin model, so one model-level filter covers both without
     * leaving an empty RecyclerView row.
     */
    public static java.util.List<?> withoutKindnessBanners(java.util.List<?> items) {
        if (items == null || items.isEmpty() || !isEnabled("avito_hide_kindness_banners", true)) {
            return items;
        }
        try {
            java.util.ArrayList<Object> kept = null;
            for (int index = 0; index < items.size(); index++) {
                Object item = items.get(index);
                boolean hidden = String.valueOf(item).contains("Знак добра");
                if (hidden) {
                    if (kept == null) {
                        kept = new java.util.ArrayList<>(items.size());
                        kept.addAll(items.subList(0, index));
                    }
                } else if (kept != null) {
                    kept.add(item);
                }
            }
            return kept != null ? kept : items;
        } catch (Throwable ignored) {
            return items;
        }
    }

    /**
     * Rendered-text fallback for Beduin/promo models that keep their visible copy
     * outside the adapter item's toString(). The bind hook runs before Avito binds
     * the item, so inspection is posted until afterwards. Previously collapsed
     * generic holders are restored before reuse.
     */
    private static void updateKindnessBanner(Object viewHolder) {
        try {
            final android.view.View root = Blacklist.itemViewOf(viewHolder);
            if (root == null) {
                return;
            }
            restoreKindnessView(root);
            if (!isEnabled("avito_hide_kindness_banners", true)) {
                return;
            }
            root.post(() -> {
                try {
                    if (containsViewText(root, "Знак добра")) {
                        collapseKindnessView(root);
                    }
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static boolean containsViewText(android.view.View view, String marker) {
        if (view instanceof android.widget.TextView) {
            CharSequence text = ((android.widget.TextView) view).getText();
            if (text != null && text.toString().contains(marker)) {
                return true;
            }
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                if (containsViewText(group.getChildAt(index), marker)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void collapseKindnessView(android.view.View view) {
        if (HIDDEN_KINDNESS_VIEWS.containsKey(view)) {
            return;
        }
        android.view.ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params == null) {
            return;
        }
        boolean fullSpan = false;
        try {
            fullSpan = (Boolean) params.getClass().getMethod("isFullSpan").invoke(params);
        } catch (Throwable ignored) {
        }
        HIDDEN_KINDNESS_VIEWS.put(
                view,
                new HiddenKindnessViewState(params.width, params.height, view.getVisibility(), fullSpan));
        try {
            params.getClass().getMethod("setFullSpan", boolean.class).invoke(params, true);
        } catch (Throwable ignored) {
        }
        params.height = 0;
        view.setLayoutParams(params);
        view.setVisibility(android.view.View.GONE);
    }

    private static void restoreKindnessView(android.view.View view) {
        HiddenKindnessViewState state = HIDDEN_KINDNESS_VIEWS.remove(view);
        if (state == null) {
            return;
        }
        try {
            android.view.ViewGroup.LayoutParams params = view.getLayoutParams();
            if (params != null) {
                params.width = state.width;
                params.height = state.height;
                try {
                    params.getClass().getMethod("setFullSpan", boolean.class)
                            .invoke(params, state.fullSpan);
                } catch (Throwable ignored) {
                }
                view.setLayoutParams(params);
            }
            view.setVisibility(state.visibility);
        } catch (Throwable ignored) {
        }
    }

    private static final class HiddenKindnessViewState {
        final int width;
        final int height;
        final int visibility;
        final boolean fullSpan;

        HiddenKindnessViewState(int width, int height, int visibility, boolean fullSpan) {
            this.width = width;
            this.height = height;
            this.visibility = visibility;
            this.fullSpan = fullSpan;
        }
    }

    /**
     * Returns the Favorites tab list without the "Подписки" (subscribed sellers)
     * tab when the toggle is on, otherwise the list unchanged. Injected at the
     * entry of the presenter method that consumes the tab list and populates the
     * tab strip, so it works regardless of how/where the list was built. Returns a
     * fresh list (rather than mutating) so an immutable input is handled too. The
     * tab is identified by its runtime class ({@code …adapter.sellers.SellersTab})
     * — no title string hard-coded. Applies when the Favorites screen is opened.
     */
    public static java.util.List<?> withoutHiddenFavoritesTabs(java.util.List<?> tabs) {
        try {
            if (tabs == null || tabs.isEmpty()) {
                return tabs;
            }
            boolean hideSubscriptions = isEnabled("avito_hide_subscriptions_tab", true);
            boolean hideCollections = isEnabled("avito_hide_collections_tab", true);
            if (!hideSubscriptions && !hideCollections) {
                return tabs;
            }
            java.util.ArrayList<Object> kept = filterFavoritesTabItems(tabs, hideSubscriptions, hideCollections);
            return kept;
        } catch (Throwable ignored) {
            return tabs;
        }
    }

    public static java.util.List<?> withoutSubscriptionsTab(java.util.List<?> tabs) {
        return withoutHiddenFavoritesTabs(tabs);
    }

    public static Object withoutHiddenFavoritesTabsControlState(Object state) {
        try {
            if (state == null) {
                return null;
            }
            boolean hideSubscriptions = isEnabled("avito_hide_subscriptions_tab", true);
            boolean hideCollections = isEnabled("avito_hide_collections_tab", true);
            if (!hideSubscriptions && !hideCollections) {
                return state;
            }

            java.util.ArrayList<java.lang.reflect.Field> listFields = new java.util.ArrayList<>(2);
            java.lang.reflect.Field selectedField = null;
            for (java.lang.reflect.Field field : state.getClass().getDeclaredFields()) {
                Class<?> type = field.getType();
                if (java.util.ArrayList.class.isAssignableFrom(type)) {
                    listFields.add(field);
                } else if (type == Integer.class) {
                    selectedField = field;
                }
            }
            if (listFields.size() < 2 || selectedField == null) {
                return state;
            }

            java.util.ArrayList<?> visible = getArrayList(state, listFields.get(0));
            java.util.ArrayList<?> hidden = getArrayList(state, listFields.get(1));
            if (visible == null || hidden == null) {
                return state;
            }

            java.util.ArrayList<Object> filteredVisible =
                    filterFavoritesTabItems(visible, hideSubscriptions, hideCollections);
            java.util.ArrayList<Object> filteredHidden =
                    filterFavoritesTabItems(hidden, hideSubscriptions, hideCollections);

            selectedField.setAccessible(true);
            Integer selected = (Integer) selectedField.get(state);
            if (selected != null && !containsFavoritesTabId(filteredVisible, selected.intValue())) {
                selected = firstFavoritesTabId(filteredVisible);
            }

            return state.getClass()
                    .getConstructor(java.util.ArrayList.class, Integer.class, boolean.class, java.util.ArrayList.class)
                    .newInstance(filteredVisible, selected, !filteredHidden.isEmpty(), filteredHidden);
        } catch (Throwable ignored) {
            return state;
        }
    }

    public static void updateFavoritesTabView(Object tabView, Object tab) {
        try {
            updateFavoritesTabVisibility(tabView, shouldHideFavoritesTab(
                    tab,
                    isEnabled("avito_hide_subscriptions_tab", true),
                    isEnabled("avito_hide_collections_tab", true)));
        } catch (Throwable ignored) {
        }
    }

    public static void updateFavoritesTabViewByTitle(Object tabView, String title) {
        try {
            boolean hideSubscriptions = isEnabled("avito_hide_subscriptions_tab", true);
            boolean hideCollections = isEnabled("avito_hide_collections_tab", true);
            boolean hidden = (hideSubscriptions && ("Подписки".equals(title) || "Лента".equals(title)))
                    || (hideCollections && "Подборки".equals(title));
            updateFavoritesTabVisibility(tabView, hidden);
        } catch (Throwable ignored) {
        }
    }

    private static void updateFavoritesTabVisibility(Object tabView, boolean hidden) {
        android.view.View root = firstViewField(tabView);
        if (root == null) {
            return;
        }
        root.setVisibility(hidden ? android.view.View.GONE : android.view.View.VISIBLE);
    }

    private static boolean shouldHideFavoritesTab(Object tab, boolean hideSubscriptions, boolean hideCollections) {
        if (tab == null) {
            return false;
        }
        int id = favoritesTabId(tab);
        if (hideSubscriptions && id == FAVORITES_SUBSCRIPTIONS_TAB_ID) {
            return true;
        }
        if (hideCollections && id == FAVORITES_COLLECTIONS_TAB_ID) {
            return true;
        }
        if (hideSubscriptions && tab.getClass().getName().endsWith(".SellersTab")) {
            return true;
        }
        java.util.LinkedHashSet<String> values = stringValues(tab);
        if (hideSubscriptions && (values.contains("Подписки") || values.contains("Лента"))) {
            return true;
        }
        return hideCollections && values.contains("Подборки");
    }

    private static java.util.ArrayList<Object> filterFavoritesTabItems(
            java.util.List<?> tabs,
            boolean hideSubscriptions,
            boolean hideCollections) {
        java.util.ArrayList<Object> kept = new java.util.ArrayList<>(tabs.size());
        for (Object tab : tabs) {
            if (shouldHideFavoritesTab(tab, hideSubscriptions, hideCollections)) {
                continue;
            }
            kept.add(tab);
        }
        return kept;
    }

    private static java.util.ArrayList<?> getArrayList(Object target, java.lang.reflect.Field field)
            throws IllegalAccessException {
        field.setAccessible(true);
        Object value = field.get(target);
        return (value instanceof java.util.ArrayList) ? (java.util.ArrayList<?>) value : null;
    }

    private static boolean containsFavoritesTabId(java.util.List<?> tabs, int id) {
        for (Object tab : tabs) {
            if (favoritesTabId(tab) == id) {
                return true;
            }
        }
        return false;
    }

    private static Integer firstFavoritesTabId(java.util.List<?> tabs) {
        for (Object tab : tabs) {
            int id = favoritesTabId(tab);
            if (id > 0) {
                return Integer.valueOf(id);
            }
        }
        return null;
    }

    private static int favoritesTabId(Object target) {
        if (target == null) {
            return -1;
        }
        try {
            Class<?> current = target.getClass();
            while (current != null && current != Object.class) {
                for (java.lang.reflect.Field field : current.getDeclaredFields()) {
                    if (field.getType() != int.class) {
                        continue;
                    }
                    field.setAccessible(true);
                    int value = field.getInt(target);
                    if (value > 0 && value < 100) {
                        return value;
                    }
                }
                current = current.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static android.view.View firstViewField(Object target) {
        if (target == null) {
            return null;
        }
        try {
            Class<?> current = target.getClass();
            while (current != null && current != Object.class) {
                for (java.lang.reflect.Field field : current.getDeclaredFields()) {
                    if (field.getType() != android.view.View.class) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (value instanceof android.view.View) {
                        return (android.view.View) value;
                    }
                }
                current = current.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> current = target.getClass();
            while (current != null && current != Object.class) {
                for (java.lang.reflect.Field field : current.getDeclaredFields()) {
                    if (!android.view.View.class.isAssignableFrom(field.getType())) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (value instanceof android.view.View) {
                        return (android.view.View) value;
                    }
                }
                current = current.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static java.util.LinkedHashSet<String> stringValues(Object target) {
        java.util.LinkedHashSet<String> values = new java.util.LinkedHashSet<>();
        try {
            for (java.lang.reflect.Method method : target.getClass().getMethods()) {
                if (method.getParameterTypes().length != 0 || method.getReturnType() != String.class) {
                    continue;
                }
                Object value = method.invoke(target);
                if (value instanceof String) {
                    values.add((String) value);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> current = target.getClass();
            while (current != null && current != Object.class) {
                for (java.lang.reflect.Field field : current.getDeclaredFields()) {
                    if (field.getType() != String.class) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (value instanceof String) {
                        values.add((String) value);
                    }
                }
                current = current.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return values;
    }

    private static boolean containsStringValue(Object target, String marker) {
        if (marker == null || marker.isEmpty()) {
            return false;
        }
        for (String value : stringValues(target)) {
            if (value != null && value.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasStringValue(Object target, String expected) {
        if (expected == null) {
            return false;
        }
        for (String value : stringValues(target)) {
            if (expected.equals(value)) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------
    // Settings-screen integration (called from patched bytecode)
    // ---------------------------------------------------------------------

    /**
     * Appends the single "Настройки Morphe" row to Avito's settings list. Clones
     * the runtime class of an existing navigation row (found by its stable
     * "notifications" id) so no obfuscated class name is hard-coded, and inserts it
     * first — followed by a divider so it doesn't sit flush against the next row.
     *
     * Dividers in this list are their own items (a "Divider" model with a
     * {@code divider_<n>} id), one after each row, rather than a flag on the row
     * itself. We clone that model the same way (found by its {@code divider_} id) and
     * insert it right after our row.
     */
    public static void addSettingsEntry(java.util.List<?> items) {
        try {
            if (items == null || items.isEmpty()) {
                return;
            }
            Object navTemplate = null;
            Object dividerTemplate = null;
            for (Object existing : items) {
                String id = Blacklist.callString(existing, "getStringId");
                if (id == null) {
                    continue;
                }
                if (navTemplate == null && "notifications".equals(id)) {
                    navTemplate = existing;
                } else if (dividerTemplate == null && id.startsWith("divider_")) {
                    dividerTemplate = existing;
                }
            }
            if (navTemplate == null) {
                return;
            }
            @SuppressWarnings("unchecked")
            java.util.List<Object> mutable = (java.util.List<Object>) items;
            Object row = navTemplate.getClass()
                    .getConstructor(String.class, String.class)
                    .newInstance(SETTINGS_ENTRY_ID, SETTINGS_ENTRY_TITLE);
            mutable.add(0, row);
            if (dividerTemplate != null) {
                Object divider = dividerTemplate.getClass()
                        .getConstructor(String.class)
                        .newInstance("divider_morphe");
                mutable.add(1, divider);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Konveyor adapter-presenter bind hook. Wires our injected Settings row to open
     * the Morphe settings screen; everything else is delegated to the blacklist
     * feature's advert handler (long-press to block, collapse blocked tiles,
     * optional viewport-windowed seller-ID lookup).
     */
    public static void onBind(Object presenter, Object viewHolder, int position, Object item) {
        try {
            if (viewHolder == null || item == null) {
                return;
            }
            if (SETTINGS_ENTRY_ID.equals(Blacklist.callString(item, "getStringId"))) {
                wireSettingsRow(Blacklist.itemViewOf(viewHolder));
                return;
            }
        } catch (Throwable ignored) {
        }
        updateKindnessBanner(viewHolder);
        // Collapse the leftover "Реклама скрыта" empty-ad stub (ads are removed).
        AdCleanup.onBind(viewHolder);
        Blacklist.onBindAdvert(presenter, viewHolder, position, item);
        app.avito.sellerfilter.ProfessionalSellerFilter.onBind(viewHolder, item);
    }

    public static void onBind(Object viewHolder, Object item) {
        onBind(null, viewHolder, -1, item);
    }

    private static void wireSettingsRow(final android.view.View root) {
        if (root == null) {
            return;
        }
        // Detect the tap with a GestureDetector fed by a non-consuming touch
        // listener (returns false), so it works regardless of whatever click/touch
        // handling Avito's settings binder installs (and across app versions).
        final android.view.GestureDetector detector = new android.view.GestureDetector(
                root.getContext(),
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapUp(android.view.MotionEvent e) {
                        try {
                            Intent intent = new Intent();
                            intent.setClassName(root.getContext().getPackageName(), SETTINGS_ACTIVITY);
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            root.getContext().startActivity(intent);
                        } catch (Throwable ignored) {
                        }
                        return false;
                    }
                });
        final android.view.View.OnTouchListener touch =
                new android.view.View.OnTouchListener() {
                    @Override
                    public boolean onTouch(android.view.View v, android.view.MotionEvent ev) {
                        detector.onTouchEvent(ev);
                        return false;
                    }
                };
        root.post(new Runnable() {
            @Override
            public void run() {
                Blacklist.attachTouchRecursive(root, touch);
            }
        });
    }

    // ---------------------------------------------------------------------
    // Context / storage
    // ---------------------------------------------------------------------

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
        return ctx == null ? null : ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
