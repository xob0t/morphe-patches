package app.avito.patches.ui

import app.avito.patches.blacklist.BeduinLazyAdapterSubmitListFingerprint
import app.avito.patches.blacklist.SerpElementsConverterFingerprint
import app.avito.patches.settings.MorpheSettingsRegistry
import app.avito.patches.settings.morpheSettingsPatch
import app.avito.patches.shared.Constants.COMPATIBILITY_AVITO
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructionsOrNull
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.smali.ExternalLabel
import app.shared.*
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val NAVIGATION_TAB = "Lcom/avito/android/bottom_navigation/NavigationTab;"
private const val BOTTOM_NAVIGATION_SPACE = "Lcom/avito/android/bottom_navigation/space/BottomNavigationSpace;"
private const val MORPHE_SETTINGS_CLASS = "Lapp/avito/morphe/MorpheSettings;"
private const val BEDUIN_OFFER_FILTER_CLASS = "Lapp/avito/morphe/BeduinOfferFilter;"
private const val ADVERT_DETAILS = "Lcom/avito/android/remote/model/AdvertDetails;"
private const val ADVERT_DETAILS_SCENARIO = "Lcom/avito/android/remote/model/AdvertDetailsScenario;"
private const val BEDUIN_V2 = "Lcom/avito/android/remote/model/BeduinV2;"
private const val CREDIT_BROKER_PRODUCT = "Lcom/avito/android/remote/model/credit_broker/CreditBrokerProduct;"
private const val ADVERT_BADGE_BAR = "Lcom/avito/android/remote/model/advert_badge_bar/AdvertBadgeBar;"
private const val ICE_BREAKERS = "Lcom/avito/android/remote/model/IceBreakers;"
private const val INTEGER = "Ljava/lang/Integer;"
private const val FAVORITES_ADAPTER_PACKAGE = "Lcom/avito/android/user_favorites/adapter/"
private const val ONBOARDING_DIALOG_FRAGMENT = "Lcom/avito/android/onboarding/dialog/OnboardingDialogFragment;"
private const val USER_PROFILE_RESULT = "Lcom/avito/android/remote/model/user_profile/UserProfileResult;"
private const val SERP_ADVERT = "Lcom/avito/android/remote/model/SerpAdvert;"
private const val FAVORITE_ITEMS_WIDGETS = "Lcom/avito/android/remote/model/FavoriteItemsWidgets;"
private const val REWARDS_INCUT = "Lcom/avito/android/remote/model/RewardsIncut;"
private const val TICKET_NAVBAR_ENTRY_VIEW =
    "Lcom/avito/android/ticket_view/navbar/compose/TicketNavbarEntryComposeView;"
private const val SERP_CONSTRUCTOR_ADVERT_ITEM =
    "Lcom/avito/android/serp/adapter/constructor/SerpConstructorAdvertItem;"
private const val BOXED_BOOLEAN = "Ljava/lang/Boolean;"

private val AVI_TAB_NAMES = setOf("AI_ASSISTANT", "AI_ASSISTANT_SELLER")
private fun Method.usesBottomNavigationSpace() = parameterTypes.any { it.toString() == BOTTOM_NAVIGATION_SPACE }

private fun Method.hasFieldReference(fields: Set<String>): Boolean = instructionsOrNull?.any { instruction ->
    val reference = instruction.fieldReferenceOrNull() ?: return@any false
    reference.definingClass == NAVIGATION_TAB && reference.name in fields
} == true

private val INSTANCE_FIELD_READS = setOf(
    Opcode.IGET, Opcode.IGET_WIDE, Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN,
    Opcode.IGET_BYTE, Opcode.IGET_CHAR, Opcode.IGET_SHORT,
)

private fun Instruction.argumentRegisters(): List<Int> = when (this) {
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
    is RegisterRangeInstruction -> List(registerCount) { startRegister + it }
    else -> emptyList()
}

private const val STRING_BUILDER = "Ljava/lang/StringBuilder;"

/**
 * Reads an R8-outlined `toString` helper: a static method whose body only builds
 * a StringBuilder from its own parameters. Returns the parameter indexes in the
 * order they are appended (a `StringBuilder(String)` constructor argument counts
 * as the first append), or null when it calls anything but StringBuilder, so callers
 * fall back to argument order. Wide parameters are rejected because the
 * caller's register list would no longer line up with parameter indexes.
 */
private fun Method.outlinedAppendOrder(): List<Int>? {
    if (!AccessFlags.STATIC.isSet(accessFlags)) return null
    val parameters = parameterTypes.map { it.toString() }
    if (parameters.any { it == "J" || it == "D" }) return null
    val implementation = implementation ?: return null
    val firstParameter = implementation.registerCount - parameters.size
    val order = mutableListOf<Int>()
    for (instruction in implementation.instructions) {
        val reference = instruction.methodReferenceOrNull() ?: continue
        if (reference.definingClass != STRING_BUILDER) return null
        val appendedRegister = when (reference.name) {
            "append" -> instruction.argumentRegisters().getOrNull(1)
            "<init>" -> instruction.argumentRegisters().getOrNull(1)
            "toString" -> null
            else -> return null
        } ?: continue
        val index = appendedRegister - firstParameter
        // Constants the helper loads itself (a closing ")") are not arguments.
        if (index in parameters.indices && index !in order) order += index
    }
    return order.takeIf { it.isNotEmpty() }
}

/**
 * Resolves the field a Kotlin data-class `toString()` prints right after [label].
 *
 * The generated method prints `name=` labels and property values alternately, but
 * R8 outlines append runs into helpers and loads their arguments in register-
 * allocation order: on 234.0 the rubricator item loads `", title="` before
 * `"…(stringId="`, and both `", rowLine="` and `", rowSpan="` before the textIcon
 * and rowLine reads. Each label and field read is recorded when an invoke consumes
 * its register, then the n-th label is paired with the n-th field.
 *
 * Plain `append` calls consume values in print order. Outlined helpers need not:
 * on 239.1 ProfileTabContent passes `(hideNotifications, ", hideNotifications=",
 * ", uxFeedbackDeepLinks=", sb, items)` to a helper that appends `items` first.
 * So when [resolve] finds the helper's code, its arguments are consumed in the
 * order the helper appends them (see [outlinedAppendOrder]).
 *
 * Returns null unless the method looks like a plain data-class `toString`: the
 * first label opens with `ClassName(`, label and field counts agree, and [label]
 * occurs exactly once.
 */
private fun Method.dataClassToStringField(
    label: String,
    resolve: (MethodReference) -> Method?,
): FieldReference? {
    val owner = definingClass
    val pending = mutableMapOf<Int, Any>()
    val labels = mutableListOf<String>()
    val fields = mutableListOf<FieldReference>()
    instructionsOrNull?.forEach { instruction ->
        val string = instruction.stringReferenceOrNull()
        val field = instruction.fieldReferenceOrNull()
        when {
            string != null -> {
                val register = (instruction as OneRegisterInstruction).registerA
                if (string.endsWith("=")) pending[register] = string else pending.remove(register)
            }
            field != null && instruction.opcode in INSTANCE_FIELD_READS && field.definingClass == owner ->
                pending[(instruction as TwoRegisterInstruction).registerA] = field
            else -> {
                val arguments = instruction.argumentRegisters()
                val appended = instruction.methodReferenceOrNull()
                    ?.takeIf { it.definingClass != "Ljava/lang/StringBuilder;" }
                    ?.let(resolve)
                    ?.outlinedAppendOrder()
                    ?.mapNotNull { arguments.getOrNull(it) }
                    .orEmpty()
                (appended + (arguments - appended.toSet())).forEach { register ->
                    when (val value = pending.remove(register)) {
                        is String -> labels += value
                        is FieldReference -> if (value !in fields) fields += value
                    }
                }
            }
        }
    } ?: return null
    if (labels.size != fields.size || labels.firstOrNull()?.contains('(') != true) return null
    if (labels.count { it == label } != 1) return null
    return fields[labels.indexOf(label)]
}

/**
 * Passes a Kotlin data class's `items` list through [filters] (static
 * `List -> List` methods on MorpheSettings, applied in order) wherever a
 * constructor stores it. The class is found by its preserved source file and the
 * `ClassName(` prefix of its `toString()`; the field is the one printed after
 * `, items=`. Returns the number of hooked stores.
 */
private val ITEM_LIST_TYPES = setOf("Ljava/util/List;", "Ljava/util/ArrayList;")

private fun BytecodePatchContext.resolveMethod(reference: MethodReference): Method? =
    classDefByOrNull(reference.definingClass)?.methods?.firstOrNull { method ->
        method.name == reference.name &&
            method.returnType == reference.returnType &&
            method.parameterTypes.map { it.toString() } == reference.parameterTypes.map { it.toString() }
    }

private fun BytecodePatchContext.filterDataClassItems(
    sourceFile: String,
    className: String,
    filters: List<String>,
): Int {
    var stores = 0
    classDefForEach { classDef ->
        if (classDef.sourceFile != sourceFile) return@classDefForEach
        val toString = classDef.methods.singleOrNull { method ->
            method.name == "toString" && method.parameterTypes.isEmpty() && method.implementation != null
        } ?: return@classDefForEach
        val namesClass = toString.instructionsOrNull?.any { instruction ->
            instruction.stringReferenceOrNull()?.startsWith("$className(") == true
        } == true
        if (!namesClass) return@classDefForEach
        val itemsField = toString.dataClassToStringField(", items=") { resolveMethod(it) }
            ?: return@classDefForEach
        // The filters take and return a List. Anything else means the label was
        // paired with the wrong field, so hook nothing and let the caller fail.
        if (itemsField.type !in ITEM_LIST_TYPES) {
            println("UI tweaks: $className items resolved to non-list ${itemsField.name}:${itemsField.type}")
            return@classDefForEach
        }
        val cast = if (itemsField.type == "Ljava/util/List;") null else itemsField.type
        mutableClassDefBy(classDef).methods.filter { it.name == "<init>" }.forEach { constructor ->
            val storeIndices = constructor.instructionsOrNull?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.IPUT_OBJECT && instruction.fieldReferenceOrNull() == itemsField) {
                        index to (instruction as TwoRegisterInstruction).registerA
                    } else {
                        null
                    }
                }
                .reversed()
            storeIndices.forEach { (index, register) ->
                val calls = filters.joinToString("\n") { filter ->
                    """
                        invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->$filter(Ljava/util/List;)Ljava/util/List;
                        move-result-object v$register
                    """.trimIndent()
                }
                constructor.addInstructions(index, calls + (cast?.let { "\ncheck-cast v$register, $it" } ?: ""))
                stores++
            }
        }
    }
    return stores
}

// The favorites tab adapter classes (FavoritesTab*.kt). Avito 235.1 repackaged
// them out of `user_favorites/adapter/` into the default package.
private fun ClassDef.isFavoritesAdapterClass() = type.startsWith(FAVORITES_ADAPTER_PACKAGE) ||
    sourceFile.let { it != null && it.startsWith("FavoritesTab") && it.endsWith(".kt") }

private fun ClassDef.isFavoritesTabModel() = isFavoritesAdapterClass() &&
    AccessFlags.ABSTRACT.isSet(accessFlags) &&
    interfaces.any { it.toString() == "Landroid/os/Parcelable;" } &&
    fields.count { it.type == "I" } == 1 &&
    fields.count { it.type == "Ljava/lang/String;" } == 2 &&
    methods.count { method ->
        method.implementation != null &&
            method.parameterTypes.isEmpty() &&
            method.returnType == "Ljava/lang/String;"
    } >= 2

private fun Method.isFavoritesTabViewBind(modelType: String) = returnType == "V" &&
    parameterTypes.map { it.toString() } == listOf(modelType) &&
    implementation != null

private fun Method.isFavoritesTabTitleBind() = returnType == "V" &&
    parameterTypes.map { it.toString() } == listOf("Ljava/lang/String;", "Ljava/lang/String;") &&
    implementation != null

private fun ClassDef.hasPublicReservedGetter() = methods.any { method ->
    method.name == "getReserved" &&
        method.parameterTypes.isEmpty() &&
        method.returnType == BOXED_BOOLEAN &&
        AccessFlags.PUBLIC.isSet(method.accessFlags)
}

/**
 * A collection of optional interface tweaks, each gated by its own toggle in
 * Настройки Morphe so it can be turned off without rebuilding:
 *
 *  - **Force home categories into a single row.**
 *  - **Hide the "Подписки" tab** on the Избранное (Favorites) screen.
 *  - **Hide the installments (Рассрочка)** surfaces (credit block, buy-bar row and
 *    badge-bar badge) and the **"Спросите у продавца"** block on offer pages.
 *  - **Expand descriptions by default** so the full text shows without tapping
 *    "Читать далее".
 *  - **Hide the recommendations block** at the bottom of offer pages.
 *  - **Hide the Avi assistant tab** in the bottom navigation bar.
 *  - **Hide launch drawers** used by Avito's promotional and informational
 *    onboarding carousel.
 *  - **Hide reserved offers** from search and home feeds.
 *  - **Hide “Знак добра” banners** in search results.
 *  - **Hide the “Портал призов” raffle promo** on the profile page (profile rows
 *    and the header rewards banner).
 *  - **Hide the referral-program entry point** on the profile page.
 *  - **Hide the Avito Pro entry point** on the profile page.
 *  - **Hide the discounts-and-offers promo carousel** on the profile page.
 *  - **Hide profile sections** "Может быть интересно", "Инструменты", "Сервисы",
 *    "Работа и подработка" and "Благотворительность" (each off by default).
 *
 * Every advertised tweak is required on the supported app target. A missing hook
 * aborts patching so an incomplete build cannot be published.
 */
@Suppress("unused")
val uiTweaksPatch = bytecodePatch(
    name = "UI tweaks",
    description = "Optional interface tweaks, each toggleable in Настройки Morphe: single-row home " +
        "categories, hide the \"Подписки\" tab in Избранное, hide installments (Рассрочка) and the " +
        "\"Спросите у продавца\" block on offers, expand descriptions by default (no \"Читать далее\"), " +
        "hide reserved offers and offer recommendations, hide profile raffle, referral, Avito Pro and " +
        "offers-carousel promos, " +
        "optionally hide profile sections (recommendations, tools, services, jobs, charity), " +
        "and hide the Avi assistant tab in the bottom navigation.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_AVITO)
    dependsOn(morpheSettingsPatch)

    execute {
        // --- Force the home-screen categories into a single row -----------------
        // The DoubleRows visual rubricator routes each tile to row_first/row_second
        // by its getRowLine(); when the toggle is on, make every tile report row 1
        // so the second row collapses and all categories land in one scrollable row.
        // The rowLine field is resolved positionally from the item's toString(): the
        // neighbouring textIcon Integer is a drawable id, and hooking its getter
        // instead feeds resource id 1 to the tile binder and crashes the home screen.
        val getRowLine = VisualRubricatorElementFingerprint.matchOrNull()?.let { match ->
            val rowLineField = match.originalMethod.dataClassToStringField(ROW_LINE_MARKER) { resolveMethod(it) }
                ?.takeIf { it.type == INTEGER }
                ?: return@let null
            Fingerprint(
                returnType = rowLineField.type,
                parameters = emptyList(),
                filters = listOf(fieldAccess(rowLineField)),
            ).matchOrNull(match.originalClassDef)
        }
        if (getRowLine == null) {
            throw PatchException("UI tweaks: rubricator getRowLine() not found")
        } else {
            // Filter the returned value instead of branching at entry: on 235.1 the
            // getter's only register is `this`, so an entry prologue clobbers it.
            val rowLineMethod = getRowLine.method
            val rowLineReturns = rowLineMethod.instructionsOrNull
                ?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) {
                        index to (instruction as OneRegisterInstruction).registerA
                    } else {
                        null
                    }
                }
                .reversed()
            if (rowLineReturns.isEmpty()) {
                throw PatchException("UI tweaks: rubricator getRowLine() has no object return")
            }
            rowLineReturns.forEach { (returnIndex, register) ->
                rowLineMethod.addInstructions(
                    returnIndex,
                    """
                        invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->categoryRowLine($INTEGER)$INTEGER
                        move-result-object v$register
                    """,
                )
            }
            // Restart-required: the rubricator items are diffed and won't rebind on a
            // simple settings round-trip.
            MorpheSettingsRegistry.addSwitch(
                key = "avito_single_row_categories",
                title = "Категории в одну строку",
                summary = "Показывать категории на главной одной строкой",
                default = true,
                restartRequired = true,
                section = MorpheSettingsRegistry.Section.NAVIGATION,
                order = 10,
            )
            println("UI tweaks: gated single-row home categories behind the toggle.")
        }

        // --- Hide the "Подписки" and "Подборки" tabs in Избранное -----------------
        // Filter the configured Favorites tabs. Two entry points are tried in
        // order so the patch spans app versions:
        //   * 227+: the presenter consumer that calls the tabs_control mapper (the
        //     active path; the obvious builder A.a is bypassed by a feature flag).
        //   * older builds with no render-mode enum (e.g. 226.5): the
        //     UserFavoritesChanges(List, boolean) data-class constructor that every
        //     favorites builder funnels the assembled tab list through.
        // withoutSubscriptionsTab returns a filtered copy when the toggle is on. The
        // injected filter is the same in both cases — p1 is the List<FavoritesTab>.
        // Restart-required: the assembled tab list is consumed once and the tab strip
        // is diffed, so it won't rebind on a live settings round-trip.
        val filterTabListInstructions = """
            invoke-static/range { p1 .. p1 }, $MORPHE_SETTINGS_CLASS->withoutHiddenFavoritesTabs(Ljava/util/List;)Ljava/util/List;
            move-result-object p1
        """
        fun registerFavoritesTabToggles() {
            MorpheSettingsRegistry.addSwitch(
                key = "avito_hide_subscriptions_tab",
                title = "Скрыть вкладку «Подписки/Лента»",
                summary = "Убрать вкладку подписок на экране Избранное",
                default = true,
                restartRequired = true,
                section = MorpheSettingsRegistry.Section.FAVORITES,
                order = 10,
            )
            MorpheSettingsRegistry.addSwitch(
                key = "avito_hide_collections_tab",
                title = "Скрыть вкладку «Подборки»",
                summary = "Убрать вкладку подборок на экране Избранное",
                default = true,
                restartRequired = true,
                section = MorpheSettingsRegistry.Section.FAVORITES,
                order = 20,
            )
        }

        val tabConsumer = FavoritesTabsConsumerFingerprint.methodOrNull
        val changesCtor = if (tabConsumer == null && FavoritesChangesFingerprint.methodOrNull != null) {
            FavoritesChangesFingerprint.classDef.methods.singleOrNull {
                it.name == "<init>" &&
                    it.parameterTypes.map { p -> p.toString() } == listOf("Ljava/util/List;", "Z")
            }
        } else {
            null
        }

        val favoritesTabModelCandidates = mutableSetOf<String>()
        classDefForEach { classDef ->
            if (classDef.isFavoritesTabModel()) favoritesTabModelCandidates += classDef.type
        }
        val favoritesTabModel = favoritesTabModelCandidates.singleOrNull()

        var favoritesTabViewHooks = 0
        if (favoritesTabModel != null) {
            classDefForEach { classDef ->
                if (!classDef.isFavoritesAdapterClass()) return@classDefForEach
                val bind = classDef.methods.firstOrNull { method ->
                    method.isFavoritesTabViewBind(favoritesTabModel)
                } ?: return@classDefForEach
                val mutableBind = mutableClassDefBy(classDef).methods.first {
                    it.name == bind.name && it.parameterTypes == bind.parameterTypes
                }
                mutableBind.addInstructions(
                    0,
                    "invoke-static/range {p0 .. p1}, $MORPHE_SETTINGS_CLASS->updateFavoritesTabView(Ljava/lang/Object;Ljava/lang/Object;)V",
                )
                favoritesTabViewHooks++

                val titleBind = classDef.methods.firstOrNull { method -> method.isFavoritesTabTitleBind() }
                    ?: return@classDefForEach
                val mutableTitleBind = mutableClassDefBy(classDef).methods.first {
                    it.name == titleBind.name && it.parameterTypes == titleBind.parameterTypes
                }
                mutableTitleBind.addInstructions(
                    0,
                    "invoke-static/range {p0 .. p1}, $MORPHE_SETTINGS_CLASS->updateFavoritesTabViewByTitle(Ljava/lang/Object;Ljava/lang/String;)V",
                )
                favoritesTabViewHooks++
            }
        } else if (favoritesTabModelCandidates.isNotEmpty()) {
            println(
                "UI tweaks: Favorites tab model was ambiguous " +
                    "(${favoritesTabModelCandidates.joinToString()}); legacy renderers skipped",
            )
        }

        when {
            tabConsumer != null -> {
                val mapperMatch = FavoritesTabsControlMapperFingerprint.matchOrNull(tabConsumer)
                if (mapperMatch != null) {
                    val mapperReference = mapperMatch.instructionMatches[0].instruction.methodReferenceOrNull()
                        ?: throw PatchException("Favorites tabs control mapper reference not found")
                    val moveResult = mapperMatch.instructionMatches[1]
                        .getInstruction<OneRegisterInstruction>()
                    val insertionIndex = mapperMatch.instructionMatches[1].index + 1
                    val stateType = mapperReference.returnType
                    tabConsumer.addInstructions(
                        insertionIndex,
                        """
                            invoke-static/range {v${moveResult.registerA} .. v${moveResult.registerA}}, $MORPHE_SETTINGS_CLASS->withoutHiddenFavoritesTabsControlState(Ljava/lang/Object;)Ljava/lang/Object;
                            move-result-object v${moveResult.registerA}
                            check-cast v${moveResult.registerA}, $stateType
                        """,
                    )
                    registerFavoritesTabToggles()
                    println(
                        "UI tweaks: gated Favorites tabs control state $stateType and " +
                            "$favoritesTabViewHooks legacy renderer(s) in " +
                            "${FavoritesTabsConsumerFingerprint.originalClassDef.type}->${tabConsumer.name}",
                    )
                } else {
                    val message =
                        "Favorites tabs control mapper was not found in " +
                            "${FavoritesTabsConsumerFingerprint.originalClassDef.type}->${tabConsumer.name}"
                    throw PatchException(message)
                }
            }

            changesCtor != null -> {
                changesCtor.addInstructions(0, filterTabListInstructions)
                registerFavoritesTabToggles()
                println(
                    "UI tweaks: gated Favorites tabs via UserFavoritesChanges in " +
                        "${FavoritesChangesFingerprint.originalClassDef.type}",
                )
            }

            else -> {
                throw PatchException("Favorites tab consumer and changes constructor were not found")
            }
        }

        // --- Hide reserved offers and server-driven “Знак добра” SERP cards -----
        // Both reserved offers and kindness cards are removed from the input
        // network elements and the converted adapter items. The two-stage pass
        // covers search and home feeds without leaving blank RecyclerView rows.
        val serpConverter = SerpElementsConverterFingerprint.methodOrNull
        if (serpConverter == null) {
            throw PatchException("UI tweaks: SERP converter not found for feed filters")
        } else {
            val reservedModels = listOf(SERP_ADVERT, SERP_CONSTRUCTOR_ADVERT_ITEM)
            val missingReservedGetters = reservedModels.filter { modelType ->
                classDefByOrNull(modelType)?.hasPublicReservedGetter() != true
            }
            if (missingReservedGetters.isNotEmpty()) {
                throw PatchException(
                    "UI tweaks: public getReserved(): Boolean missing from " +
                        missingReservedGetters.joinToString(),
                )
            }
            serpConverter.addInstructions(
                0,
                """
                    invoke-static/range {p1 .. p1}, $MORPHE_SETTINGS_CLASS->withoutReservedOffers(Ljava/util/List;)Ljava/util/List;
                    move-result-object p1
                    invoke-static/range {p1 .. p1}, $MORPHE_SETTINGS_CLASS->withoutKindnessBanners(Ljava/util/List;)Ljava/util/List;
                    move-result-object p1
                """,
            )
            val feedReturnIndices = serpConverter.instructionsOrNull
                ?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) index else null
                }
                .reversed()
            if (feedReturnIndices.isEmpty()) {
                throw PatchException("UI tweaks: SERP converter has no object return for feed filters")
            }
            for (returnIndex in feedReturnIndices) {
                val register =
                    (serpConverter.instructionsOrNull!!.toList()[returnIndex] as OneRegisterInstruction).registerA
                serpConverter.addInstructions(
                    returnIndex,
                    """
                        invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->withoutReservedOffers(Ljava/util/List;)Ljava/util/List;
                        move-result-object v$register
                        invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->withoutKindnessBanners(Ljava/util/List;)Ljava/util/List;
                        move-result-object v$register
                        check-cast v$register, Ljava/util/ArrayList;
                    """,
                )
            }
            MorpheSettingsRegistry.addSwitch(
                key = "avito_hide_reserved_offers",
                title = "Скрыть забронированные объявления",
                summary = "Убирать из ленты объявления с отметкой «Забронировано»",
                default = false,
                section = MorpheSettingsRegistry.Section.FILTERING,
                order = 20,
            )
            MorpheSettingsRegistry.addSwitch(
                key = "avito_hide_kindness_banners",
                title = "Скрыть «Знак добра»",
                summary = "Убрать баннеры «Знак добра» из результатов поиска",
                default = true,
                section = MorpheSettingsRegistry.Section.PROMO,
                order = 10,
            )
            println(
                "UI tweaks: gated reserved offers and kindness banners in SERP input and " +
                    "${feedReturnIndices.size} output(s).",
            )
        }

        // Beduin v2 lists (the newer search results screen) bypass the SERP
        // converter; their tiles carry itemSnippet.item.isReserved instead. Optional:
        // older builds without Beduin v2 lazy lists only have the SERP path above.
        val beduinSubmit = BeduinLazyAdapterSubmitListFingerprint.methodOrNull
        if (beduinSubmit != null) {
            beduinSubmit.addInstructions(
                0,
                """
                    invoke-static/range {p1 .. p1}, $MORPHE_SETTINGS_CLASS->withoutReservedBeduinTiles(Ljava/util/List;)Ljava/util/List;
                    move-result-object p1
                """,
            )
            println(
                "UI tweaks: gated reserved offers in Beduin v2 lists in " +
                    BeduinLazyAdapterSubmitListFingerprint.originalClassDef.type,
            )
        }

        // --- Hide Profile Pro promo and whole sections on the profile page -----
        // The profile flows through two data classes that keep their Kotlin source
        // file and toString() names: ProfileTabContent holds the server's widget
        // list, and ProfileProInternalAction.Content the screen items converted
        // from it. Filter both `items` lists as they are stored, so the hooks do
        // not depend on where the conversion code lives (235.5 inlined every
        // Profile Pro converter into the interactor's load coroutine).
        // - Widgets: configurable sections and promo groups (heading and rows
        //   together) plus the standalone "Портал призов" rewards banner.
        // - Items: single promo rows inside groups that are otherwise kept.
        val profileWidgetStores = filterDataClassItems(
            "ProfileTabContent.kt",
            "ProfileTabContent",
            listOf("withoutHiddenProfileSections", "withoutProfilePromoSections"),
        )
        if (profileWidgetStores == 0) {
            throw PatchException("UI tweaks: ProfileTabContent items not found")
        }
        val profileItemStores = filterDataClassItems(
            "ProfileProInternalAction.kt",
            "Content",
            listOf("withoutProfilePromoRows"),
        )
        if (profileItemStores == 0) {
            throw PatchException("UI tweaks: Profile Pro content items not found")
        }
        MorpheSettingsRegistry.addSwitch(
            key = "avito_hide_profile_raffle",
            title = "Скрыть «Портал призов»",
            summary = "Убрать розыгрыш призов и счётчик монеток из профиля, поиска, избранного и объявлений",
            default = true,
            section = MorpheSettingsRegistry.Section.PROMO,
            order = 20,
        )
        MorpheSettingsRegistry.addSwitch(
            key = "avito_hide_profile_avito_pro",
            title = "Скрыть «Авито Pro»",
            summary = "Убрать блок «Работайте как профи» со страницы профиля",
            default = true,
            section = MorpheSettingsRegistry.Section.PROMO,
            order = 40,
        )
        // 239.1 added a "discountsAndOffers" profile widget: a promo carousel of
        // offer cards loaded separately from get_profile_promo_carousel. The
        // ProfileTabContent filter above drops the widget, so no carousel block
        // is built. Older builds have no such widget and the toggle is a no-op.
        MorpheSettingsRegistry.addSwitch(
            key = "avito_hide_profile_promo_carousel",
            title = "Скрыть карусель скидок и предложений",
            summary = "Убрать промо-карусель с предложениями со страницы профиля",
            default = true,
            section = MorpheSettingsRegistry.Section.PROMO,
            order = 50,
        )
        listOf(
            Triple("avito_hide_profile_recommendations", "Скрыть «Может быть интересно»", "Убрать подборку объявлений"),
            Triple("avito_hide_profile_tools", "Скрыть «Инструменты»", "Убрать блок инструментов продавца"),
            Triple("avito_hide_profile_services", "Скрыть «Сервисы»", "Убрать плитки сервисов Авито"),
            Triple("avito_hide_profile_jobs", "Скрыть «Работа и подработка»", "Убрать блок поиска работы"),
            Triple("avito_hide_profile_charity", "Скрыть «Благотворительность»", "Убрать блок «#яПомогаю» и добрых подписок"),
        ).forEachIndexed { index, (key, title, summary) ->
            MorpheSettingsRegistry.addSwitch(
                key = key,
                title = title,
                summary = summary,
                default = false,
                section = MorpheSettingsRegistry.Section.PROFILE,
                order = (index + 1) * 10,
            )
        }
        println(
            "UI tweaks: gated profile sections and promo in $profileWidgetStores widget list store(s) " +
                "and $profileItemStores item list store(s).",
        )

        // --- Hide the prize-portal incuts on Favorites and offer pages ---------
        // The "N монеток на призы" countdown banner is a server-sent rewards
        // incut: above the favourites list it is FavoriteItemsWidgets'
        // RewardsIncut, and above the offer page's buy buttons it is
        // AdvertDetails' own incut model (obfuscated type, so the getter's return
        // type is used as-is). Every consumer null-checks the getter and skips
        // the incut on null, so return null while the raffle toggle is on.
        // The offer-page incut is optional: 234.5 and older have no such field.
        fun gateRewardsIncutGetter(classType: String, label: String, returnType: String?, required: Boolean) {
            val getter = mutableClassDefByOrNull(classType)
                ?.methods
                ?.firstOrNull { method ->
                    method.name == "getRewardsIncut" &&
                        method.parameterTypes.isEmpty() &&
                        method.returnType.startsWith("L") &&
                        (returnType == null || method.returnType == returnType) &&
                        method.implementation != null
                }
            if (getter == null) {
                if (required) throw PatchException("UI tweaks: $label.getRewardsIncut not found")
                println("UI tweaks: $label.getRewardsIncut not present, skipping.")
                return
            }
            val returns = getter.instructionsOrNull
                ?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) {
                        index to (instruction as OneRegisterInstruction).registerA
                    } else {
                        null
                    }
                }
                .reversed()
            if (returns.isEmpty()) {
                throw PatchException("UI tweaks: $label.getRewardsIncut has no object return")
            }
            returns.forEach { (returnIndex, register) ->
                getter.addInstructions(
                    returnIndex,
                    """
                        invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->rewardsIncutOrNull(Ljava/lang/Object;)Ljava/lang/Object;
                        move-result-object v$register
                        check-cast v$register, ${getter.returnType}
                    """,
                )
            }
            println("UI tweaks: gated $label.getRewardsIncut (${returns.size} returns).")
        }
        gateRewardsIncutGetter(FAVORITE_ITEMS_WIDGETS, "FavoriteItemsWidgets", REWARDS_INCUT, required = true)
        gateRewardsIncutGetter(ADVERT_DETAILS, "AdvertDetails", null, required = false)

        // --- Hide the prize-portal coin chip in the toolbars --------------------
        // The coin balance chip ("410") next to the search bar (and on Favorites) is
        // TicketNavbarEntryComposeView. It starts GONE and becomes visible only
        // after setHostVisible(true), so filter that argument under the raffle
        // toggle. The class name is kept because the view is referenced by name.
        val ticketHostVisible = mutableClassDefByOrNull(TICKET_NAVBAR_ENTRY_VIEW)
            ?.methods
            ?.firstOrNull { method ->
                method.name == "setHostVisible" &&
                    method.returnType == "V" &&
                    method.parameterTypes.map { it.toString() } == listOf("Z") &&
                    method.implementation != null
            }
            ?: throw PatchException("UI tweaks: TicketNavbarEntryComposeView.setHostVisible not found")
        ticketHostVisible.addInstructions(
            0,
            """
                invoke-static/range {p1 .. p1}, $MORPHE_SETTINGS_CLASS->ticketNavbarEntryVisible(Z)Z
                move-result p1
            """,
        )
        println("UI tweaks: gated the prize-portal toolbar coin chip.")

        // --- Hide the referral-program entry point on the profile page ----------
        // The server sends referrals as a dedicated ReferralEntryPoint model in
        // UserProfileResult.elements. Gate getItems() so every profile consumer
        // sees a list without that exact model while the setting is enabled. The
        // same API-level gate covers the RewardsItem representation of the prize
        // portal used by the current profile screen.
        val profileItemsGetter = mutableClassDefByOrNull(USER_PROFILE_RESULT)
            ?.methods
            ?.firstOrNull { method ->
                method.name == "getItems" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "Ljava/util/List;" &&
                    method.implementation != null
            }
        if (profileItemsGetter == null) {
            throw PatchException("UI tweaks: UserProfileResult.getItems not found")
        } else {
            val method = profileItemsGetter
            val returnTargets = method.instructionsOrNull
                ?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) {
                        index to (instruction as OneRegisterInstruction).registerA
                    } else {
                        null
                    }
                }
                .reversed()
            if (returnTargets.isEmpty()) {
                throw PatchException("UI tweaks: UserProfileResult.getItems has no object return")
            }
            returnTargets.forEach { (returnIndex, register) ->
                method.addInstructions(
                    returnIndex,
                    """
                        invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->withoutProfilePromoItems(Ljava/util/List;)Ljava/util/List;
                        move-result-object v$register
                    """,
                )
            }
            MorpheSettingsRegistry.addSwitch(
                key = "avito_hide_profile_referrals",
                title = "Скрыть реферальный блок",
                summary = "Убрать предложение пригласить друзей со страницы профиля",
                default = true,
                section = MorpheSettingsRegistry.Section.PROMO,
                order = 30,
            )
            println("UI tweaks: gated profile referrals behind the toggle (${returnTargets.size} returns).")
        }

        // --- Hide promotional/informational onboarding drawers on launch --------
        // OnboardingDialogFragment is dedicated to Avito's server-driven onboarding
        // carousel bottom sheet. Install an on-show dismiss gate on the dialog it
        // returns, which suppresses the drawer before the first rendered frame while
        // leaving unrelated bottom sheets untouched.
        val onboardingDialogFactory = mutableClassDefByOrNull(ONBOARDING_DIALOG_FRAGMENT)
            ?.methods
            ?.firstOrNull { method ->
                method.name == "onCreateDialog" &&
                    method.returnType == "Landroid/app/Dialog;" &&
                    method.parameterTypes.map { it.toString() } == listOf("Landroid/os/Bundle;") &&
                    method.implementation != null
            }
        if (onboardingDialogFactory == null) {
            throw PatchException("UI tweaks: onboarding dialog factory not found")
        } else {
            val method = onboardingDialogFactory
            val returnIndices = method.instructionsOrNull
                ?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) index else null
                }
                .reversed()
            if (returnIndices.isEmpty()) {
                throw PatchException("UI tweaks: onboarding dialog factory has no object return")
            }
            for (returnIndex in returnIndices) {
                val register =
                    (method.instructionsOrNull!!.toList()[returnIndex] as OneRegisterInstruction).registerA
                method.addInstructions(
                    returnIndex,
                    """
                        invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->suppressOnboardingDrawer(Landroid/app/Dialog;)Landroid/app/Dialog;
                        move-result-object v$register
                    """,
                )
            }
            MorpheSettingsRegistry.addSwitch(
                key = "avito_hide_launch_drawers",
                title = "Скрыть шторки при запуске",
                summary = "Не показывать рекламные и информационные шторки при запуске приложения",
                default = true,
                section = MorpheSettingsRegistry.Section.APP,
                order = 10,
            )
            println("UI tweaks: gated onboarding launch drawers (${returnIndices.size} returns).")
        }

        // --- Hide server-driven Beduin onboarding sheets on launch --------------
        // Newer launch sheets (the push-notification opt-in on 239.1) are Beduin
        // pages from /api/1/onboarding/beduin, opened in BeduinV2OnboardingActivity
        // or the generic BeduinV2BottomSheetActivity. Their obfuscated base classes
        // show the sheet in onCreate only when the saved state is null, so right
        // after super.onCreate() the saved state is routed through
        // onboardingActivityState(): for onboarding pages it finishes the activity
        // and returns a non-null Bundle. Same toggle as the drawers above.
        var onboardingActivityHooks = 0
        val onboardingActivityBases = listOf(
            "Lcom/avito/android/beduin/v2/onboarding/impl/BeduinV2OnboardingActivity;",
            "Lcom/avito/android/beduin/v2/page/impl/BeduinV2BottomSheetActivity;",
        ).mapNotNull { activity -> classDefByOrNull(activity)?.superclass }.toSet()
        onboardingActivityBases.forEach { baseType ->
            val onCreate = mutableClassDefByOrNull(baseType)?.methods?.firstOrNull { method ->
                method.name == "onCreate" &&
                    method.returnType == "V" &&
                    method.parameterTypes.map { it.toString() } == listOf("Landroid/os/Bundle;") &&
                    method.implementation != null
            } ?: return@forEach
            val superCall = onCreate.instructionsOrNull?.indexOfFirst { instruction ->
                (instruction.opcode == Opcode.INVOKE_SUPER || instruction.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                    instruction.methodReferenceOrNull()?.name == "onCreate"
            } ?: -1
            if (superCall < 0) return@forEach
            onCreate.addInstructions(
                superCall + 1,
                """
                    invoke-static/range {p0 .. p1}, $MORPHE_SETTINGS_CLASS->onboardingActivityState(Landroid/app/Activity;Landroid/os/Bundle;)Landroid/os/Bundle;
                    move-result-object p1
                """,
            )
            onboardingActivityHooks++
        }
        if (onboardingActivityHooks != 2) {
            throw PatchException(
                "UI tweaks: expected 2 Beduin onboarding activity bases, hooked $onboardingActivityHooks",
            )
        }
        println("UI tweaks: gated Beduin onboarding sheets in $onboardingActivityHooks activity base(s).")

        // --- Hide offer-page blocks by nulling their AdvertDetails source -------
        // Each of these blocks reads a single nullable AdvertDetails getter; routing
        // that getter's return through a null-gate makes every consumer natively
        // render nothing (the offer-page block, plus any other surface that reads
        // the same field). One early hook beats per-component patches.
        //
        // Local helper so the AdvertDetails class is resolved once and the
        // null-gate injection (before each return) isn't duplicated per block.
        val advertDetailsClass = mutableClassDefByOrNull(ADVERT_DETAILS)
        fun gateAdvertDetailsGetter(
            getterName: String,
            returnType: String?,
            gateMethod: String,
            required: Boolean = true,
        ): Boolean {
            val getter = advertDetailsClass?.methods?.firstOrNull {
                it.name == getterName &&
                    it.parameterTypes.isEmpty() &&
                    it.returnType.startsWith("L") &&
                    (returnType == null || it.returnType == returnType) &&
                    it.implementation != null
            }
            if (advertDetailsClass == null || getter == null) {
                if (required) throw PatchException("UI tweaks: AdvertDetails.$getterName not found")
                println("UI tweaks: AdvertDetails.$getterName not present, skipping.")
                return false
            }
            val method = getter
            val resolvedType = returnType ?: method.returnType
            val returnIndices = method.instructionsOrNull
                ?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) index else null
                }
                .reversed()
            if (returnIndices.isEmpty()) {
                throw PatchException("UI tweaks: AdvertDetails.$getterName has no object return")
            }
            for (returnIndex in returnIndices) {
                val register =
                    (method.instructionsOrNull!!.toList()[returnIndex] as OneRegisterInstruction).registerA
                method.addInstructions(
                    returnIndex,
                    """
                        invoke-static/range { v$register .. v$register }, $MORPHE_SETTINGS_CLASS->$gateMethod(Ljava/lang/Object;)Ljava/lang/Object;
                        move-result-object v$register
                        check-cast v$register, $resolvedType
                    """,
                )
            }
            println("UI tweaks: gated AdvertDetails.$getterName via $gateMethod (${returnIndices.size} returns).")
            return true
        }

        // Рассрочка / кредит / лизинг: block on the offer page + row in the buy bar,
        // plus Beduin credit info and leasing calculators on legacy cards.
        gateAdvertDetailsGetter(
            getterName = "getCreditInfo",
            returnType = CREDIT_BROKER_PRODUCT,
            gateMethod = "creditInfoOrNull",
            required = true,
        )
        gateAdvertDetailsGetter(
            getterName = "getCreditInfoBeduin",
            returnType = null,
            gateMethod = "creditInfoOrNull",
            required = false,
        )
        gateAdvertDetailsGetter(
            getterName = "getLeasingCalculator",
            returnType = null,
            gateMethod = "creditInfoOrNull",
            required = false,
        )
        gateAdvertDetailsGetter(
            getterName = "getLeasingCalculatorComponents",
            returnType = "Ljava/util/List;",
            gateMethod = "creditInfoOrNull",
            required = false,
        )
        MorpheSettingsRegistry.addSwitch(
            key = "avito_hide_installments",
            title = "Скрыть рассрочку и кредит",
            summary = "Убрать рассрочку, кредитные предложения и лизинг со страниц объявлений",
            default = true,
            section = MorpheSettingsRegistry.Section.ADVERT,
            order = 20,
        )

        // Рассрочка can also come as a badge in the offer page's badge bar
        // ("Можно купить в рассрочку"). Drop installment badges from
        // AdvertBadgeBar.getBadges() under the same toggle.
        val badgesGetter = mutableClassDefByOrNull(ADVERT_BADGE_BAR)
            ?.methods
            ?.firstOrNull { method ->
                method.name == "getBadges" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "Ljava/util/List;" &&
                    method.implementation != null
            }
            ?: throw PatchException("UI tweaks: AdvertBadgeBar.getBadges not found")
        val badgesReturns = badgesGetter.instructionsOrNull
            ?.toList().orEmpty()
            .mapIndexedNotNull { index, instruction ->
                if (instruction.opcode == Opcode.RETURN_OBJECT) {
                    index to (instruction as OneRegisterInstruction).registerA
                } else {
                    null
                }
            }
            .reversed()
        if (badgesReturns.isEmpty()) {
            throw PatchException("UI tweaks: AdvertBadgeBar.getBadges has no object return")
        }
        badgesReturns.forEach { (returnIndex, register) ->
            badgesGetter.addInstructions(
                returnIndex,
                """
                    invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->withoutInstallmentBadges(Ljava/util/List;)Ljava/util/List;
                    move-result-object v$register
                """,
            )
        }
        println("UI tweaks: gated AdvertBadgeBar.getBadges installment badges (${badgesReturns.size} returns).")

        // The anchor chip row under the price ("Постоплата", "Рассрочка", …) is
        // AdvertDetails.anchorTrustFactors (obfuscated model, so it is reached
        // through the getter's return type). Drop the installments chip from its
        // getItems() under the same toggle.
        val anchorsType = advertDetailsClass?.methods
            ?.firstOrNull { it.name == "getAnchorTrustFactors" && it.parameterTypes.isEmpty() }
            ?.returnType
            ?: throw PatchException("UI tweaks: AdvertDetails.getAnchorTrustFactors not found")
        val anchorItemsGetter = mutableClassDefByOrNull(anchorsType)
            ?.methods
            ?.firstOrNull { method ->
                method.name == "getItems" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "Ljava/util/List;" &&
                    method.implementation != null
            }
            ?: throw PatchException("UI tweaks: anchor trust factors getItems not found in $anchorsType")
        val anchorReturns = anchorItemsGetter.instructionsOrNull
            ?.toList().orEmpty()
            .mapIndexedNotNull { index, instruction ->
                if (instruction.opcode == Opcode.RETURN_OBJECT) {
                    index to (instruction as OneRegisterInstruction).registerA
                } else {
                    null
                }
            }
            .reversed()
        if (anchorReturns.isEmpty()) {
            throw PatchException("UI tweaks: anchor trust factors getItems has no object return")
        }
        anchorReturns.forEach { (returnIndex, register) ->
            anchorItemsGetter.addInstructions(
                returnIndex,
                """
                    invoke-static/range {v$register .. v$register}, $MORPHE_SETTINGS_CLASS->withoutInstallmentAnchors(Ljava/util/List;)Ljava/util/List;
                    move-result-object v$register
                """,
            )
        }
        println("UI tweaks: gated installment anchor chips in $anchorsType (${anchorReturns.size} returns).")

        // "Спросите у продавца" (icebreakers): the suggested-questions block(s).
        gateAdvertDetailsGetter(
            getterName = "getIcebreakers",
            returnType = ICE_BREAKERS,
            gateMethod = "icebreakersOrNull",
            required = true,
        )
        gateAdvertDetailsGetter(
            getterName = "getWholesaleIcebreaker",
            returnType = null,
            gateMethod = "icebreakersOrNull",
            required = false,
        )
        MorpheSettingsRegistry.addSwitch(
            key = "avito_hide_ask_seller",
            title = "Скрыть «Спросите у продавца»",
            summary = "Убрать блоки быстрых вопросов продавцу со страниц объявлений",
            default = true,
            section = MorpheSettingsRegistry.Section.ADVERT,
            order = 30,
        )

        // "А это наш Журнал" (Avito Journal / AutoMedia) block on offer pages.
        gateAdvertDetailsGetter(
            getterName = "getAutoMedia",
            returnType = null,
            gateMethod = "offerJournalOrNull",
            required = true,
        )
        MorpheSettingsRegistry.addSwitch(
            key = "avito_hide_offer_journal",
            title = "Скрыть «Журнал»",
            summary = "Убрать блок «А это наш Журнал» со страниц объявлений",
            default = true,
            section = MorpheSettingsRegistry.Section.ADVERT,
            order = 50,
        )

        // Paid Autoteka / Domoteka report upsell blocks ("Есть отчёт Автотеки /
        // Купить полный отчёт от ... ₽", Domoteka report teaser).
        gateAdvertDetailsGetter(
            getterName = "getAutotekaTeaser",
            returnType = null,
            gateMethod = "reportTeaserOrNull",
            required = true,
        )
        gateAdvertDetailsGetter(
            getterName = "getAutotekaTeaserSelect",
            returnType = null,
            gateMethod = "reportTeaserOrNull",
            required = false,
        )
        gateAdvertDetailsGetter(
            getterName = "getAutotekaContactPurchaseAction",
            returnType = null,
            gateMethod = "reportTeaserOrNull",
            required = false,
        )
        gateAdvertDetailsGetter(
            getterName = "getDomotekaReportTeaser",
            returnType = null,
            gateMethod = "reportTeaserOrNull",
            required = false,
        )
        advertDetailsClass?.methods?.firstOrNull {
            it.name == "getShouldShowDomotekaTeaser" &&
                it.parameterTypes.isEmpty() &&
                it.returnType == BOXED_BOOLEAN &&
                it.implementation != null
        }?.let { getter ->
            val returns = getter.instructionsOrNull
                ?.toList().orEmpty()
                .mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) {
                        index to (instruction as OneRegisterInstruction).registerA
                    } else {
                        null
                    }
                }
                .reversed()
            returns.forEach { (returnIndex, register) ->
                getter.addInstructions(
                    returnIndex,
                    """
                        invoke-static/range { v$register .. v$register }, $MORPHE_SETTINGS_CLASS->showReportTeaserOrFalse($BOXED_BOOLEAN)$BOXED_BOOLEAN
                        move-result-object v$register
                    """,
                )
            }
            if (returns.isNotEmpty()) {
                println("UI tweaks: gated AdvertDetails.getShouldShowDomotekaTeaser (${returns.size} returns).")
            }
        }
        MorpheSettingsRegistry.addSwitch(
            key = "avito_hide_report_upsell",
            title = "Скрыть отчёты Автотеки и Домотеки",
            summary = "Убрать блоки с предложением купить отчёт Автотеки или Домотеки со страниц объявлений",
            default = true,
            section = MorpheSettingsRegistry.Section.ADVERT,
            order = 60,
        )

        // --- Filter Beduin v2 offer cards (AdvertDetailsScenario.getBeduin) -----
        // Newer offer pages (Мотоциклы, Вакансии, Готовый бизнес, A/B Авто, ...)
        // render via server-driven Beduin v2 JSON instead of legacy AdvertDetails.
        // Route AdvertDetailsScenario.getBeduin() through BeduinOfferFilter so the
        // same offer-page toggles (credit/installments, ask-seller, journal,
        // recommendations, expand-description) apply uniformly on Beduin cards.
        val beduinFilterClass = mutableClassDefByOrNull(BEDUIN_OFFER_FILTER_CLASS)
            ?: throw PatchException("UI tweaks: $BEDUIN_OFFER_FILTER_CLASS not found")
        val uiTweaksFlag = beduinFilterClass.methods.firstOrNull {
            it.name == "isUiTweaksPatched" && it.parameterTypes.isEmpty()
        } ?: throw PatchException("UI tweaks: $BEDUIN_OFFER_FILTER_CLASS->isUiTweaksPatched() not found")
        uiTweaksFlag.addInstructions(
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
            ?: throw PatchException("UI tweaks: AdvertDetailsScenario.getBeduin() not found")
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
            throw PatchException("UI tweaks: AdvertDetailsScenario.getBeduin() has no object return")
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
        println("UI tweaks: gated Beduin v2 offer cards in AdvertDetailsScenario.getBeduin() (${beduinReturns.size} returns).")

        // --- Expand offer descriptions by default -------------------------------
        // Every "Читать далее" description block hands its collapse threshold to
        // ExpandablePanelLayout.setCollapsedLineCount(Integer). Route that count
        // through expandedLineCount(): when the toggle is on it returns an
        // effectively-unlimited value, so the panel never truncates and the
        // read-more handle stays hidden. Re-evaluated on each (re)bind — no restart.
        val collapsedLinesSetter = ExpandablePanelCollapsedLinesFingerprint.methodOrNull
        if (collapsedLinesSetter == null) {
            throw PatchException("UI tweaks: ExpandablePanelLayout.setCollapsedLineCount not found")
        } else {
            collapsedLinesSetter.addInstructions(
                0,
                """
                    invoke-static {p1}, $MORPHE_SETTINGS_CLASS->expandedLineCount($INTEGER)$INTEGER
                    move-result-object p1
                """,
            )
            MorpheSettingsRegistry.addSwitch(
                key = "avito_expand_description",
                title = "Разворачивать описание",
                summary = "Показывать полное описание объявления без кнопки «Читать далее»",
                default = true,
                section = MorpheSettingsRegistry.Section.ADVERT,
                order = 10,
            )
            println("UI tweaks: gated ExpandablePanelLayout collapsed-line count behind avito_expand_description.")
        }

        // --- Hide the complete recommendations block on offer pages ------------
        // AdvertAsyncComplementaryPresenter starts the recommendation request when
        // an AdvertDetails is loaded. Returning before that launch keeps its item
        // flow empty, so the title, filter chips and carousel are all omitted
        // without a blank section or unnecessary network work.
        val recommendationsLoader = OfferRecommendationsLoadFingerprint.methodOrNull
        if (recommendationsLoader == null) {
            throw PatchException("UI tweaks: offer recommendations loader not found")
        } else {
            recommendationsLoader.addInstructionsWithLabels(
                0,
                """
                    invoke-static {}, $MORPHE_SETTINGS_CLASS->hideOfferRecommendations()Z
                    move-result v0
                    if-eqz v0, :stock
                    return-void
                """,
                ExternalLabel("stock", recommendationsLoader.getInstruction(0)),
            )
            MorpheSettingsRegistry.addSwitch(
                key = "avito_hide_offer_recommendations",
                title = "Скрыть рекомендации",
                summary = "Убрать блок «Рекомендации» со страницы объявления",
                default = true,
                section = MorpheSettingsRegistry.Section.ADVERT,
                order = 40,
            )
            println("UI tweaks: gated the offer recommendations loader behind the toggle.")
        }

        // --- Hide the Avi assistant tab in the bottom navigation ----------------
        // Route the Avi tab's field loads through aviTabOrNull so the toggle
        // controls whether it is dropped (null) or kept.
        val navigationTabClass = classDefByOrNull(NAVIGATION_TAB)
        val aiTabFields = navigationTabClass?.methods
            ?.firstOrNull { it.name == "<clinit>" }
            ?.let { method ->
                val instructions = method.implementation?.instructions?.toList().orEmpty()
                buildSet {
                    instructions.forEachIndexed { index, instruction ->
                        if (instruction.stringReferenceOrNull() !in AVI_TAB_NAMES) return@forEachIndexed

                        instructions
                            .drop(index + 1)
                            .take(16)
                            .firstNotNullOfOrNull { candidate ->
                                val reference = candidate.fieldReferenceOrNull() ?: return@firstNotNullOfOrNull null
                                reference.takeIf {
                                    candidate.opcode == Opcode.SPUT_OBJECT &&
                                        it.definingClass == NAVIGATION_TAB &&
                                        it.type == NAVIGATION_TAB
                                }?.name
                            }
                            ?.let(::add)
                    }
                }
            }
            .orEmpty()

        if (aiTabFields.isEmpty()) {
            throw PatchException("UI tweaks: Avi navigation tab fields not found")
        }

        var patchedReferences = 0

        classDefForEach { classDef ->
            // No package filter: the nav builder is repackaged differently per
            // release (`com/avito/android/bottom_navigation/...` on older builds vs
            // `qr/y` on 227.0). The structural signature — a method taking a
            // BottomNavigationSpace and reading the Avi NavigationTab fields — is
            // distinctive; the cheap param check short-circuits the scan.
            if (classDef.methods.none { it.usesBottomNavigationSpace() && it.hasFieldReference(aiTabFields) }) {
                return@classDefForEach
            }

            mutableClassDefBy(classDef).methods.forEach { method ->
                if (!method.usesBottomNavigationSpace()) return@forEach

                val instructions = method.instructionsOrNull?.toList() ?: return@forEach
                val targets = buildList {
                    instructions.forEachIndexed { index, instruction ->
                        if (instruction.opcode != Opcode.SGET_OBJECT) return@forEachIndexed
                        val reference = instruction.fieldReferenceOrNull() ?: return@forEachIndexed
                        if (reference.definingClass != NAVIGATION_TAB || reference.name !in aiTabFields) {
                            return@forEachIndexed
                        }
                        val register = (instruction as? OneRegisterInstruction)?.registerA
                            ?: return@forEachIndexed
                        add(index to register)
                    }
                }

                targets.sortedByDescending { it.first }.forEach { (index, register) ->
                    val invoke = if (register <= 15) {
                        "invoke-static {v$register}"
                    } else {
                        "invoke-static/range {v$register .. v$register}"
                    }
                    method.addInstructions(
                        index + 1,
                        """
                            $invoke, $MORPHE_SETTINGS_CLASS->aviTabOrNull(Ljava/lang/Object;)Ljava/lang/Object;
                            move-result-object v$register
                            check-cast v$register, $NAVIGATION_TAB
                        """,
                    )
                    patchedReferences++
                }
            }
        }

        if (patchedReferences == 0) {
            throw PatchException("UI tweaks: Avi bottom-navigation references not found")
        }

        // Restart-required: the bottom nav is assembled once at startup.
        MorpheSettingsRegistry.addSwitch(
            key = "avito_hide_avi_tab",
            title = "Скрыть вкладку Avi",
            summary = "Убрать кнопку ИИ-ассистента из нижней навигации",
            default = true,
            restartRequired = true,
            section = MorpheSettingsRegistry.Section.NAVIGATION,
            order = 20,
        )
        println("UI tweaks: gated $patchedReferences Avi tab references behind the toggle.")
    }
}
