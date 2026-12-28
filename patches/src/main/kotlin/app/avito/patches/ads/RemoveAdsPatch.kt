package app.avito.patches.ads

import app.avito.patches.blacklist.BeduinLazyAdapterSubmitListFingerprint
import app.avito.patches.blacklist.SerpElementsConverterFingerprint
import app.avito.patches.shared.Constants.COMPATIBILITY_AVITO
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructionsOrNull
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.shared.childrenNamed
import app.shared.getOrCreateApplicationMetaData
import app.shared.methodReferenceOrNull
import app.shared.removeChildren
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import org.w3c.dom.Element

private val adPermissions = setOf(
    "com.google.android.gms.permission.AD_ID",
    "android.permission.ACCESS_ADSERVICES_ATTRIBUTION",
    "android.permission.ACCESS_ADSERVICES_AD_ID",
)

private val adComponents = setOf(
    "com.yandex.mobile.ads.common.AdActivity",
    "com.yandex.mobile.ads.core.initializer.MobileAdsInitializeProvider",
    "com.my.target.common.MyTargetActivity",
    "com.my.target.common.MyTargetContentProvider",
)

private val adProperties = setOf(
    "android.adservices.AD_SERVICES_CONFIG",
)

private val adMetaDataDefaults = mapOf(
    "google_analytics_adid_collection_enabled" to "false",
)

private const val ADVERT_DETAILS = "Lcom/avito/android/remote/model/AdvertDetails;"
private const val ADVERT_DETAILS_SCENARIO = "Lcom/avito/android/remote/model/AdvertDetailsScenario;"
private const val BEDUIN_V2 = "Lcom/avito/android/remote/model/BeduinV2;"
private const val AD_CLEANUP_CLASS = "Lapp/avito/morphe/AdCleanup;"
private const val BEDUIN_OFFER_FILTER_CLASS = "Lapp/avito/morphe/BeduinOfferFilter;"
private const val BRANDSPACE_LINK_SOURCE_FILE = "BrandspaceLink.kt"
private const val SERP_BEDUIN_V2_WIDGET_SOURCE_FILE = "SerpBeduinV2Widget.kt"
private const val SERP_ELEMENT = "Lcom/avito/android/remote/model/SerpElement;"
private const val NATIVE_VIDEO = "Lcom/avito/android/remote/model/NativeVideo;"
private const val VIDEO = "Lcom/avito/android/remote/model/Video;"
private const val AUTOTEKA_TEASER_RESULT = "Lcom/avito/android/remote/model/autotekateaser/AutotekaTeaserResult;"
private const val GALLERY_TEASER = "Lcom/avito/android/remote/model/model_card/GalleryTeaser;"
private const val LIST = "Ljava/util/List;"
private const val MAP = "Ljava/util/Map;"
private const val BOOLEAN = "Z"

private val hiddenRewardLayouts = listOf(
    "res/layout/item_rewards.xml",
    "res/layout/reward_bug_entry_floating_view.xml",
)

private val hiddenAdLayouts = listOf(
    "res/layout/ad_avito.xml",
    "res/layout/ad_avito_network_bdui.xml",
    "res/layout/ad_avito_network_avl_bdui.xml",
    "res/layout/yandex_ad.xml",
    "res/layout/yandex_list_ad.xml",
    "res/layout/my_target_ad.xml",
    "res/layout/my_target_list_ad.xml",
    "res/layout/sales_promo_widget_item.xml",
)

// Avito 240.0 dropped the Yandex AVL ad together with its layout, blueprint and
// presenter. Older supported builds still ship it, so hide it only when present.
private val legacyAdLayouts = listOf(
    "res/layout/yandex_avl_ad.xml",
)

private val hiddenHomeBannerLayouts = listOf(
    "res/layout/hero_banner.xml",
    "res/layout/hero_banner_toolbar.xml",
    "res/layout/main_promo_banner_toolbar.xml",
)

private fun Method.isCarouselGalleryConverter(): Boolean {
    if (!AccessFlags.STATIC.isSet(accessFlags) || returnType != "Ljava/util/ArrayList;" || implementation == null) {
        return false
    }

    val parameters = parameterTypes.map { it.toString() }
    val galleryTeaserIndex = parameters.indexOf(GALLERY_TEASER)
    if (galleryTeaserIndex < 0) return false

    return parameters.getOrNull(0) == NATIVE_VIDEO &&
        parameters.getOrNull(1) == VIDEO &&
        parameters.getOrNull(2) == AUTOTEKA_TEASER_RESULT &&
        parameters.lastOrNull() == BOOLEAN &&
        parameters.drop(galleryTeaserIndex + 1).contains(MAP)
}

private fun Method.galleryTeaserParameterIndexes(): List<Int> {
    val parameters = parameterTypes.map { it.toString() }
    val galleryTeaserIndex = parameters.indexOf(GALLERY_TEASER)
    if (galleryTeaserIndex < 0) return emptyList()

    val extraTeaserListIndexes = parameters
        .withIndex()
        .drop(galleryTeaserIndex + 1)
        .takeWhile { it.value != MAP }
        .filter { it.value == LIST }
        // The first three post-gallery lists are image/realty image inputs.
        .drop(3)
        .map { it.index }

    return listOf(galleryTeaserIndex) + extraTeaserListIndexes
}

private fun nullParametersInstructions(parameterIndexes: List<Int>) = buildString {
    appendLine("const/4 v0, 0x0")
    parameterIndexes.forEach { index ->
        appendLine("move-object/from16 p$index, v0")
    }
}

// Rx `Observable.error(Throwable)`: a static factory on the loader's own return type.
// Matched structurally because Avito 235.1 repackaged RxJava (`z` became `dxi1`) and
// R8 narrowed the factory's return type to an obfuscated subclass.
private fun MethodReference.isRxThrowableObservableFactory(observableType: String) =
    definingClass == observableType &&
        returnType.startsWith("L") &&
        parameterTypes.map { it.toString() } == listOf("Ljava/lang/Throwable;")

private fun Element.hideView() {
    setAttribute("android:visibility", "gone")
    setAttribute("android:layout_width", "0dp")
    setAttribute("android:layout_height", "0dp")
    setAttribute("android:layout_margin", "0dp")
    setAttribute("android:layout_marginTop", "0dp")
    setAttribute("android:layout_marginBottom", "0dp")
    setAttribute("android:layout_marginStart", "0dp")
    setAttribute("android:layout_marginEnd", "0dp")
    setAttribute("android:clickable", "false")
    setAttribute("android:focusable", "false")
    setAttribute("android:importantForAccessibility", "no")
}

private val removeAdResourcesPatch = resourcePatch {
    compatibleWith(COMPATIBILITY_AVITO)

    execute {
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement
            val application = manifest.childrenNamed("application").single()

            manifest.removeChildren(
                manifest.childrenNamed("uses-permission")
                    .filter { it.getAttribute("android:name") in adPermissions },
            )

            application.removeChildren(
                application.childrenNamed("property")
                    .filter { it.getAttribute("android:name") in adProperties },
            )

            listOf("activity", "provider", "service", "receiver").forEach { tag ->
                application.childrenNamed(tag)
                    .filter { it.getAttribute("android:name") in adComponents }
                    .forEach { component ->
                        component.setAttribute("android:enabled", "false")
                        component.setAttribute("android:exported", "false")
                    }
            }

            adMetaDataDefaults.forEach { (name, value) ->
                application.getOrCreateApplicationMetaData(name)
                    .setAttribute("android:value", value)
            }
        }

        // Every ad/banner surface is mandatory: if an expected layout (or the ad
        // element inside it) is gone, the app changed and the patch is stale, so we
        // fail loudly instead of silently shipping ads. Missing surfaces are collected
        // and reported together. (Older builds that lack some surfaces are out of
        // scope — we only patch current releases.)
        val missing = mutableListOf<String>()
        var hiddenLayouts = 0

        (hiddenRewardLayouts + hiddenAdLayouts).forEach { path ->
            if (!this[path].isFile) {
                missing += path
                return@forEach
            }
            document(path).use { document ->
                document.documentElement.hideView()
            }
            hiddenLayouts++
        }

        legacyAdLayouts.filter { this[it].isFile }.forEach { path ->
            document(path).use { document ->
                document.documentElement.hideView()
            }
            hiddenLayouts++
        }

        var hiddenHomeBannerLayoutsCount = 0
        hiddenHomeBannerLayouts.forEach { path ->
            if (!this[path].isFile) {
                missing += path
                return@forEach
            }
            document(path).use { document ->
                val root = document.documentElement
                val hidden = if (root.nodeName == "merge") {
                    val banners = root.childrenNamed(
                        "androidx.constraintlayout.widget.ConstraintLayout",
                        "com.google.android.material.appbar.CollapsingToolbarLayout",
                    )
                    banners.forEach(Element::hideView)
                    banners.isNotEmpty()
                } else {
                    root.hideView()
                    true
                }
                if (hidden) hiddenHomeBannerLayoutsCount++ else missing += "$path (no banner view)"
            }
        }

        val heroBannerPath = "res/layout/bx_content_fragment.xml"
        if (this[heroBannerPath].isFile) {
            document(heroBannerPath).use { document ->
                val shadows = document.documentElement.childrenNamed("FrameLayout")
                    .filter { it.getAttribute("android:id") == "@id/hero_banner_shadow" }
                shadows.forEach(Element::hideView)
                if (shadows.isNotEmpty()) {
                    hiddenHomeBannerLayoutsCount++
                } else {
                    missing += "$heroBannerPath (@id/hero_banner_shadow)"
                }
            }
        } else {
            missing += heroBannerPath
        }

        if (missing.isNotEmpty()) {
            throw PatchException(
                "Remove ads: ${missing.size} expected ad/banner surface(s) not found — " +
                    "the app layout changed, update RemoveAdsPatch: ${missing.joinToString(", ")}",
            )
        }

        println(
            "Remove ads: hid $hiddenLayouts ad/reward layouts and " +
                "$hiddenHomeBannerLayoutsCount home banner layouts (all required surfaces present).",
        )
    }
}

@Suppress("unused")
val removeAdsPatch = bytecodePatch(
    name = "Remove ads",
    description = "Disables Avito ads by removing ad SDK entry points and short-circuiting commercial banner loading.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_AVITO)
    dependsOn(removeAdResourcesPatch)
    extendWith("extensions/extension.mpe")

    execute {
        // Every ad surface is mandatory: ad entry points are core to the app, so a
        // fingerprint that no longer resolves means the app changed and the patch is
        // stale — fail loudly instead of silently shipping ads. (Older builds missing
        // a surface are out of scope; we only patch current releases.)

        // Home hero banner widget: null the converter so the widget never builds.
        HeroBannerWidgetConverterFingerprint.method.addInstructions(
            0,
            """
                const/4 v0, 0x0
                return-object v0
            """,
        )

        // Promotional item carousels render a banner background behind a header
        // and a horizontal listing feed. Suppress only carousels carrying that
        // background, leaving ordinary item carousels intact.
        ItemsCarouselWidgetConverterFingerprint.method.addInstructions(
            0,
            """
                invoke-virtual/range {p1 .. p1}, Lcom/avito/android/remote/model/inset/ItemsCarouselWidget;->getBackgroundImage()Lcom/avito/android/remote/model/inset/ItemsCarouselWidget${'$'}BackgroundImage;
                move-result-object v0
                if-eqz v0, :show_carousel
                const/4 v0, 0x0
                return-object v0
                :show_carousel
                nop
            """,
        )

        // Hero banner toolbar config: return null so no banner toolbar is shown.
        HeroBannerToolbarConfigFingerprint.method.addInstructions(
            0,
            """
                const/4 p0, 0x0
                return-object p0
            """,
        )

        var galleryTeaserConvertersPatched = 0
        var brandspaceLinkClass: String? = null
        var serpBeduinV2WidgetClass: String? = null
        classDefForEach { classDef ->
            if (brandspaceLinkClass == null &&
                classDef.sourceFile == BRANDSPACE_LINK_SOURCE_FILE &&
                '$' !in classDef.type &&
                classDef.type.startsWith("L") &&
                classDef.type.endsWith(";") &&
                classDef.methods.any { it.name == "writeToParcel" }
            ) {
                brandspaceLinkClass = classDef.type.substring(1, classDef.type.length - 1).replace('/', '.')
            }
            if (serpBeduinV2WidgetClass == null &&
                classDef.sourceFile == SERP_BEDUIN_V2_WIDGET_SOURCE_FILE &&
                '$' !in classDef.type &&
                classDef.type.startsWith("L") &&
                classDef.type.endsWith(";") &&
                classDef.interfaces.any { it.toString() == SERP_ELEMENT }
            ) {
                serpBeduinV2WidgetClass = classDef.type.substring(1, classDef.type.length - 1).replace('/', '.')
            }
            val converterMethod = classDef.methods.singleOrNull { method ->
                method.isCarouselGalleryConverter()
            } ?: return@classDefForEach
            val teaserParameterIndexes = converterMethod.galleryTeaserParameterIndexes()
            if (teaserParameterIndexes.isEmpty()) return@classDefForEach

            mutableClassDefBy(classDef).methods
                .single { method -> method.name == converterMethod.name && method.parameterTypes == converterMethod.parameterTypes }
                .addInstructions(
                    0,
                    nullParametersInstructions(teaserParameterIndexes),
                )
            galleryTeaserConvertersPatched++
        }
        if (galleryTeaserConvertersPatched == 0) {
            throw PatchException(
                "Remove ads: no gallery Beduin teaser converter found — the converter " +
                    "signature changed, update isCarouselGalleryConverter() for this version.",
            )
        }

        // Commercial banner loader: emit an Rx error instead of loading a banner.
        val commercialBannerLoaderMethod = CommercialBannerLoaderErrorFingerprint.method
        val rxErrorFactory = commercialBannerLoaderMethod.instructionsOrNull
            ?.firstNotNullOfOrNull { instruction ->
                if (instruction.opcode !in setOf(Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE)) {
                    return@firstNotNullOfOrNull null
                }

                instruction.methodReferenceOrNull()
                    ?.takeIf { it.isRxThrowableObservableFactory(commercialBannerLoaderMethod.returnType) }
            }
            ?: throw PatchException(
                "Remove ads: commercial banner loader matched but its Rx error factory " +
                    "was not found — update CommercialBannerLoaderErrorFingerprint for this version.",
            )
        commercialBannerLoaderMethod.addInstructions(
            0,
            """
                new-instance v0, Ljava/lang/RuntimeException;
                const-string v1, "Avito ads disabled"
                invoke-direct {v0, v1}, Ljava/lang/RuntimeException;-><init>(Ljava/lang/String;)V
                invoke-static {v0}, ${rxErrorFactory.definingClass}->${rxErrorFactory.name}(Ljava/lang/Throwable;)${rxErrorFactory.returnType}
                move-result-object v0
                return-object v0
            """,
        )

        // Beduin v2 feeds (the newer search results screen) keep ad banner slots
        // that render a "Реклама скрыта" stub once ads are gone, and embed promo
        // banners (legacy SERP banners like actionPromoBanner, server-driven
        // beduinV2ContentWidget cards); drop them from every Beduin lazy list
        // before display.
        BeduinLazyAdapterSubmitListFingerprint.method.addInstructions(
            0,
            """
                invoke-static/range {p1 .. p1}, Lapp/avito/morphe/AdCleanup;->withoutBeduinAdBanners(Ljava/util/List;)Ljava/util/List;
                move-result-object p1
            """,
        )

        // Legacy SERP: drop promo banner elements (action promo, info, discount,
        // USP, brandspace, hero banners) before they are converted to adapter rows.
        SerpElementsConverterFingerprint.method.addInstructions(
            0,
            """
                invoke-static/range {p1 .. p1}, Lapp/avito/morphe/AdCleanup;->withoutSerpBanners(Ljava/util/List;)Ljava/util/List;
                move-result-object p1
            """,
        )

        // My listings uses the personal-banner feature rather than either SERP
        // converter. Filter both its stateless Beduin and direct Beduin items
        // before visibility tracking, adapter submission and post-submit work.
        UserAdvertsItemsCollectorFingerprint.method.addInstructions(
            0,
            """
                check-cast p1, Ljava/util/List;
                invoke-static/range {p1 .. p1}, Lapp/avito/morphe/AdCleanup;->withoutUserAdvertsBanners(Ljava/util/List;)Ljava/util/List;
                move-result-object p1
            """,
        )

        // Offer pages: AdvertDetails.salesBanner (and its flexible-image variant)
        // carries sponsored promos such as "Кешбэк от Альфа-Банка … Крутить
        // барабан", labelled "Реклама". Both getters are nullable and the offer
        // page skips the block on null, so return null before every return.
        val advertDetails = mutableClassDefByOrNull(ADVERT_DETAILS)
            ?: throw PatchException("Remove ads: AdvertDetails not found")
        listOf("getSalesBanner", "getSalesBannerWithFlexibleImage").forEach { getterName ->
            val getter = advertDetails.methods.firstOrNull { method ->
                method.name == getterName &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType.startsWith("L") &&
                    method.implementation != null
            } ?: throw PatchException("Remove ads: AdvertDetails.$getterName not found")
            val returns = getter.instructionsOrNull?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) {
                        index to (instruction as OneRegisterInstruction).registerA
                    } else {
                        null
                    }
                }
                .reversed()
            if (returns.isEmpty()) throw PatchException("Remove ads: AdvertDetails.$getterName has no object return")
            returns.forEach { (index, register) ->
                getter.addInstructions(index, "const/16 v$register, 0x0")
            }
        }

        // Beduin v2 offer cards: strip commercial/promo ad banners
        // (AdvUniversalItemBanner, InternalAdvCreditBanner, VacancyGigsBanner, ...)
        // before Beduin renders them. BeduinOfferFilter is idempotent and O(1)-cached
        // if UI tweaks also hooks AdvertDetailsScenario.getBeduin().
        val beduinFilterClass = mutableClassDefByOrNull(BEDUIN_OFFER_FILTER_CLASS)
            ?: throw PatchException("Remove ads: $BEDUIN_OFFER_FILTER_CLASS not found")
        val removeAdsFlag = beduinFilterClass.methods.firstOrNull {
            it.name == "isRemoveAdsPatched" && it.parameterTypes.isEmpty()
        } ?: throw PatchException("Remove ads: $BEDUIN_OFFER_FILTER_CLASS->isRemoveAdsPatched() not found")
        removeAdsFlag.addInstructions(
            0,
            """
                const/4 v0, 0x1
                return v0
            """,
        )
        val scenarioGetBeduin = mutableClassDefByOrNull(ADVERT_DETAILS_SCENARIO)
            ?.methods
            ?.firstOrNull {
                it.name == "getBeduin" &&
                    it.parameterTypes.isEmpty() &&
                    it.returnType == BEDUIN_V2 &&
                    it.implementation != null
            }
            ?: throw PatchException("Remove ads: AdvertDetailsScenario.getBeduin() not found")
        val beduinReturns = scenarioGetBeduin.instructionsOrNull
            ?.toList().orEmpty()
            .mapIndexedNotNull { index, instruction ->
                if (instruction.opcode == Opcode.RETURN_OBJECT) {
                    index to (instruction as OneRegisterInstruction).registerA
                } else {
                    null
                }
            }
            .reversed()
        if (beduinReturns.isEmpty()) {
            throw PatchException("Remove ads: AdvertDetailsScenario.getBeduin() has no object return")
        }
        beduinReturns.forEach { (returnIndex, register) ->
            scenarioGetBeduin.addInstructions(
                returnIndex,
                """
                    invoke-static/range { v$register .. v$register }, $BEDUIN_OFFER_FILTER_CLASS->filter(Ljava/lang/Object;)Ljava/lang/Object;
                    move-result-object v$register
                    check-cast v$register, $BEDUIN_V2
                """,
            )
        }

        // Search suggestions (/api/20/suggest): strip promotional / ad rows
        // (BannerSuggestItem, BrandspaceLink targets, and text suggestions tagged
        // with suggest_ad_id or promo/custom_deeplink metadata) before the MVI
        // reducer maps them into SearchSuggestFragment's RecyclerView.
        if (brandspaceLinkClass != null) {
            val adCleanup = mutableClassDefByOrNull(AD_CLEANUP_CLASS)
            val brandspaceMethod = adCleanup?.methods?.firstOrNull {
                it.name == "brandspaceLinkClassName" && it.parameterTypes.isEmpty()
            } ?: throw PatchException("Remove ads: $AD_CLEANUP_CLASS->brandspaceLinkClassName() not found")
            val escaped = brandspaceLinkClass!!.replace("\\", "\\\\").replace("\"", "\\\"")
            brandspaceMethod.addInstructions(
                0,
                """
                    const-string v0, "$escaped"
                    return-object v0
                """,
            )
        }
        if (serpBeduinV2WidgetClass != null) {
            val adCleanup = mutableClassDefByOrNull(AD_CLEANUP_CLASS)
            val widgetMethod = adCleanup?.methods?.firstOrNull {
                it.name == "serpBeduinV2WidgetClassName" && it.parameterTypes.isEmpty()
            } ?: throw PatchException("Remove ads: $AD_CLEANUP_CLASS->serpBeduinV2WidgetClassName() not found")
            val escaped = serpBeduinV2WidgetClass!!.replace("\\", "\\\\").replace("\"", "\\\"")
            widgetMethod.addInstructions(
                0,
                """
                    const-string v0, "$escaped"
                    return-object v0
                """,
            )
        }
        val suggestResultGetter = SuggestResponseResultFingerprint.method
        val suggestReturns = suggestResultGetter.instructionsOrNull?.toList().orEmpty()
            .mapIndexedNotNull { index, instruction ->
                if (instruction.opcode == Opcode.RETURN_OBJECT) {
                    index to (instruction as OneRegisterInstruction).registerA
                } else {
                    null
                }
            }
            .reversed()
        if (suggestReturns.isEmpty()) {
            throw PatchException("Remove ads: SuggestResponse.getResult has no object return")
        }
        suggestReturns.forEach { (index, register) ->
            suggestResultGetter.replaceInstruction(
                index,
                "invoke-static/range {v$register .. v$register}, $AD_CLEANUP_CLASS->withoutSearchSuggestAds(Ljava/util/List;)Ljava/util/List;",
            )
            suggestResultGetter.addInstructions(
                index + 1,
                """
                    move-result-object v$register
                    return-object v$register
                """,
            )
        }

        println(
            "Remove ads: patched 8 banner/suggest surface(s), $galleryTeaserConvertersPatched gallery Beduin teaser " +
                "converter(s), the offer-page sales banners and Beduin v2 offer-card ads (all required).",
        )
    }
}
