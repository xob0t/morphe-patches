package app.avito.patches.ads

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.methodCall
import app.morphe.patcher.string

private const val HERO_BANNER_WIDGET = "Lcom/avito/android/remote/model/serp/HeroBannerWidget;"
private const val ITEMS_CAROUSEL_WIDGET = "Lcom/avito/android/remote/model/inset/ItemsCarouselWidget;"

/**
 * Matches the commercial banner loader by its unsupported-type error. Avito 235.1
 * repackaged both the loader and RxJava into the default package, so the method is
 * matched by its string and any object return type (the Rx observable class).
 */
object CommercialBannerLoaderErrorFingerprint : Fingerprint(
    returnType = "L",
    filters = listOf(
        string("Not supported SerpBanner type: "),
    ),
)

/**
 * Matches the home hero-banner widget converter: the method that turns the network
 * `HeroBannerWidget` model into the rendered widget item. Nulling it stops the
 * widget from ever building.
 *
 * Identified by stable model calls so it survives per-release minification. Avito
 * 230.5 obfuscated both the converter and its return type, while the input model and
 * its getters remained stable. Requiring the getter calls also excludes the fake
 * converter, which has the same signature but immediately returns null.
 */
object HeroBannerWidgetConverterFingerprint : Fingerprint(
    parameters = listOf(
        HERO_BANNER_WIDGET,
    ),
    filters = listOf(
        methodCall(
            definingClass = HERO_BANNER_WIDGET,
            name = "getTitle",
        ),
        methodCall(
            definingClass = HERO_BANNER_WIDGET,
            name = "getToolbarConfig",
        ),
    ),
    custom = { method, _ ->
        method.implementation != null &&
            method.returnType.startsWith("L")
    },
)

/**
 * Matches the SERP converter for item carousels. Promotional carousels use the
 * model's background image to render a banner behind their header and listings;
 * ordinary item carousels do not, so the patch can suppress only that surface.
 *
 * Not pinned to a package: Avito 235.1 repackaged the converter into the default
 * package. The model-typed signature and getter call identify it on their own.
 */
object ItemsCarouselWidgetConverterFingerprint : Fingerprint(
    parameters = listOf(
        ITEMS_CAROUSEL_WIDGET,
        "Z",
        "Z",
        "I",
    ),
    filters = listOf(
        methodCall(
            definingClass = ITEMS_CAROUSEL_WIDGET,
            name = "getBackgroundImage",
        ),
    ),
    custom = { method, _ ->
        method.implementation != null &&
            method.returnType.startsWith("L")
    },
)

object HeroBannerToolbarConfigFingerprint : Fingerprint(
    definingClass = "Lcom/avito/android/remote/model/serp/HeroBannerWidget;",
    name = "getToolbarConfig",
    returnType = "Lcom/avito/android/remote/model/ToolbarConfig;",
    parameters = emptyList(),
)

/**
 * The My listings collector submits both personal-banner renderers and the
 * user's listings to the adapter. Match the submit call inside its Flow emit
 * method so class minification does not affect the hook.
 */
object UserAdvertsItemsCollectorFingerprint : Fingerprint(
    definingClass = "Lcom/avito/android/user_adverts/tab_screens/adverts/",
    name = "emit",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/Object;", "Lkotlin/coroutines/Continuation;"),
    filters = listOf(
        methodCall(
            name = "submitList",
            parameters = listOf("Ljava/util/List;", "Ljava/lang/Runnable;"),
            returnType = "V",
        ),
    ),
)

/**
 * Matches `SuggestResponse.getResult()` on the unobfuscated `/api/20/suggest`
 * network model — the single entry point feeding `SearchSuggestFragment` for
 * both empty-query (history/promo) and typed search suggestions.
 */
object SuggestResponseResultFingerprint : Fingerprint(
    definingClass = "Lcom/avito/android/remote/model/SuggestResponse;",
    name = "getResult",
    returnType = "Ljava/util/List;",
    parameters = emptyList(),
)
