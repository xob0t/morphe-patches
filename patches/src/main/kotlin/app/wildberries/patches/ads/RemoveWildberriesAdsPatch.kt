package app.wildberries.patches.ads

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructionsOrNull
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.bytecodePatch
import app.shared.fieldReferenceOrNull
import app.wildberries.patches.shared.Constants.COMPATIBILITY_WILDBERRIES
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private val nullableBannerWrapperGetters = setOf(
    "getMainBanners",
    "getMarketingBannersCarousel",
    "getSecondaryBannersCarousel",
    "getTvBannersCarousel",
)

private val listBannerWrapperGetters = setOf(
    "getGridBanners",
    "getOutBanners",
)

private val mainBannerListGetters = setOf(
    // `getMainBannersCarousel` is the pre-7.6.8001 name for the main hero slider;
    // 7.6.8001 renamed/split it into the `getTopSlider*` family. Both are kept so
    // the top banners are emptied across old and new builds.
    "getMainBannersCarousel",
    "getTopSlider",
    "getTopSliderNF",
    "getTopSliderVF",
    "getMarketingCarousel",
    "getSecondaryBannersCarousel",
    "getTvBanners",
    "getSecondSmallBannersCarousel",
    "getPromoInCatalogMenu",
    "getSearchBannersNewFormat",
    "getThanksForOrder",
    "getTvBannersCarousel",
    "getOutBanners",
    "getTvBannersCarouselNewFormat",
    "getOutBannersNewFormat",
)

private val bannerRenderMethods = setOf(
    "BannersCarousel",
    "MainPageBannersCarousel",
    "GridBanners",
    "MainPageGridBanners",
)

private fun Method.hasImplementation() = implementation != null

private fun Method.isListReturnMethod(name: String) = this.name == name &&
    returnType == "Ljava/util/List;" &&
    hasImplementation()

private fun Method.isArrayListReturnMethod(name: String) = this.name == name &&
    returnType == "Ljava/util/ArrayList;" &&
    hasImplementation()

private fun Method.isBooleanMethod(name: String) = this.name == name &&
    returnType == "Z" &&
    hasImplementation()

private fun Method.isVoidMethod(name: String) = this.name == name &&
    returnType == "V" &&
    hasImplementation()

// A Kotlin `suspend` function lowers to a trailing `Continuation` param. R8 on
// 7.7.2001 specializes many of these to the concrete `ContinuationImpl` subtype,
// so an exact match on `Lkotlin/coroutines/Continuation;` silently misses them
// (this alone dropped lottery `handleTicketCommand`/`emitDelegateEvent` and raffle
// `observe`/`invalidate`). Accept either the interface or the specialized subtype.
private fun Method.hasContinuationTail() = parameterTypes.lastOrNull()?.toString().let {
    it == "Lkotlin/coroutines/Continuation;" ||
        it == "Lkotlin/coroutines/jvm/internal/ContinuationImpl;"
}

// Wildberries 7.8.7000 started letting R8 rename methods (and fields) while keeping
// class names, so `toDomainBanners` became `e`, `PersonalPageBanners` became `b`, and
// so on. Every target below is therefore matched by its original name (older builds)
// OR by a signature that is unique within its already-identified class.

private const val COMPOSER = "Landroidx/compose/runtime/Composer;"
private const val MUTABLE_STATE = "Landroidx/compose/runtime/MutableState;"

private const val KOTLIN_UNIT = "Lkotlin/Unit;"
private const val FLOW_KT = "Lkotlinx/coroutines/flow/FlowKt;"
private const val FLOW = "Lkotlinx/coroutines/flow/Flow;"
private const val EMPTY_FLOW = "Lkotlinx/coroutines/flow/EmptyFlow;"
private const val LOTTERY_DATA = "Lru/wildberries/productcard/domain/model/LotteryData;"
private const val WB_BRANDS_DELEGATE_SUPER =
    "Lru/wildberries/wbbrands/impl/presentation/wbbrands/viewmodel/delegate/Delegate;"

private fun Method.params() = parameterTypes.map { it.toString() }

private fun Method.isStatic() = AccessFlags.STATIC.isSet(accessFlags)

private fun Method.isComposableVoid() = returnType == "V" &&
    COMPOSER in params() &&
    hasImplementation()

/**
 * Original Kotlin name of a `suspend` method. R8 renames the method itself, but its
 * state-machine continuation keeps the source name (`Outer$isBigLotteryAvailable$1`)
 * and the method body type-checks / instantiates exactly that class.
 */
private fun Method.suspendSourceName(): String? {
    val prefix = definingClass.removeSuffix(";") + "$"
    instructionsOrNull?.forEach { instruction ->
        if (instruction.opcode != Opcode.INSTANCE_OF && instruction.opcode != Opcode.NEW_INSTANCE) {
            return@forEach
        }
        val type = ((instruction as? ReferenceInstruction)?.reference as? TypeReference)?.type
            ?: return@forEach
        if (type.startsWith(prefix) && type.endsWith("\$1;")) {
            val name = type.substring(prefix.length, type.length - "\$1;".length)
            if (name.isNotEmpty() && '$' !in name) return name
        }
    }
    return null
}

private fun Method.isSuspendMethod(name: String) = returnType == "Ljava/lang/Object;" &&
    hasContinuationTail() &&
    hasImplementation() &&
    (this.name == name || suspendSourceName() == name)

private fun Method.isSuspendUnitMethod(name: String) = isSuspendMethod(name)

private fun Method.isSuspendObjectMethod(name: String) = isSuspendMethod(name)

/**
 * Matches every `ru.wildberries.*` method named `isBigSaleSearchBarEnabled`
 * returning a boolean. Resolved via `matchAllOrNull` so the patcher locates the
 * handful of declaring classes directly, instead of us iterating (and materialising
 * a mutable proxy for) every Wildberries class — the latter exhausted the patcher
 * heap (see #6). `OrNull` keeps the patch resilient if a future build drops the
 * method (like it dropped `isVideoBannerInMainCarousel` on 7.6.8001).
 */
private object BigSaleSearchBarFingerprint : Fingerprint(
    returnType = "Z",
    parameters = emptyList(),
    custom = { method, classDef ->
        method.name == "isBigSaleSearchBarEnabled" &&
            method.implementation != null &&
            classDef.type.startsWith("Lru/wildberries/")
    },
)

private const val SELLER_RECOMMENDATIONS_VIEW_MODEL =
    "Lru/wildberries/productcard/ui/compose/recommendations/SellerRecommendationsViewModel;"

/**
 * Matches the product-card seller recommendations controller without relying on
 * its Kotlin file or method name. Wildberries 7.8.1002 renamed
 * `SellerRecommendationsBlockControllerKt.RecommendationsBlockController` to
 * `SellerRecommendationsControllerKt.SellerRecommendationsController` and
 * removed the leading display-state parameter. Both implementations are Compose
 * entry points ending in `(Composer, int)` and read state from the same view model.
 */
private object ProductSellerRecommendationsControllerFingerprint : Fingerprint(
    returnType = "V",
    custom = { method, classDef ->
        val parameters = method.parameterTypes.map { it.toString() }
        classDef.type.startsWith("Lru/wildberries/productcard/ui/compose/recommendations/") &&
            parameters.size > 2 &&
            parameters.takeLast(2) ==
            listOf("Landroidx/compose/runtime/Composer;", "I") &&
            SELLER_RECOMMENDATIONS_VIEW_MODEL !in parameters &&
            method.instructionsOrNull?.any { instruction ->
                instruction.fieldReferenceOrNull()?.definingClass == SELLER_RECOMMENDATIONS_VIEW_MODEL
            } == true
    },
)

// The main-page "big sale" promo search bar restyles the whole header in place of
// the normal search toolbar (red theme, the "находки из Китая" promo strip, the
// `bigSaleCounterButton`). On 7.6.8001 the gate was an `isBigSaleSearchBarEnabled()Z`
// getter (still covered by BigSaleSearchBarFingerprint above), but R8 on 7.7.2001
// inlined that getter to a direct field read, so the fingerprint matches nothing
// there. The version-stable root is `IsBigSaleSearchBarEnabledUseCase`, which feeds
// the `MainPageOptions.isBigSaleSearchBarEnabled` field via two paths: `invoke()Z`
// (synchronous — used by PromoSearchBarInteractor) and `observeIsEnabled()` (reactive
// — used by MainPageOptionsProvider, whose emitted value is computed by the combine
// lambda `…$observeIsEnabled$1`). Forcing both to false reverts the header to the
// app's own non-sale toolbar — MainPageComposeFragment selects the normal bar when
// the flag is false.
private fun String.isBigSaleSearchBarUseCaseClass() = startsWith("Lru/wildberries/mainpage/") &&
    endsWith("/IsBigSaleSearchBarEnabledUseCase;")

private fun String.isBigSaleSearchBarObserveLambdaClass() = startsWith("Lru/wildberries/mainpage/") &&
    contains("IsBigSaleSearchBarEnabledUseCase") &&
    endsWith("observeIsEnabled\$1;")

private fun String.isBannersUiWrapperClass() = startsWith("Lru/wildberries/mainpage/") &&
    endsWith("BannersUiWrapper;")

private fun String.isMainBannersModelClass() = startsWith("Lru/wildberries/banners/") &&
    endsWith("MainBanners;")

private fun String.isBannerMapperClass() = startsWith("Lru/wildberries/banners/") &&
    contains("/data/mapper/") &&
    endsWith("BannersMapperImpl;")

private fun String.isBannerDataSourceClass() = startsWith("Lru/wildberries/banners/") &&
    contains("/data/source/") &&
    endsWith("BannersDataSource;")

private fun String.isMainPageBannerRenderClass() = startsWith("Lru/wildberries/mainpage/") &&
    contains("/presentation/compose/") &&
    (endsWith("MainPageBannersCarouselKt;") || endsWith("MainPageGridBannersKt;"))

// The profile ("personal page") screen renders its own banner section, separate
// from the main-page banner path above. `PersonalPageBanners` is the whole
// section: when the user has real banners it shows them, otherwise it falls back
// to a hardcoded `banner_default_placeholder_*` promo ("There is everything you
// need"). Emptying the banner list therefore does NOT hide it — it pins the
// placeholder. Neutralising the section composable to `return-void` (before it
// opens its restart group) reproduces the app's own no-banners state: the caller's
// `BannersBlock` else-branch already renders nothing, so there is no layout gap.
private fun String.isPersonalPageBannerRenderClass() = startsWith("Lru/wildberries/personalpage/") &&
    contains("/presentation/compose/") &&
    endsWith("PersonalPageBannersKt;")

private fun String.isBigLotteryDelegateClass() = startsWith("Lru/wildberries/mainpage/") &&
    contains("/biglottery/") &&
    endsWith("BigLotteryDelegate;")

private fun String.isBigLotteryMapperClass() = startsWith("Lru/wildberries/mainpage/") &&
    contains("/biglottery/").not() &&
    endsWith("BigLotteryMapper;")

private fun String.isBigLotteryUseCaseClass() = startsWith("Lru/wildberries/tickets/") &&
    endsWith("BigLotteryUseCaseFacadeImpl;")

private fun String.isRandomTicketSpawnsUseCaseClass() = startsWith("Lru/wildberries/tickets/") &&
    endsWith("IsRandomTicketSpawnsEnabledUseCaseImpl;")

private fun String.isCartScreenStateClass() = startsWith("Lru/wildberries/cart/") &&
    endsWith("ProductCartUiState\$Screen;")

private fun String.isCartRecommendationsViewModelClass() = startsWith("Lru/wildberries/cart/") &&
    endsWith("RecommendationsViewModel;")

private fun String.isCartFirstStepRecommendationsViewModelClass() =
    this == "Lru/wildberries/cart/firststep/screen/uistate/RecommendationsViewModel;"

// 7.8.x A/B-tests a "merged seller widget" (`EnableMergeSellerWidgetFeatureToggle`).
// In the MERGED_* variants the seller name/rating card is rendered inside the
// seller recommendations block, and `SupplierAndBrandInCombinedBlockController`
// drops its own supplier block (`hasSupplierBlock` requires
// `!(isMergedBlockEnabled() && items is Visible)`) to avoid a duplicate. Hiding the
// recommendations controller would then hide the seller name too, so the merged
// variant is reported as disabled: the app falls back to its DEFAULT layout with the
// seller in the regular block. Absent before 7.8.x, so it is not a required target.
private fun String.isSellerRecommendationsDesignVariantClass() =
    startsWith("Lru/wildberries/productcard/") &&
        endsWith("/recommendations/SellerRecommendationsUiModel\$DesignVariant;")

private fun String.isProductRecommendationsGridClass() = startsWith("Lru/wildberries/productcard/") &&
    endsWith("/recommendations/grid/RecommendationsGridKt;")

private fun String.isRaffleRepositoryClass() = startsWith("Lru/wildberries/raffle/") &&
    endsWith("RaffleDataRepositoryImpl;")

private fun String.isRaffleSharedComposableClass() = startsWith("Lru/wildberries/raffle/") &&
    endsWith("RaffleSharedComposableImpl;")

private fun String.isRaffleItemComposableClass() = startsWith("Lru/wildberries/raffle/") &&
    endsWith("RaffleItemKt;")

// Product card and cart show clickable "✦ РОЗЫГРЫШ" / "✦ Giveaway" badges that open
// the promotional raffle sheet. Suppress both the data/feature gates and the Compose tag.
private fun String.isProductLotteryDataUseCaseClass() =
    this == "Lru/wildberries/productcard/domain/usecase/LotteryDataUseCase;"

private fun String.isProductLotteryTagClass() =
    this == "Lru/wildberries/productcard/ui/compose/price/items/LotteryTagKt;"

private fun String.isCartLotteryPromoUseCaseClass() =
    this == "Lru/wildberries/cart/firststep/screen/usecase/IsCartLotteryPromoAvailableUseCase;"

// WB Brands falls back to a full-width "wb brands / Authentic items" hero placeholder
// whenever its banner list is empty. `WbBrandsState.<init>` already supports a null
// `BannersState` (turning off `hasBanners` with zero whitespace gap); nulling it there
// and stopping `BannersDelegate.bind` from loading placeholders/banners activates the
// app's own no-banners layout.
private fun String.isWbBrandsStateClass() =
    this == "Lru/wildberries/wbbrands/impl/presentation/wbbrands/model/WbBrandsState;"

private fun String.isWbBrandsBannersDelegateClass() =
    this == "Lru/wildberries/wbbrands/impl/presentation/wbbrands/viewmodel/delegate/BannersDelegate;"

// WB Resale injects a full-tile animated "Sell with Resale" promo card into its 2-column
// product grid whenever `ResaleContentConstructorData.isResaleProductBannerEnable` is true.
// Forcing that constructor flag to false prevents the promo tile from being inserted while
// keeping every product tile's START/END grid alignment intact (no blank cell).
private fun String.isResaleContentConstructorDataClass() =
    this == "Lru/wildberries/bazar/resalecatalog/screen/ResaleContentConstructorData;"

// WB Travel renders three promo surfaces:
// 1. Floating `ButtonPromoEntryPoint` / `ImagePromoEntryPoint` overlays pinned over feeds.
// 2. Full-bleed top promo carousel (`HeaderSlideRepository` inside a 456dp `TravelMainHeaderKt`).
// 3. In-feed `AdCarouselKt` shelves.
// Emptying the slides keeps the dark themed header backdrop without promo text/dots, and
// shrinking `TravelMainHeaderKt`'s hardcoded 456dp height to 224dp keeps the TopAppBar +
// Search bar intact with no empty hero gap.
private fun String.isTravelMainScreenUiContentClass() =
    this == "Lru/wildberries/travel/main/home/presentation/ui/compose/TravelMainScreenUiContentKt;"

private fun String.isTravelMainHeaderClass() =
    this == "Lru/wildberries/travel/main/home/presentation/ui/compose/TravelMainHeaderKt;"

private fun String.isTravelHeaderSlidesClass() =
    this == "Lru/wildberries/travel/main/home/presentation/ui/compose/HeaderSlidesKt;"

private fun String.isTravelAdCarouselClass() =
    this == "Lru/wildberries/travel/main/home/presentation/ui/compose/AdCarouselKt;"

private fun String.isTravelHeaderSlideRepositoryClass() =
    this == "Lru/wildberries/travel/main/home/data/repository/HeaderSlideRepository;"

// Unified banner shared composables used across MainPage, PersonalPage, Search, Deliveries,
// Purchases, Checkout, BigSale, WbBrands, Travel, Eapteka, PromoCategories, etc.
private val sharedBannerComposableClasses = setOf(
    "Lru/wildberries/banners/impl/presentation/AdPlacementSharedComposableImpl;",
    "Lru/wildberries/banners/impl/presentation/BannersCarouselSharedComposableImpl;",
    "Lru/wildberries/banners/impl/presentation/GridBannersSharedComposableImpl;",
    "Lru/wildberries/banners/impl/presentation/SliderBannerSharedComposableImpl;",
    "Lru/wildberries/banners/impl/presentation/compose/searchcontext/SearchContextBannerSharedComposableImpl;",
    "Lru/wildberries/banners/impl/presentation/compose/snippetbanner/RecommendationBannerSharedComposableImpl;",
    "Lru/wildberries/banners/impl/presentation/compose/giftswidget/GiftsWidgetSharedComposableImpl;",
)

private fun String.isSharedBannerComposableClass() = this in sharedBannerComposableClasses

// Logged-in Profile raffle informer composable (targets only the raffle block, leaving
// sibling daily cashback reward branches on older builds untouched).
private fun String.isProfileRaffleBlockClass() =
    this == "Lru/wildberries/personalpage/profile/presentation/compose/RaffleBlockComposeKt;"

// Native Wildberries Ads SDK (`ads-media.wildberries.ru`) ad loader view model.
private fun String.isWbAdsViewModelClass() =
    this == "Lru/wildberries/ads/WbAds\$AdViewModel;"

private fun Method.parameterRegisterIndex(paramIndex: Int): Int {
    var reg = if (isStatic()) 0 else 1
    for (i in 0 until paramIndex) {
        val type = parameterTypes[i].toString()
        reg += if (type == "J" || type == "D") 2 else 1
    }
    return reg
}

private const val TRAVEL_HEADER_ORIGINAL_HEIGHT_BITS = 0x43e40000 // 456.0f
private const val TRAVEL_HEADER_COMPACT_HEIGHT_HEX = "0x43600000" // 224.0f

@Suppress("unused")
val removeWildberriesAdsPatch = bytecodePatch(
    name = "Remove Wildberries ads",
    description = "Removes Wildberries banners, WB Brands/Resale/Travel promos, raffle badges, promo headers, product recommendations, and lottery popups.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_WILDBERRIES)

    val hideRecommendationGrids by booleanOption(
        key = "hideRecommendationGrids",
        title = "Hide recommendation grids",
        description = "Removes recommendation grids from cart and product screens.",
        default = true,
    )

    execute {
        val shouldHideRecommendationGrids = hideRecommendationGrids != false

        // 7.8.7000+ lets R8 rename kotlin/kotlinx members too (`Unit.INSTANCE` -> `Unit.a`,
        // `FlowKt.emptyFlow()` -> `FlowKt.B()`), so resolve the stubs' references from the
        // app instead of hard-coding them. A stale name still assembles but throws
        // NoSuchFieldError/NoSuchMethodError at runtime. `EmptyFlow` itself is package-private,
        // so empty flows go through FlowKt's public accessor.
        val unitInstance by lazy {
            val field = classDefByOrNull(KOTLIN_UNIT)?.staticFields?.singleOrNull { it.type == KOTLIN_UNIT }
                ?: throw PatchException("Could not find the kotlin.Unit singleton field")
            "$KOTLIN_UNIT->${field.name}:$KOTLIN_UNIT"
        }
        val emptyFlowCall by lazy {
            val method = classDefByOrNull(FLOW_KT)?.methods?.singleOrNull { method ->
                method.isStatic() &&
                    AccessFlags.PUBLIC.isSet(method.accessFlags) &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == FLOW &&
                    method.instructionsOrNull?.any { instruction ->
                        instruction.opcode == Opcode.SGET_OBJECT &&
                            instruction.fieldReferenceOrNull()?.definingClass == EMPTY_FLOW
                    } == true
            } ?: throw PatchException("Could not find kotlinx.coroutines.flow.FlowKt.emptyFlow()")
            "$FLOW_KT->${method.name}()$FLOW"
        }
        val lotteryDataDisabledField by lazy {
            classDefByOrNull(LOTTERY_DATA)
                ?.staticFields
                ?.singleOrNull { it.type == LOTTERY_DATA }
                ?.let { "$LOTTERY_DATA->${it.name}:$LOTTERY_DATA" }
        }
        val mutableStateSetValue by lazy {
            val method = classDefByOrNull(MUTABLE_STATE)?.methods?.singleOrNull { method ->
                method.returnType == "V" &&
                    method.params() == listOf("Ljava/lang/Object;") &&
                    (method.name == "setValue" || !method.isStatic())
            } ?: throw PatchException("Could not find androidx.compose.runtime.MutableState.setValue(Object)")
            "$MUTABLE_STATE->${method.name}(Ljava/lang/Object;)V"
        }

        var patchedBannerWrapperNullableGetters = 0
        var patchedBannerWrapperListGetters = 0
        var patchedMainBannerListGetters = 0
        var patchedMainBannerStateMethods = 0
        var patchedBannerRenderMethods = 0
        var patchedProfileBannerRenderMethods = 0
        var patchedBannerDataMethods = 0
        var patchedBigSaleHeaderMethods = 0
        var patchedCartRecommendationMethods = 0
        var patchedProductSellerRecommendationMethods = 0
        var patchedSellerMergedBlockMethods = 0
        var patchedProductInfiniteRecommendationMethods = 0
        var patchedBigLotteryMethods = 0
        var patchedRaffleMethods = 0
        var patchedProductLotteryDataMethods = 0
        var patchedProductLotteryTagMethods = 0
        var patchedCartLotteryPromoMethods = 0
        var patchedWbBrandsStateMethods = 0
        var patchedWbBrandsBannersDelegateMethods = 0
        var patchedResaleBannerMethods = 0
        var patchedTravelFloatingPromoMethods = 0
        var patchedTravelAdCarouselMethods = 0
        var patchedTravelHeaderSlideRepoMethods = 0
        var patchedTravelHeaderSlidesMethods = 0
        var patchedTravelHeaderHeightMethods = 0
        var patchedSharedBannerMethods = 0
        var patchedProfileRaffleBlockMethods = 0
        var patchedWbAdsSdkMethods = 0

        var sawLotteryDataUseCase = false
        var sawLotteryTag = false
        var sawCartLotteryUseCase = false
        var sawWbBrandsState = false
        var sawWbBrandsBannersDelegate = false
        var sawResaleConstructorData = false
        var sawTravelMainUiContent = false
        var sawTravelAdCarousel = false
        var sawTravelHeaderSlideRepository = false
        var sawTravelHeaderSlides = false
        var sawTravelMainHeader = false
        var sawSharedBannerClasses = 0
        var sawProfileRaffleBlock = false
        var sawWbAdsViewModel = false

        classDefForEach { classDef ->
            val classType = classDef.type

            when {
                classType.isBigSaleSearchBarUseCaseClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        // `invoke()Z` up to 7.8.6001, renamed `a()Z` on 7.8.7000: the class's
                        // only instance no-arg boolean, which also feeds its state flow.
                        if ((method.name == "invoke" || !method.isStatic()) &&
                            method.returnType == "Z" &&
                            method.parameterTypes.isEmpty() &&
                            method.hasImplementation()
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    const/4 v0, 0x0
                                    return v0
                                """,
                            )
                            patchedBigSaleHeaderMethods++
                        }
                    }
                }

                classType.isBigSaleSearchBarObserveLambdaClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (method.name == "invokeSuspend" &&
                            method.returnType == "Ljava/lang/Object;" &&
                            method.hasImplementation()
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    sget-object v0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
                                    return-object v0
                                """,
                            )
                            patchedBigSaleHeaderMethods++
                        }
                    }
                }

                classType.isBannersUiWrapperClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        when {
                            method.name in nullableBannerWrapperGetters && method.hasImplementation() -> {
                                method.addInstructions(
                                    0,
                                    """
                                        const/4 v0, 0x0
                                        return-object v0
                                    """,
                                )
                                patchedBannerWrapperNullableGetters++
                            }

                            method.name in listBannerWrapperGetters && method.isListReturnMethod(method.name) -> {
                                method.addInstructions(
                                    0,
                                    """
                                        invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                                        move-result-object v0
                                        return-object v0
                                    """,
                                )
                                patchedBannerWrapperListGetters++
                            }
                        }
                    }
                }

                classType.isMainBannersModelClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        when {
                            method.name in mainBannerListGetters && method.isListReturnMethod(method.name) -> {
                                method.addInstructions(
                                    0,
                                    """
                                        invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                                        move-result-object v0
                                        return-object v0
                                    """,
                                )
                                patchedMainBannerListGetters++
                            }

                            method.name == "isNotEmpty" &&
                                method.returnType == "Z" &&
                                method.hasImplementation() -> {
                                method.addInstructions(
                                    0,
                                    """
                                        const/4 v0, 0x0
                                        return v0
                                    """,
                                )
                                patchedMainBannerStateMethods++
                            }

                            method.name == "isVideoBannerInMainCarousel" &&
                                method.returnType == "Z" &&
                                method.hasImplementation() -> {
                                method.addInstructions(
                                    0,
                                    """
                                        const/4 v0, 0x0
                                        return v0
                                    """,
                                )
                                patchedMainBannerStateMethods++
                            }
                        }
                    }
                }

                classType.isMainPageBannerRenderClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        // Every composable in these files is a banner carousel/grid entry
                        // point; match by shape because 7.8.7000 renamed them to `a`/`b`.
                        if (method.name in bannerRenderMethods && method.isVoidMethod(method.name) ||
                            method.isStatic() && method.isComposableVoid()
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    return-void
                                """,
                            )
                            patchedBannerRenderMethods++
                        }
                    }
                }

                classType.isPersonalPageBannerRenderClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        // `PersonalPageBanners(int, Composer)`, renamed `b` on 7.8.7000.
                        if (method.isVoidMethod("PersonalPageBanners") ||
                            method.isComposableVoid() && method.params() == listOf("I", COMPOSER)
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    return-void
                                """,
                            )
                            patchedProfileBannerRenderMethods++
                        }
                    }
                }

                classType.isBannerMapperClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        // `toDomainBanners` returned `List` up to 7.6.x but was tightened
                        // to `ArrayList` on 7.7.2001 — match either so the mapper isn't
                        // silently skipped after the return type narrows.
                        // 7.8.7000 renamed `toDomainBanners(List, long, BannerAppType)` to `e`.
                        val isToDomainBanners = method.name == "toDomainBanners" ||
                            method.params().let { params ->
                                params.size == 3 &&
                                    params[0] == "Ljava/util/List;" &&
                                    params[1] == "J" &&
                                    params[2].endsWith("/BannerAppType;")
                            }
                        if (!isToDomainBanners) return@forEach
                        if (method.isListReturnMethod(method.name)) {
                            method.addInstructions(
                                0,
                                """
                                    invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                                    move-result-object v0
                                    return-object v0
                                """,
                            )
                            patchedBannerDataMethods++
                        } else if (method.isArrayListReturnMethod(method.name)) {
                            method.addInstructions(
                                0,
                                """
                                    new-instance v0, Ljava/util/ArrayList;
                                    invoke-direct {v0}, Ljava/util/ArrayList;-><init>()V
                                    return-object v0
                                """,
                            )
                            patchedBannerDataMethods++
                        }
                    }
                }

                classType.isBannerDataSourceClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        // `getBannersByLocation(List, BannerLocationType, BannerAppType)`,
                        // renamed `b` on 7.8.7000.
                        if (method.isArrayListReturnMethod("getBannersByLocation") ||
                            method.isArrayListReturnMethod(method.name) &&
                            method.params().let { params ->
                                params.size == 3 &&
                                    params[0] == "Ljava/util/List;" &&
                                    params[1].endsWith("/BannerLocationType;") &&
                                    params[2].endsWith("/BannerAppType;")
                            }
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    new-instance v0, Ljava/util/ArrayList;
                                    invoke-direct {v0}, Ljava/util/ArrayList;-><init>()V
                                    return-object v0
                                """,
                            )
                            patchedBannerDataMethods++
                        }
                    }
                }

                classType.isCartScreenStateClass() -> if (shouldHideRecommendationGrids) {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (method.isBooleanMethod("getRecommendationsInEmptyCartEnabled")) {
                            method.addInstructions(
                                0,
                                """
                                    const/4 v0, 0x0
                                    return v0
                                """,
                            )
                            patchedCartRecommendationMethods++
                        }
                    }
                }

                classType.isCartRecommendationsViewModelClass() -> if (shouldHideRecommendationGrids) {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        when {
                            // Up to 7.6.x this was the synthetic `access$shouldRecommendationsBeVisible`;
                            // 7.7.2001 dropped the `access$` wrapper, exposing the direct
                            // `shouldRecommendationsBeVisible()Z`. Match either.
                            method.isBooleanMethod("access\$shouldRecommendationsBeVisible") ||
                                method.isBooleanMethod("shouldRecommendationsBeVisible") ||
                                // Renamed `Ab()Z` on 7.8.7000: the first-step cart view model's
                                // only instance no-arg boolean method.
                                classType.isCartFirstStepRecommendationsViewModelClass() &&
                                !method.isStatic() &&
                                method.parameterTypes.isEmpty() &&
                                method.isBooleanMethod(method.name) -> {
                                method.addInstructions(
                                    0,
                                    """
                                        const/4 v0, 0x0
                                        return v0
                                    """,
                                )
                                patchedCartRecommendationMethods++
                            }

                            // `loadMoreProducts()V` existed up to 7.6.x; on 7.7.2001 it was
                            // folded into `loadRecommendations(Z)V` (matched below via name+void).
                            method.isVoidMethod("loadMoreProducts") -> {
                                method.addInstructions(
                                    0,
                                    """
                                        return-void
                                    """,
                                )
                                patchedCartRecommendationMethods++
                            }

                            // `loadRecommendations(boolean)`, the only instance `(Z)V`;
                            // renamed `zb`/`yb` on 7.8.7000.
                            method.isVoidMethod("loadRecommendations") ||
                                !method.isStatic() &&
                                method.params() == listOf("Z") &&
                                method.isVoidMethod(method.name) -> {
                                method.addInstructions(
                                    0,
                                    """
                                        return-void
                                    """,
                                )
                                patchedCartRecommendationMethods++
                            }
                        }
                    }
                }

                classType.isSellerRecommendationsDesignVariantClass() -> if (shouldHideRecommendationGrids) {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        // Renamed `a()Z` on 7.8.7000: the enum's only instance no-arg boolean.
                        if (method.isBooleanMethod("isMergedBlockEnabled") ||
                            !method.isStatic() &&
                            method.parameterTypes.isEmpty() &&
                            method.isBooleanMethod(method.name)
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    const/4 v0, 0x0
                                    return v0
                                """,
                            )
                            patchedSellerMergedBlockMethods++
                        }
                    }
                }

                classType.isProductRecommendationsGridClass() -> if (shouldHideRecommendationGrids) {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            // `recommendationsGrid-…` up to 7.8.6001, `a` from 7.8.7000.
                            method.returnType == "V" &&
                            method.parameterTypes.firstOrNull()?.toString() ==
                            "Landroidx/compose/foundation/lazy/grid/LazyGridScope;" &&
                            method.hasImplementation()
                        ) {
                            // The grid also emits the list's trailing `bottomSpacer`, which
                            // keeps the last block (the seller card) clear of the sticky
                            // Buy Now / Add to Cart bar. A plain `return-void` dropped the
                            // spacer and left the seller name hidden under that bar. Nulling
                            // the grid state right after it is read takes the app's own
                            // "no recommendations" branch, which still emits the spacer.
                            val instructions = method.instructionsOrNull?.toList().orEmpty()
                            val gridStateReadIndex = instructions.indexOfFirst { instruction ->
                                instruction.opcode == Opcode.IGET_OBJECT &&
                                    instruction.fieldReferenceOrNull()?.let { field ->
                                        // Renamed `c` on 7.8.7000; its declaring class and type are stable.
                                        field.name == "recommendationsGridUiState" ||
                                            field.definingClass.endsWith("/ProductCardRecommendationsUiState;") &&
                                            field.type.endsWith("/ProductsGridUiState;")
                                    } == true
                            }
                            if (gridStateReadIndex >= 0) {
                                val gridStateRegister =
                                    (instructions[gridStateReadIndex] as TwoRegisterInstruction).registerA
                                method.addInstructions(
                                    gridStateReadIndex + 1,
                                    "const/16 v$gridStateRegister, 0x0",
                                )
                                patchedProductInfiniteRecommendationMethods++
                            }
                        }
                    }
                }

                classType.isBigLotteryMapperClass() -> {
                    // NOTE: on 7.7.2001 R8 reduced BigLotteryMapper to an empty singleton
                    // and inlined `map()` into BigLotteryDelegate, so this matches 0 there
                    // (kept for 7.6.x). The lottery popup stays suppressed via the delegate
                    // suspend methods + isBigLotteryAvailable gate below — do not chase it.
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (method.isListReturnMethod("map") ||
                            method.isListReturnMethod(method.name) &&
                            method.params().singleOrNull()?.endsWith("/BigLotteryState;") == true
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                                    move-result-object v0
                                    return-object v0
                                """,
                            )
                            patchedBigLotteryMethods++
                        }
                    }
                }

                classType.isBigLotteryDelegateClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            method.isSuspendUnitMethod("onCommand") ||
                            method.isSuspendUnitMethod("handleTicketCommand") ||
                            method.isSuspendUnitMethod("access\$emitDelegateEvent")
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    sget-object v0, $unitInstance
                                    return-object v0
                                """,
                            )
                            patchedBigLotteryMethods++
                        }
                    }
                }

                classType.isBigLotteryUseCaseClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        when {
                            method.isSuspendMethod("isBigLotteryAvailable") -> {
                                method.addInstructions(
                                    0,
                                    """
                                        sget-object v0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
                                        return-object v0
                                    """,
                                )
                                patchedBigLotteryMethods++
                            }

                            // 7.6.x exposed a synthetic `access$isBigLotteryEnabled`;
                            // 7.7.2001 dropped the `access$` wrapper for the direct
                            // instance method `isBigLotteryEnabled(User)Z`. Match either.
                            (
                                method.name == "access\$isBigLotteryEnabled" ||
                                    method.name == "isBigLotteryEnabled" ||
                                    // Renamed `d(User)Z` on 7.8.7000.
                                    !method.isStatic() &&
                                    method.params() == listOf("Lru/wildberries/domain/user/User;")
                                ) &&
                                method.returnType == "Z" &&
                                method.hasImplementation() -> {
                                method.addInstructions(
                                    0,
                                    """
                                        const/4 v0, 0x0
                                        return v0
                                    """,
                                )
                                patchedBigLotteryMethods++
                            }
                        }
                    }
                }

                classType.isRandomTicketSpawnsUseCaseClass() -> {
                    // NOTE: on 7.7.2001 R8 inlined `invoke(Z)Z` into its call sites and
                    // stripped the interface, so this matches 0 there (kept for 7.6.x).
                    // Random-ticket spawns ride the same lottery gates above — do not chase it.
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            method.name == "invoke" &&
                            method.returnType == "Z" &&
                            method.parameterTypes.singleOrNull()?.toString() == "Z" &&
                            method.hasImplementation()
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    const/4 v0, 0x0
                                    return v0
                                """,
                            )
                            patchedBigLotteryMethods++
                        }
                    }
                }

                classType.isRaffleRepositoryClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        when {
                            method.isSuspendObjectMethod("observe") -> {
                                method.addInstructions(
                                    0,
                                    """
                                        invoke-static {}, $emptyFlowCall
                                        move-result-object v0
                                        return-object v0
                                    """,
                                )
                                patchedRaffleMethods++
                            }

                            method.isSuspendUnitMethod("invalidate") ||
                                method.isSuspendUnitMethod("invalidateSafe") -> {
                                method.addInstructions(
                                    0,
                                    """
                                        sget-object v0, $unitInstance
                                        return-object v0
                                    """,
                                )
                                patchedRaffleMethods++
                            }
                        }
                    }
                }

                classType.isRaffleSharedComposableClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (method.isVoidMethod("Content") ||
                            method.isComposableVoid() &&
                            method.params().firstOrNull()?.endsWith("/RaffleSharedComposable\$Args;") == true
                        ) {
                            method.addInstructions(0, "return-void")
                            patchedRaffleMethods++
                        }
                    }
                }

                classType.isRaffleItemComposableClass() -> {
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            method.isVoidMethod("RaffleItem") ||
                            method.isVoidMethod("DefaultRaffleItem") ||
                            // Both renamed `a`/`b` on 7.8.7000; both take the banner model first.
                            method.isStatic() &&
                            method.isComposableVoid() &&
                            method.params().firstOrNull()?.endsWith("/RaffleBannerUiModel;") == true
                        ) {
                            method.addInstructions(0, "return-void")
                            patchedRaffleMethods++
                        }
                    }
                }

                classType.isProductLotteryDataUseCaseClass() -> {
                    sawLotteryDataUseCase = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        when {
                            method.isSuspendMethod("isLotteryEnabled") ||
                                method.returnType == "Ljava/lang/Object;" &&
                                method.hasContinuationTail() &&
                                method.hasImplementation() &&
                                method.params().firstOrNull() == "Ljava/lang/Long;" -> {
                                method.addInstructions(
                                    0,
                                    """
                                        sget-object v0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
                                        return-object v0
                                    """,
                                )
                                patchedProductLotteryDataMethods++
                            }

                            method.isSuspendObjectMethod("invoke") ||
                                method.isSuspendObjectMethod("getLotteryData") ||
                                method.returnType == "Ljava/lang/Object;" &&
                                method.hasContinuationTail() &&
                                method.hasImplementation() &&
                                method.params().firstOrNull()?.endsWith("/ProductDomain;") == true -> {
                                // Callers dereference `LotteryData.isVisible` directly, so return the
                                // non-null `LotteryData.disabled` singleton rather than `null`. If the
                                // singleton field cannot be resolved, leave this method intact and let
                                // `isLotteryEnabled` (patched to FALSE above) take the disabled branch.
                                val disabledField = lotteryDataDisabledField
                                if (disabledField != null) {
                                    method.addInstructions(
                                        0,
                                        """
                                            sget-object v0, $disabledField
                                            return-object v0
                                        """,
                                    )
                                    patchedProductLotteryDataMethods++
                                }
                            }
                        }
                    }
                }

                classType.isProductLotteryTagClass() -> {
                    sawLotteryTag = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (method.isStatic() && method.isComposableVoid()) {
                            method.addInstructions(0, "return-void")
                            patchedProductLotteryTagMethods++
                        }
                    }
                }

                classType.isCartLotteryPromoUseCaseClass() -> {
                    sawCartLotteryUseCase = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            method.isSuspendMethod("isFeatureEnabled") ||
                            method.isSuspendMethod("invoke") ||
                            method.returnType == "Ljava/lang/Object;" &&
                            method.hasContinuationTail() &&
                            method.hasImplementation() &&
                            (
                                method.params().size == 1 ||
                                    method.params().firstOrNull() == "Ljava/lang/Long;"
                                )
                        ) {
                            method.addInstructions(
                                0,
                                """
                                    sget-object v0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
                                    return-object v0
                                """,
                            )
                            patchedCartLotteryPromoMethods++
                        }
                    }
                }

                classType.isWbBrandsStateClass() -> {
                    // 7.8+ uses a 3-param `(State, Boolean, BannersState?)` constructor where a
                    // null `BannersState` activates the no-banners layout. Older 7.7.x builds use
                    // a non-null 2-param `(State, BannersState)` sealed class (`Disabled`/`Enabled`)
                    // that dereferences `bannersState` immediately, so exempt only that legacy
                    // 2-param signature from validation while still catching future 3-param drift.
                    val hasLegacyTwoParamCtor = classDef.methods.any { method ->
                        method.name == "<init>" &&
                            method.params().let { params ->
                                params.size == 2 && params[1].endsWith("/BannersState;")
                            }
                    }
                    if (!hasLegacyTwoParamCtor) {
                        sawWbBrandsState = true
                    }
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            method.name == "<init>" &&
                            method.hasImplementation() &&
                            method.params().let { params ->
                                params.size == 3 && params[2].endsWith("/BannersState;")
                            }
                        ) {
                            method.addInstructions(0, "const/16 p3, 0x0")
                            patchedWbBrandsStateMethods++
                        }
                    }
                }

                classType.isWbBrandsBannersDelegateClass() -> {
                    sawWbBrandsBannersDelegate = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            !method.isStatic() &&
                            method.returnType == "V" &&
                            method.hasImplementation() &&
                            (
                                method.name == "bind" ||
                                    method.params().let { params ->
                                        // 7.9.5001 moved WbBrandsState from the second argument
                                        // to the third. Match the same three types in either order.
                                        params.size == 3 && params.any { it.isWbBrandsStateClass() } &&
                                            "Lkotlinx/coroutines/CoroutineScope;" in params &&
                                            "Lkotlin/jvm/functions/Function1;" in params
                                    }
                                )
                        ) {
                            // Preserve `super.bind(...)` so `Delegate.requireContext()` stays
                            // initialized if `WBBrandsDelegateFacade` later dispatches commands
                            // (e.g., on menu error or tablet-mode change), then return before
                            // launching placeholder/banner coroutines.
                            val instructions = method.instructionsOrNull?.toList().orEmpty()
                            val superBindIndex = instructions.indexOfFirst { instruction ->
                                (instruction.opcode == Opcode.INVOKE_SUPER ||
                                    instruction.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                                    ((instruction as? ReferenceInstruction)?.reference as? MethodReference)
                                        ?.definingClass == WB_BRANDS_DELEGATE_SUPER
                            }
                            if (superBindIndex >= 0) {
                                method.addInstructions(superBindIndex + 1, "return-void")
                                patchedWbBrandsBannersDelegateMethods++
                            }
                        }
                    }
                }

                classType.isResaleContentConstructorDataClass() -> {
                    sawResaleConstructorData = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            method.name == "<init>" &&
                            method.hasImplementation() &&
                            method.params() == listOf("Z", "Z")
                        ) {
                            method.addInstructions(0, "const/16 p1, 0x0")
                            patchedResaleBannerMethods++
                        }
                    }
                }

                classType.isTravelMainScreenUiContentClass() -> {
                    sawTravelMainUiContent = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        val params = method.params()
                        if (
                            method.isStatic() &&
                            method.isComposableVoid() &&
                            params.firstOrNull() == "Ljava/lang/String;" &&
                            params.any {
                                it.endsWith("/PromoInfo;") || it.endsWith("/PromoProperties;")
                            }
                        ) {
                            method.addInstructions(0, "return-void")
                            patchedTravelFloatingPromoMethods++
                        }
                    }
                }

                classType.isTravelAdCarouselClass() -> {
                    sawTravelAdCarousel = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            method.isStatic() &&
                            method.isComposableVoid() &&
                            method.params().firstOrNull()?.endsWith("/AdCarouselV1Shelf;") == true
                        ) {
                            method.addInstructions(0, "return-void")
                            patchedTravelAdCarouselMethods++
                        }
                    }
                }

                classType.isTravelHeaderSlideRepositoryClass() -> {
                    sawTravelHeaderSlideRepository = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (
                            method.hasImplementation() &&
                            method.hasContinuationTail() &&
                            (
                                method.returnType == "Ljava/lang/Object;" ||
                                    method.returnType == "Ljava/io/Serializable;"
                                ) &&
                            (
                                method.name == "getHeaderSlides" ||
                                    method.suspendSourceName() == "getHeaderSlides" ||
                                    method.params().size == 1
                                )
                        ) {
                            // `ArrayList` satisfies both `Object` and `Serializable` (R8 narrows
                            // the suspend return type to `Serializable` on 7.9.x).
                            method.addInstructions(
                                0,
                                """
                                    new-instance v0, Ljava/util/ArrayList;
                                    invoke-direct {v0}, Ljava/util/ArrayList;-><init>()V
                                    return-object v0
                                """,
                            )
                            patchedTravelHeaderSlideRepoMethods++
                        }
                    }
                }

                classType.isTravelHeaderSlidesClass() -> {
                    sawTravelHeaderSlides = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        val params = method.params()
                        if (
                            method.isStatic() &&
                            method.isComposableVoid() &&
                            params.firstOrNull() == "Ljava/util/List;"
                        ) {
                            // Live header promo slides arrive via `Layout` as well as `HeaderSlideRepository`.
                            // Replacing `list` (`p0`) with an empty list keeps `HeaderSlides`'s themed
                            // backdrop box while rendering zero promo slides and zero pager dots.
                            method.addInstructions(
                                0,
                                """
                                    invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                                    move-result-object p0
                                """,
                            )
                            patchedTravelHeaderSlidesMethods++
                        }
                    }
                }

                classType.isTravelMainHeaderClass() -> {
                    sawTravelMainHeader = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (method.isStatic() && method.isComposableVoid()) {
                            val instructions = method.instructionsOrNull?.toList().orEmpty()
                            val hasTravelHeaderTag = instructions.any { instruction ->
                                (instruction.opcode == Opcode.CONST_STRING ||
                                    instruction.opcode == Opcode.CONST_STRING_JUMBO) &&
                                    ((instruction as? ReferenceInstruction)?.reference as? StringReference)
                                        ?.string == "travelMainHeader"
                            }
                            if (!hasTravelHeaderTag) return@forEach
                            val heightIndex = instructions.indexOfFirst { instruction ->
                                instruction is NarrowLiteralInstruction &&
                                    instruction is OneRegisterInstruction &&
                                    instruction.narrowLiteral == TRAVEL_HEADER_ORIGINAL_HEIGHT_BITS
                            }
                            if (heightIndex >= 0) {
                                val register =
                                    (instructions[heightIndex] as OneRegisterInstruction).registerA
                                method.replaceInstruction(
                                    heightIndex,
                                    "const v$register, $TRAVEL_HEADER_COMPACT_HEIGHT_HEX",
                                )
                                patchedTravelHeaderHeightMethods++
                            }
                        }
                    }
                }

                classType.isSharedBannerComposableClass() -> {
                    sawSharedBannerClasses++
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        val params = method.params()
                        if (
                            !method.isStatic() &&
                            method.isComposableVoid() &&
                            params.size == 3 &&
                            params[0].endsWith("SharedComposable\$Args;")
                        ) {
                            method.addInstructions(0, "return-void")
                            patchedSharedBannerMethods++
                        }
                    }
                }

                classType.isProfileRaffleBlockClass() -> {
                    sawProfileRaffleBlock = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        if (method.isStatic() && method.isComposableVoid()) {
                            method.addInstructions(0, "return-void")
                            patchedProfileRaffleBlockMethods++
                        }
                    }
                }

                classType.isWbAdsViewModelClass() -> {
                    sawWbAdsViewModel = true
                    mutableClassDefBy(classDef).methods.forEach { method ->
                        val params = method.params()
                        val mutableStateParamIndex = params.indexOf(MUTABLE_STATE)
                        if (
                            !method.isStatic() &&
                            method.returnType == "V" &&
                            method.hasImplementation() &&
                            mutableStateParamIndex >= 0 &&
                            (
                                method.name == "load" ||
                                    params.firstOrNull() == "Lru/wildberries/ads/WbAds;"
                                )
                        ) {
                            // `WbAds.prepareForRender` maps a null bid list to `AdState.Loading`
                            // (which renders a permanent 150dp shimmer in Deliveries), whereas an
                            // empty list maps to `AdState.Failure` (hidden, 0dp). Populate the
                            // `MutableState` with `Collections.emptyList()` before returning.
                            val mutableStateReg = method.parameterRegisterIndex(mutableStateParamIndex)
                            method.addInstructions(
                                0,
                                """
                                    invoke-static {}, Ljava/util/Collections;->emptyList()Ljava/util/List;
                                    move-result-object v0
                                    move-object/from16 v1, p$mutableStateReg
                                    invoke-interface {v1, v0}, $mutableStateSetValue
                                    return-void
                                """,
                            )
                            patchedWbAdsSdkMethods++
                        }
                    }
                }
            }
        }

        // Promo "big sale" header gate: force `isBigSaleSearchBarEnabled` to false on
        // every declaring class. Resolved by fingerprint instead of a catch-all over
        // all `ru.wildberries.*` classes so no mutable proxy is allocated for classes
        // that don't declare it (the catch-all was the #6 OOM source).
        BigSaleSearchBarFingerprint.matchAllOrNull().orEmpty().forEach { match ->
            match.method.addInstructions(
                0,
                """
                    const/4 v0, 0x0
                    return v0
                """,
            )
            patchedBigSaleHeaderMethods++
        }

        if (shouldHideRecommendationGrids) {
            ProductSellerRecommendationsControllerFingerprint.matchAllOrNull().orEmpty().forEach { match ->
                match.method.addInstructions(0, "return-void")
                patchedProductSellerRecommendationMethods++
            }
        }

        if (
            patchedBannerWrapperNullableGetters == 0 &&
            patchedBannerWrapperListGetters == 0 &&
            patchedMainBannerListGetters == 0 &&
            patchedMainBannerStateMethods == 0 &&
            patchedBannerRenderMethods == 0 &&
            patchedProfileBannerRenderMethods == 0 &&
            patchedBannerDataMethods == 0 &&
            patchedBigSaleHeaderMethods == 0 &&
            patchedCartRecommendationMethods == 0 &&
            patchedProductSellerRecommendationMethods == 0 &&
            patchedProductInfiniteRecommendationMethods == 0 &&
            patchedBigLotteryMethods == 0 &&
            patchedRaffleMethods == 0
        ) {
            throw PatchException("No Wildberries banner, promo header, recommendation, or lottery methods were found")
        }

        val missingTargets = buildList {
            // Wrapper/model getters are older implementations and can legitimately
            // be absent. The render + data pair is the complete current banner path.
            if (patchedBannerRenderMethods == 0) add("banner rendering")
            if (patchedProfileBannerRenderMethods == 0) add("profile banners")
            if (patchedBannerDataMethods == 0) add("banner data")
            if (shouldHideRecommendationGrids) {
                if (patchedCartRecommendationMethods == 0) add("cart recommendations")
                if (patchedProductSellerRecommendationMethods == 0) {
                    add("product seller recommendations")
                }
                if (patchedProductInfiniteRecommendationMethods == 0) {
                    add("product infinite recommendations")
                }
            }
            if (patchedBigLotteryMethods == 0) add("lottery")
            if (patchedRaffleMethods == 0) add("raffle")
            if (sawLotteryDataUseCase && patchedProductLotteryDataMethods == 0) {
                add("product lottery data")
            }
            if (sawLotteryTag && patchedProductLotteryTagMethods == 0) add("product lottery tag")
            if (sawCartLotteryUseCase && patchedCartLotteryPromoMethods == 0) {
                add("cart lottery promo")
            }
            if (sawWbBrandsState && patchedWbBrandsStateMethods == 0) add("WB Brands state")
            if (sawWbBrandsBannersDelegate && patchedWbBrandsBannersDelegateMethods == 0) {
                add("WB Brands banners delegate")
            }
            if (sawResaleConstructorData && patchedResaleBannerMethods == 0) add("Resale banner")
            if (sawTravelMainUiContent && patchedTravelFloatingPromoMethods == 0) {
                add("Travel floating promos")
            }
            if (sawTravelAdCarousel && patchedTravelAdCarouselMethods == 0) {
                add("Travel ad carousel")
            }
            if (sawTravelHeaderSlideRepository && patchedTravelHeaderSlideRepoMethods == 0) {
                add("Travel header slide repository")
            }
            if (sawTravelHeaderSlides && patchedTravelHeaderSlidesMethods == 0) {
                add("Travel header slides")
            }
            if (sawTravelMainHeader && patchedTravelHeaderHeightMethods == 0) {
                add("Travel header height")
            }
            if (sawSharedBannerClasses > 0 && patchedSharedBannerMethods < sawSharedBannerClasses) {
                add("shared banners ($patchedSharedBannerMethods/$sawSharedBannerClasses)")
            }
            if (sawProfileRaffleBlock && patchedProfileRaffleBlockMethods == 0) {
                add("profile raffle block")
            }
            if (sawWbAdsViewModel && patchedWbAdsSdkMethods == 0) add("WB Ads SDK")
        }
        if (missingTargets.isNotEmpty()) {
            throw PatchException(
                "Remove Wildberries ads validation failed; missing target(s): " +
                    missingTargets.joinToString(", "),
            )
        }

        val patchedPromoBadgeMethods =
            patchedProductLotteryDataMethods +
                patchedProductLotteryTagMethods +
                patchedCartLotteryPromoMethods
        val patchedWbBrandsBannerMethods =
            patchedWbBrandsStateMethods + patchedWbBrandsBannersDelegateMethods
        val patchedTravelPromoMethods =
            patchedTravelFloatingPromoMethods +
                patchedTravelAdCarouselMethods +
                patchedTravelHeaderSlideRepoMethods +
                patchedTravelHeaderSlidesMethods +
                patchedTravelHeaderHeightMethods

        println(
            "Remove Wildberries ads: ${if (shouldHideRecommendationGrids) "hid" else "kept"} recommendation grids, " +
                "patched $patchedBannerWrapperNullableGetters banner wrapper object getters, " +
                "$patchedBannerWrapperListGetters banner wrapper list getters, " +
                "$patchedMainBannerListGetters main banner list getters, " +
                "$patchedMainBannerStateMethods main banner state methods, " +
                "$patchedBannerRenderMethods banner render methods, " +
                "$patchedProfileBannerRenderMethods profile banner render methods, " +
                "$patchedBannerDataMethods banner data methods, " +
                "$patchedBigSaleHeaderMethods promo header methods, and " +
                "$patchedCartRecommendationMethods cart recommendation methods, " +
                "$patchedProductSellerRecommendationMethods product seller recommendation methods, " +
                "$patchedSellerMergedBlockMethods merged seller block methods, " +
                "$patchedProductInfiniteRecommendationMethods product infinite recommendation methods, and " +
                "$patchedBigLotteryMethods lottery methods, " +
                "$patchedRaffleMethods raffle methods, " +
                "$patchedProfileRaffleBlockMethods profile raffle block methods, " +
                "$patchedPromoBadgeMethods promo badge methods, " +
                "$patchedWbBrandsBannerMethods WB Brands banner methods, " +
                "$patchedResaleBannerMethods Resale banner methods, " +
                "$patchedTravelPromoMethods Travel promo methods ($patchedTravelHeaderHeightMethods header height), " +
                "$patchedSharedBannerMethods/$sawSharedBannerClasses shared banner methods, and " +
                "$patchedWbAdsSdkMethods WB Ads SDK methods.",
        )
    }
}
