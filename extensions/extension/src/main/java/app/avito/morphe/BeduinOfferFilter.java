package app.avito.morphe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

/**
 * Filters unwanted blocks out of Beduin v2 offer-detail payloads
 * ({@code AdvertDetailsScenario.getBeduin() -> BeduinV2(json)}).
 *
 * <p>Avito increasingly renders offer pages (Транспорт / Мотоциклы, Вакансии,
 * Готовый бизнес, A/B-bucketed Авто, etc.) as server-driven Beduin v2 JSON
 * screens inside {@code AdvertDetailsFragment} instead of legacy
 * {@code AdvertDetails}. This filter mutates the raw Beduin JSON before the
 * Beduin engine parses and renders it, covering both unminified payloads
 * (named {@code main.params} keys) and minified payloads (where blocks are
 * inlined into {@code main.rootComponent._scrollController.components.arrays}).
 *
 * <p>Two patch-time flags ({@link #isRemoveAdsPatched()} and
 * {@link #isUiTweaksPatched()}) ensure each patch only activates its own rules
 * even if the user applies only one of them. Results are cached per
 * {@code BeduinV2} instance and active settings bitmask so repeated getter calls
 * (and dual hooks when both patches are installed) are O(1) without re-parsing.
 * Completely fail-open: any parse or reflection error returns the original
 * {@code BeduinV2} untouched.
 */
@SuppressWarnings("unused")
public final class BeduinOfferFilter {

    private static final int FLAG_HIDE_ADS = 1;
    private static final int FLAG_HIDE_INSTALLMENTS = 1 << 1;
    private static final int FLAG_HIDE_ASK_SELLER = 1 << 2;
    private static final int FLAG_HIDE_RECOMMENDATIONS = 1 << 3;
    private static final int FLAG_HIDE_JOURNAL = 1 << 4;
    private static final int FLAG_EXPAND_DESCRIPTION = 1 << 5;
    private static final int FLAG_HIDE_REPORT_UPSELL = 1 << 6;

    /** Avoid parsing pathological payloads; typical offer cards are 150-600 KB. */
    private static final int MAX_BEDUIN_JSON_CHARS = 4 * 1024 * 1024;
    private static final int MAX_TREE_DEPTH = 40;
    private static final int MAX_STRUCTURAL_SCAN_NODES = 120;

    // --- main.params key patterns (unminified Beduin cards) -----------------

    private static final Pattern PARAM_INSTALLMENTS = Pattern.compile(
            "^(?:credit(?:info|entrypoint|calculator|offers|banner|broker|card|block|widget|section).*"
                    + "|installment.*|.*leasingcalculator.*|autoleasing.*|monthlypayment.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PARAM_JOURNAL = Pattern.compile(
            "^(?:journal(?:media|block|content|widget)?|automedia|avitojournal|magazine.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PARAM_ASK_SELLER = Pattern.compile(
            "^(?:.*icebreakers?.*|fastchat.*|quickchat.*|chatstarter.*"
                    + "|askseller.*|aiassistantquickchat.*|quickquestion.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PARAM_RECOMMENDATIONS = Pattern.compile(
            "^(?:recommendations?.*|.*recommendations|complementary.*|.*complementary|similars?)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PARAM_ADS = Pattern.compile(
            "^(?:gigspromobanner.*|advbanner.*|salesbanner.*|promobanner.*"
                    + "|internaladvcreditbanner|advuniversalitembanner)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PARAM_REPORT_UPSELL = Pattern.compile(
            "^(?:autoteka(?:teaser|report|select|contact|upsell).*"
                    + "|domoteka(?:teaser|report|upsell).*)$",
            Pattern.CASE_INSENSITIVE);

    // --- componentType patterns (minified + unminified Beduin cards) --------

    private static final Pattern COMP_INSTALLMENTS = Pattern.compile(
            "^(?:creditentrypoint|creditcalculator|creditinfooffers|creditinfoicons"
                    + "|creditcard|creditfaq|creditinput|monthlypaymentblock"
                    + "|internaladvcreditbanner|advskeletoncredit.*"
                    + "|.*creditentrypoint.*|.*creditcalculator.*|.*creditbroker.*"
                    + "|.*creditoffer.*|.*installment.*|.*leasingcalculator.*|.*autoleasing.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern COMP_JOURNAL = Pattern.compile(
            "^(?:journal|journalcontent|.*journal.*|.*automedia.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern COMP_ASK_SELLER = Pattern.compile(
            "^(?:.*icebreakers?.*|.*fastchat.*|.*quickchat.*"
                    + "|.*chatstarter.*|.*askseller.*|.*quickquestion.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern COMP_RECOMMENDATIONS = Pattern.compile(
            "^(?:comtransrecommendations|itemcardcomplementary"
                    + "|.*recommendations.*|.*complementary.*)$",
            Pattern.CASE_INSENSITIVE);

    /**
     * Ad banners inside Beduin offer cards: {@code Adv<Upper>...} (never
     * {@code Advert...}), {@code InternalAdvCreditBanner}, and
     * {@code VacancyGigsBanner}.
     */
    private static final Pattern COMP_ADS = Pattern.compile(
            "^(?:Adv(?!ert)[A-Z].*|InternalAdvCreditBanner|VacancyGigsBanner|.*PromoBanner.*)$");

    private static final Pattern COMP_REPORT_UPSELL = Pattern.compile(
            "^(?:.*autoteka(?:teaser|report|select|upsell|contactinsight).*"
                    + "|.*domoteka(?:teaser|report|upsell).*)$",
            Pattern.CASE_INSENSITIVE);

    /**
     * Core offer-page blocks that structural fallbacks must never hide
     * (Contacts, Title, Price, Description, Seller/Employer info, Badges,
     * Trust factors, Toolbar, Gallery, Parameters).
     */
    private static final Pattern CORE_COMPONENT_TYPE = Pattern.compile(
            "^(?:.*contacts.*|.*price.*|.*description.*|.*parameters.*"
                    + "|.*maintitle.*|.*vacancytitle.*|.*vacancysalary.*"
                    + "|.*seller.*|.*employer.*|.*address.*|.*gallery.*"
                    + "|.*badgebar.*|.*trustfactor.*|.*toolbar.*"
                    + "|itemcardabuse|itemcardmetadataandstats"
                    + "|itemcardrootcontainer|itemcardskeleton"
                    + "|itemcardsearchsuggests|phonebutton|messengerbutton|phonemessengerrow)$",
            Pattern.CASE_INSENSITIVE);

    /** Sentinel stored in FILTER_CACHE when an entry maps to itself (prevents WeakHashMap value->key pin). */
    private static final Object UNCHANGED = new Object();

    private static final Object CACHE_LOCK = new Object();
    private static final Map<Object, CacheEntry> FILTER_CACHE = new WeakHashMap<>();

    private static volatile Method beduinGetJsonMethod;
    private static volatile Constructor<?> beduinStringCtor;

    private BeduinOfferFilter() {
    }

    /** Flipped to {@code true} at patch time by {@code RemoveAdsPatch}. */
    public static boolean isRemoveAdsPatched() {
        return false;
    }

    /** Flipped to {@code true} at patch time by {@code UiTweaksPatch}. */
    public static boolean isUiTweaksPatched() {
        return false;
    }

    /**
     * Filters a {@code com.avito.android.remote.model.BeduinV2} returned by
     * {@code AdvertDetailsScenario.getBeduin()}. Returns the original instance
     * when nothing needs to be changed or on any error.
     */
    public static Object filter(Object beduin) {
        if (beduin == null) {
            return null;
        }
        int flags = activeFlags();
        if (flags == 0) {
            return beduin;
        }
        synchronized (CACHE_LOCK) {
            CacheEntry cached = FILTER_CACHE.get(beduin);
            if (cached != null && cached.flags == flags) {
                return cached.result == UNCHANGED ? beduin : cached.result;
            }
        }
        try {
            String json = readBeduinJson(beduin);
            if (json == null || json.isEmpty() || json.length() > MAX_BEDUIN_JSON_CHARS) {
                return beduin;
            }
            String filtered = filterBeduinJson(json, flags);
            Object result = beduin;
            if (filtered != null && !filtered.equals(json)) {
                Object rebuilt = newBeduinV2(beduin, filtered);
                if (rebuilt != null) {
                    result = rebuilt;
                }
            }
            synchronized (CACHE_LOCK) {
                if (result == beduin) {
                    FILTER_CACHE.put(beduin, new CacheEntry(flags, UNCHANGED));
                } else {
                    // result does not reference beduin, so neither entry creates a value->key pin.
                    FILTER_CACHE.put(beduin, new CacheEntry(flags, result));
                    FILTER_CACHE.put(result, new CacheEntry(flags, UNCHANGED));
                }
            }
            return result;
        } catch (Throwable ignored) {
            return beduin;
        }
    }

    static int activeFlags() {
        int flags = 0;
        if (isRemoveAdsPatched()) {
            flags |= FLAG_HIDE_ADS;
        }
        if (isUiTweaksPatched()) {
            if (MorpheSettings.isEnabled("avito_hide_installments", true)) {
                flags |= FLAG_HIDE_INSTALLMENTS;
            }
            if (MorpheSettings.isEnabled("avito_hide_ask_seller", true)) {
                flags |= FLAG_HIDE_ASK_SELLER;
            }
            if (MorpheSettings.isEnabled("avito_hide_offer_recommendations", true)) {
                flags |= FLAG_HIDE_RECOMMENDATIONS;
            }
            if (MorpheSettings.isEnabled("avito_hide_offer_journal", true)) {
                flags |= FLAG_HIDE_JOURNAL;
            }
            if (MorpheSettings.isEnabled("avito_expand_description", true)) {
                flags |= FLAG_EXPAND_DESCRIPTION;
            }
            if (MorpheSettings.isEnabled("avito_hide_report_upsell", true)) {
                flags |= FLAG_HIDE_REPORT_UPSELL;
            }
        }
        return flags;
    }

    /**
     * Package-private core entry point (also exercised directly by host/ART tests).
     * Returns {@code null} when no modification was needed, or the updated JSON
     * string when at least one mutation occurred.
     */
    public static String filterBeduinJson(String json, int flags) {
        if (json == null || json.isEmpty() || flags == 0) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(json);
            boolean modified = false;

            JSONObject main = root.optJSONObject("main");
            if (main != null) {
                JSONObject params = main.optJSONObject("params");
                if (params != null && filterParams(params, flags)) {
                    modified = true;
                }
                JSONObject rootComponent = main.optJSONObject("rootComponent");
                if (rootComponent != null && filterComponentTree(rootComponent, flags, 0)) {
                    modified = true;
                }
            }

            if ((flags & FLAG_EXPAND_DESCRIPTION) != 0) {
                JSONObject components = root.optJSONObject("components");
                if (components != null && expandDescriptionTemplates(components)) {
                    modified = true;
                }
            }

            return modified ? root.toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---------------------------------------------------------------------
    // Layer A: main.params filtering (unminified cards)
    // ---------------------------------------------------------------------

    private static boolean filterParams(JSONObject params, int flags) throws JSONException {
        boolean modified = false;
        Iterator<String> keys = params.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || params.isNull(key)) {
                continue;
            }
            if ((flags & FLAG_HIDE_INSTALLMENTS) != 0 && PARAM_INSTALLMENTS.matcher(key).matches()) {
                params.putOpt(key, JSONObject.NULL);
                modified = true;
                continue;
            }
            if ((flags & FLAG_HIDE_JOURNAL) != 0 && PARAM_JOURNAL.matcher(key).matches()) {
                params.putOpt(key, JSONObject.NULL);
                modified = true;
                continue;
            }
            if ((flags & FLAG_HIDE_RECOMMENDATIONS) != 0 && PARAM_RECOMMENDATIONS.matcher(key).matches()) {
                params.putOpt(key, JSONObject.NULL);
                modified = true;
                continue;
            }
            if ((flags & FLAG_HIDE_ADS) != 0 && PARAM_ADS.matcher(key).matches()) {
                params.putOpt(key, JSONObject.NULL);
                modified = true;
                continue;
            }
            if ((flags & FLAG_HIDE_REPORT_UPSELL) != 0 && PARAM_REPORT_UPSELL.matcher(key).matches()) {
                params.putOpt(key, JSONObject.NULL);
                modified = true;
                continue;
            }
            if ((flags & FLAG_HIDE_ASK_SELLER) != 0 && PARAM_ASK_SELLER.matcher(key).matches()) {
                Object val = params.opt(key);
                if (val instanceof JSONObject && hasNonEmptyChatHistory((JSONObject) val)) {
                    if (stripAskSellerKeepingHistory((JSONObject) val)) {
                        modified = true;
                    }
                } else {
                    params.putOpt(key, JSONObject.NULL);
                    modified = true;
                }
            }
        }
        return modified;
    }

    // ---------------------------------------------------------------------
    // Layer B: main.rootComponent tree filtering
    // ---------------------------------------------------------------------

    private static boolean filterComponentTree(JSONObject obj, int flags, int depth) throws JSONException {
        return filterComponentTree(obj, flags, depth, false, false);
    }

    private static boolean filterComponentTree(
            JSONObject obj,
            int flags,
            int depth,
            boolean allowStructural,
            boolean inDescription) throws JSONException {
        if (obj == null || depth > MAX_TREE_DEPTH) {
            return false;
        }
        boolean modified = false;

        boolean descContext = inDescription || isDescriptionComponent(obj);
        String ft = obj.optString("functionType", "");

        // If this node is a Condition or When whose branch is a hidden block,
        // replace that branch with null so Beduin drops it natively.
        if ("Condition".equals(ft)) {
            if (filterConditionalBranch(obj, "!trueResult", flags, allowStructural)) {
                modified = true;
            }
            if (filterConditionalBranch(obj, "!falseResult", flags, allowStructural)) {
                modified = true;
            }
        } else if ("When".equals(ft)) {
            if (filterConditionalBranch(obj, "!defaultResult", flags, allowStructural)) {
                modified = true;
            }
            JSONArray cases = obj.optJSONArray("cases");
            if (cases != null) {
                for (int i = 0; i < cases.length(); i++) {
                    JSONObject c = cases.optJSONObject(i);
                    if (c != null && filterConditionalBranch(c, "!result", flags, allowStructural)) {
                        modified = true;
                    }
                }
            }
        }

        // Expand description: only strip expandableText inside description blocks
        // so unrelated collapsed RichText (seller bios, legal disclaimers) stay intact.
        if ((flags & FLAG_EXPAND_DESCRIPTION) != 0 && descContext && stripExpandableTextIfDescription(obj)) {
            modified = true;
        }

        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || obj.isNull(key)) {
                continue;
            }
            Object child = obj.opt(key);
            if (child instanceof JSONArray) {
                boolean isScrollItems = "items".equals(key) || "arrays".equals(key);
                boolean isChildrenArray = "children".equals(key);
                if (filterArray((JSONArray) child, flags, depth + 1, isScrollItems, isChildrenArray, descContext)) {
                    modified = true;
                }
            } else if (child instanceof JSONObject) {
                if (filterComponentTree((JSONObject) child, flags, depth + 1, false, descContext)) {
                    modified = true;
                }
            }
        }
        return modified;
    }

    private static boolean isDescriptionComponent(JSONObject obj) {
        String ct = obj.optString("componentType", "");
        if (!ct.isEmpty() && ct.toLowerCase(Locale.ROOT).contains("description")) {
            return true;
        }
        String tag = obj.optString("tag", "");
        return !tag.isEmpty() && tag.toLowerCase(Locale.ROOT).contains("description");
    }

    private static boolean filterConditionalBranch(
            JSONObject cond, String branchKey, int flags, boolean allowStructural) throws JSONException {
        JSONObject branch = cond.optJSONObject(branchKey);
        if (branch == null) {
            return false;
        }
        int match = matchHiddenComponent(branch, flags, allowStructural);
        if (match == MATCH_DROP) {
            cond.putOpt(branchKey, JSONObject.NULL);
            return true;
        }
        if (match == MATCH_KEEP_HISTORY) {
            return stripAskSellerKeepingHistory(branch);
        }
        return false;
    }

    private static boolean filterArray(
            JSONArray array,
            int flags,
            int depth,
            boolean isScrollItems,
            boolean isChildrenArray,
            boolean inDescription) throws JSONException {
        if (array == null || array.length() == 0 || depth > MAX_TREE_DEPTH) {
            return false;
        }
        boolean modified = false;
        boolean needCompact = false;
        int len = array.length();
        for (int i = 0; i < len; i++) {
            Object el = array.opt(i);
            if (el == null || el == JSONObject.NULL) {
                continue;
            }
            if (el instanceof JSONObject) {
                JSONObject item = (JSONObject) el;
                int match = matchHiddenComponent(item, flags, isScrollItems);
                if (match == MATCH_DROP) {
                    if (isChildrenArray) {
                        array.put(i, JSONObject.NULL);
                        needCompact = true;
                    } else {
                        // Scroll items & other Beduin arrays already carry null entries
                        // filtered out via Filter(Not(CheckNull(it))); keeping slot
                        // indices intact prevents any ArrayGet shift.
                        array.put(i, JSONObject.NULL);
                    }
                    modified = true;
                    continue;
                }
                if (match == MATCH_KEEP_HISTORY) {
                    if (stripAskSellerKeepingHistory(item)) {
                        modified = true;
                    }
                    continue;
                }
                if (filterComponentTree(item, flags, depth + 1, isScrollItems, inDescription)) {
                    modified = true;
                }
            } else if (el instanceof JSONArray) {
                if (filterArray((JSONArray) el, flags, depth + 1, isScrollItems, false, inDescription)) {
                    modified = true;
                }
            }
        }
        if (needCompact) {
            compactNulls(array);
        }
        return modified;
    }

    private static void compactNulls(JSONArray array) throws JSONException {
        int write = 0;
        for (int i = 0; i < array.length(); i++) {
            Object el = array.opt(i);
            if (el != null && el != JSONObject.NULL) {
                if (write != i) {
                    array.put(write, el);
                }
                write++;
            }
        }
        for (int i = array.length() - 1; i >= write; i--) {
            array.remove(i);
        }
    }

    private static final int MATCH_NONE = 0;
    private static final int MATCH_DROP = 1;
    private static final int MATCH_KEEP_HISTORY = 2;

    private static int matchHiddenComponent(JSONObject obj, int flags, boolean allowStructural) {
        String ft = obj.optString("functionType", "");
        if ("Condition".equals(ft) || "When".equals(ft)) {
            return MATCH_NONE;
        }
        String ct = obj.optString("componentType", "");
        if (!ct.isEmpty()) {
            if ((flags & FLAG_HIDE_ADS) != 0 && COMP_ADS.matcher(ct).matches()) {
                return MATCH_DROP;
            }
            if ((flags & FLAG_HIDE_INSTALLMENTS) != 0 && COMP_INSTALLMENTS.matcher(ct).matches()) {
                return MATCH_DROP;
            }
            if ((flags & FLAG_HIDE_JOURNAL) != 0 && COMP_JOURNAL.matcher(ct).matches()) {
                return MATCH_DROP;
            }
            if ((flags & FLAG_HIDE_RECOMMENDATIONS) != 0 && COMP_RECOMMENDATIONS.matcher(ct).matches()) {
                return MATCH_DROP;
            }
            if ((flags & FLAG_HIDE_REPORT_UPSELL) != 0 && COMP_REPORT_UPSELL.matcher(ct).matches()) {
                return MATCH_DROP;
            }
            if ((flags & FLAG_HIDE_ASK_SELLER) != 0 && COMP_ASK_SELLER.matcher(ct).matches()) {
                return hasNonEmptyChatHistory(obj) ? MATCH_KEEP_HISTORY : MATCH_DROP;
            }
            if (CORE_COMPONENT_TYPE.matcher(ct).matches()) {
                return MATCH_NONE;
            }
        }

        if (!allowStructural) {
            return MATCH_NONE;
        }

        // Structural fallback for top-level scroll-array items whose componentType
        // was renamed, wrapped in a generic Box/Column, or minified. Skip Beduin
        // expression helpers (objects with functionType and no componentType).
        if (!ft.isEmpty() && ct.isEmpty()) {
            return MATCH_NONE;
        }
        int[] budget = new int[] {MAX_STRUCTURAL_SCAN_NODES};
        return matchStructuralItem(obj, obj, flags, 0, budget);
    }

    private static int matchStructuralItem(
            JSONObject rootItem, JSONObject obj, int flags, int depth, int[] budget) {
        if (obj == null || depth > 2 || budget[0] <= 0) {
            return MATCH_NONE;
        }
        budget[0]--;
        String ct = obj.optString("componentType", "");
        if (!ct.isEmpty() && CORE_COMPONENT_TYPE.matcher(ct).matches()) {
            return MATCH_NONE;
        }

        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || obj.isNull(key)) {
                continue;
            }
            if ((flags & FLAG_HIDE_JOURNAL) != 0
                    && ("journalMedia".equalsIgnoreCase(key) || "autoMedia".equalsIgnoreCase(key))) {
                return MATCH_DROP;
            }
            if ((flags & FLAG_HIDE_INSTALLMENTS) != 0
                    && ("creditEntryPoint".equalsIgnoreCase(key)
                    || "creditCalculator".equalsIgnoreCase(key)
                    || "leasingCalculator".equalsIgnoreCase(key))) {
                return MATCH_DROP;
            }
            if ((flags & FLAG_HIDE_REPORT_UPSELL) != 0
                    && ("autotekaTeaser".equalsIgnoreCase(key)
                    || "autotekaTeaserSelect".equalsIgnoreCase(key)
                    || "domotekaReportTeaser".equalsIgnoreCase(key))) {
                return MATCH_DROP;
            }
            if ((flags & FLAG_HIDE_ASK_SELLER) != 0
                    && ("iceBreakers".equalsIgnoreCase(key)
                    || "redesignIceBreakers".equalsIgnoreCase(key)
                    || "fastChatStart".equalsIgnoreCase(key)
                    || "chatStarter".equalsIgnoreCase(key))) {
                return hasNonEmptyChatHistory(rootItem) ? MATCH_KEEP_HISTORY : MATCH_DROP;
            }

            Object val = obj.opt(key);
            if (val instanceof String) {
                String text = ((String) val).trim();
                if (!text.isEmpty() && text.length() <= 160) {
                    int textMatch = matchStructuralText(key, text, flags, rootItem);
                    if (textMatch != MATCH_NONE) {
                        return textMatch;
                    }
                }
            } else if (val instanceof JSONObject && depth < 2) {
                int nested = matchStructuralItem(rootItem, (JSONObject) val, flags, depth + 1, budget);
                if (nested != MATCH_NONE) {
                    return nested;
                }
            } else if (val instanceof JSONArray && depth == 0 && "children".equals(key)) {
                // Only inspect immediate layout children (e.g. a generic Box/Column
                // wrapping an ask-seller/journal heading), never nested badge/chip arrays.
                JSONArray arr = (JSONArray) val;
                int limit = Math.min(arr.length(), 4);
                for (int i = 0; i < limit && budget[0] > 0; i++) {
                    JSONObject nestedObj = arr.optJSONObject(i);
                    if (nestedObj != null) {
                        int nested = matchStructuralItem(rootItem, nestedObj, flags, depth + 1, budget);
                        if (nested != MATCH_NONE) {
                            return nested;
                        }
                    }
                }
            }
        }
        return MATCH_NONE;
    }

    private static int matchStructuralText(String key, String text, int flags, JSONObject rootItem) {
        String lowerKey = key.toLowerCase(Locale.ROOT);
        boolean isHeadingKey = lowerKey.equals("title")
                || lowerKey.equals("contacttitle")
                || lowerKey.equals("header")
                || lowerKey.equals("text")
                || lowerKey.equals("tag")
                || lowerKey.equals("id");
        if (!isHeadingKey) {
            return MATCH_NONE;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if ((flags & FLAG_HIDE_ASK_SELLER) != 0
                && (lower.equals("спросите у продавца")
                || lower.contains("ice-breaker")
                || lower.contains("icebreaker")
                || lower.contains("fast-chat")
                || lower.contains("fastchat"))) {
            return hasNonEmptyChatHistory(rootItem) ? MATCH_KEEP_HISTORY : MATCH_DROP;
        }
        if ((flags & FLAG_HIDE_JOURNAL) != 0
                && (lower.contains("а это наш журнал")
                || lower.equals("журнал авито")
                || lower.contains("auto-journal"))) {
            return MATCH_DROP;
        }
        if ((flags & FLAG_HIDE_INSTALLMENTS) != 0
                && (lower.equals("расчёт кредита")
                || lower.equals("расчет кредита")
                || lower.equals("credit-calc")
                || lower.equals("credit-offers"))) {
            return MATCH_DROP;
        }
        if ((flags & FLAG_HIDE_RECOMMENDATIONS) != 0
                && ("i2i-section".equals(lower) || lower.equals("похожие объявления"))) {
            return MATCH_DROP;
        }
        if ((flags & FLAG_HIDE_REPORT_UPSELL) != 0
                && (lower.startsWith("есть отчёт автотеки")
                || lower.startsWith("есть отчет автотеки")
                || lower.startsWith("отчёт домотеки")
                || lower.startsWith("отчет домотеки"))) {
            return MATCH_DROP;
        }
        return MATCH_NONE;
    }

    private static boolean hasNonEmptyChatHistory(JSONObject obj) {
        return hasNonEmptyChatHistoryRecursive(obj, 0);
    }

    private static boolean hasNonEmptyChatHistoryRecursive(JSONObject obj, int depth) {
        if (obj == null || depth > 4) {
            return false;
        }
        JSONObject history = obj.optJSONObject("chatHistory");
        if (history != null) {
            String channelId = history.optString("channelId", "");
            JSONArray messages = history.optJSONArray("messages");
            if (!channelId.isEmpty() && messages != null && messages.length() > 0) {
                return true;
            }
        }
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || "chatHistory".equals(key)) {
                continue;
            }
            Object child = obj.opt(key);
            if (child instanceof JSONObject) {
                if (hasNonEmptyChatHistoryRecursive((JSONObject) child, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean stripAskSellerKeepingHistory(JSONObject obj) throws JSONException {
        return stripAskSellerKeepingHistoryRecursive(obj, 0);
    }

    private static boolean stripAskSellerKeepingHistoryRecursive(
            JSONObject obj, int depth) throws JSONException {
        if (obj == null || depth > 4) {
            return false;
        }
        boolean modified = false;
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || "chatHistory".equals(key) || obj.isNull(key)) {
                continue;
            }
            Object val = obj.opt(key);
            if ("redesignIceBreakers".equals(key)
                    || "texts".equals(key)
                    || "fastChatStart".equals(key)
                    || "chatStarter".equals(key)) {
                obj.putOpt(key, JSONObject.NULL);
                modified = true;
            } else if ("iceBreakers".equals(key)) {
                if (val instanceof JSONObject) {
                    JSONObject inner = (JSONObject) val;
                    if (hasNonEmptyChatHistory(inner)) {
                        if (stripAskSellerKeepingHistoryRecursive(inner, depth + 1)) {
                            modified = true;
                        }
                    } else {
                        obj.putOpt(key, JSONObject.NULL);
                        modified = true;
                    }
                } else {
                    // JSONArray or primitive prompt list — null out directly.
                    obj.putOpt(key, JSONObject.NULL);
                    modified = true;
                }
            } else if (val instanceof JSONObject) {
                if (stripAskSellerKeepingHistoryRecursive((JSONObject) val, depth + 1)) {
                    modified = true;
                }
            }
        }
        return modified;
    }

    // ---------------------------------------------------------------------
    // Layer C: Expand description templates in components map
    // ---------------------------------------------------------------------

    private static boolean expandDescriptionTemplates(JSONObject components) {
        boolean modified = false;
        Iterator<String> keys = components.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            if (name == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (!lower.contains("description")) {
                continue;
            }
            JSONObject def = components.optJSONObject(name);
            if (def != null && stripExpandableTextRecursive(def, 0)) {
                modified = true;
            }
        }
        return modified;
    }

    private static boolean stripExpandableTextRecursive(JSONObject obj, int depth) {
        if (obj == null || depth > 12) {
            return false;
        }
        boolean modified = stripExpandableTextIfDescription(obj);
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || obj.isNull(key)) {
                continue;
            }
            Object child = obj.opt(key);
            if (child instanceof JSONObject) {
                if (stripExpandableTextRecursive((JSONObject) child, depth + 1)) {
                    modified = true;
                }
            } else if (child instanceof JSONArray) {
                JSONArray arr = (JSONArray) child;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject nested = arr.optJSONObject(i);
                    if (nested != null && stripExpandableTextRecursive(nested, depth + 1)) {
                        modified = true;
                    }
                }
            }
        }
        return modified;
    }

    private static boolean stripExpandableTextIfDescription(JSONObject obj) {
        if (!"RichText".equals(obj.optString("componentType"))) {
            return false;
        }
        if (!obj.has("expandableText") || obj.isNull("expandableText")) {
            return false;
        }
        Object exp = obj.opt("expandableText");
        String text = String.valueOf(exp);
        if (text.contains("Читать далее")
                || text.contains("compactNumberOfLines")
                || text.contains("expandStyle")) {
            obj.remove("expandableText");
            return true;
        }
        return false;
    }

    // ---------------------------------------------------------------------
    // Metadata extraction helper for Block Listings top-bar buttons
    // ---------------------------------------------------------------------

    /**
     * Best-effort extraction of the offer title from a parsed Beduin v2 root
     * JSON object, used to label blocked offers added via the Beduin toolbar.
     */
    public static String extractOfferTitle(JSONObject beduinRoot) {
        if (beduinRoot == null) {
            return null;
        }
        try {
            JSONObject main = beduinRoot.optJSONObject("main");
            if (main == null) {
                return null;
            }
            JSONObject params = main.optJSONObject("params");
            if (params != null) {
                String direct = firstTitleIn(params.optJSONObject("titleBlock"));
                if (direct != null) {
                    return direct;
                }
                direct = firstTitleIn(params.optJSONObject("toolbar"));
                if (direct != null) {
                    return direct;
                }
                direct = sanitizeTitle(params.optString("title", ""));
                if (direct != null) {
                    return direct;
                }
            }
            JSONObject rootComponent = main.optJSONObject("rootComponent");
            if (rootComponent != null) {
                int[] budget = new int[] {300};
                return findTitleInRootComponent(rootComponent, 0, budget);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String findTitleInRootComponent(JSONObject obj, int depth, int[] budget) {
        if (obj == null || depth > 12 || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        String ct = obj.optString("componentType", "");
        if ("ItemCardMainTitle".equals(ct) || "VacancyTitle".equals(ct)) {
            String t = sanitizeTitle(obj.optString("text", ""));
            if (t == null) {
                t = sanitizeTitle(obj.optString("title", ""));
            }
            if (t != null) {
                return t;
            }
        } else if (ct.endsWith("ToolbarWithNavbar") || ct.endsWith("Toolbar")) {
            String t = sanitizeTitle(obj.optString("title", ""));
            if (t != null) {
                return t;
            }
        }
        Iterator<String> keys = obj.keys();
        while (keys.hasNext() && budget[0] > 0) {
            String key = keys.next();
            if (key == null || obj.isNull(key)) {
                continue;
            }
            Object child = obj.opt(key);
            if (child instanceof JSONObject) {
                String found = findTitleInRootComponent((JSONObject) child, depth + 1, budget);
                if (found != null) {
                    return found;
                }
            } else if (child instanceof JSONArray) {
                JSONArray arr = (JSONArray) child;
                int limit = Math.min(arr.length(), 40);
                for (int i = 0; i < limit && budget[0] > 0; i++) {
                    JSONObject nested = arr.optJSONObject(i);
                    if (nested != null) {
                        String found = findTitleInRootComponent(nested, depth + 1, budget);
                        if (found != null) {
                            return found;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static String firstTitleIn(JSONObject obj) {
        if (obj == null) {
            return null;
        }
        String t = sanitizeTitle(obj.optString("title", ""));
        return t != null ? t : sanitizeTitle(obj.optString("text", ""));
    }

    private static String sanitizeTitle(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("{{") || "null".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed;
    }

    // ---------------------------------------------------------------------
    // Reflection helpers for com.avito.android.remote.model.BeduinV2
    // ---------------------------------------------------------------------

    public static String readBeduinJson(Object beduin) {
        if (beduin == null) {
            return null;
        }
        try {
            Method m = beduinGetJsonMethod;
            if (m == null || !m.getDeclaringClass().isInstance(beduin)) {
                m = beduin.getClass().getMethod("getJson");
                beduinGetJsonMethod = m;
            }
            Object val = m.invoke(beduin);
            return val instanceof String ? (String) val : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object newBeduinV2(Object template, String json) {
        try {
            Constructor<?> ctor = beduinStringCtor;
            if (ctor == null || ctor.getDeclaringClass() != template.getClass()) {
                ctor = template.getClass().getConstructor(String.class);
                beduinStringCtor = ctor;
            }
            return ctor.newInstance(json);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class CacheEntry {
        final int flags;
        final Object result;

        CacheEntry(int flags, Object result) {
            this.flags = flags;
            this.result = result;
        }
    }
}
