package app.ozon.patches.adult

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch

private const val ADULT_STATE_CLASS = "Lru/ozon/app/android/storage/adult/AdultStateImpl;"

private object AdultStateFingerprint : Fingerprint(
    definingClass = ADULT_STATE_CLASS,
    name = "isUserAnAdult",
    returnType = "Z",
    parameters = emptyList(),
)

private object ClearAdultStateFingerprint : Fingerprint(
    definingClass = ADULT_STATE_CLASS,
    name = "clear\$lambda\$1",
    returnType = "V",
    parameters = listOf(ADULT_STATE_CLASS),
)

@Suppress("unused")
val disableAdultContentRestrictionsPatch = bytecodePatch(
    name = "Disable Ozon adult content restrictions",
    description = "Disables state-dependent adult-product image blurring and confirmation prompts. " +
        "Delivery addresses and product requests are unchanged.",
    default = false,
) {
    compatibleWith(
        Compatibility(
            name = "Ozon",
            packageName = "ru.ozon.app.android",
            apkFileType = ApkFileType.APK,
            appIconColor = 0x005BFF,
            targets = listOf(
                AppTarget(version = "19.47.0", versionCode = 2736, minSdk = 26),
            ),
        ),
    )

    execute {
        val adultState = AdultStateFingerprint.methodOrNull
            ?: throw PatchException("Ozon adult-state getter not found.")
        val clearState = ClearAdultStateFingerprint.methodOrNull
            ?: throw PatchException("Ozon adult-state clear handler not found.")

        adultState.addInstructions(
            0,
            """
                const/4 v0, 0x1
                return v0
            """,
        )
        clearState.addInstructions(
            0,
            """
                iget-object v1, v1, $ADULT_STATE_CLASS->adultState:Lqt/a;
                sget-object v0, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;
                invoke-virtual {v1, v0}, Lqt/a;->onNext(Ljava/lang/Object;)V
                return-void
            """,
        )
    }
}
