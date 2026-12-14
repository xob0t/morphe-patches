package app.wildberries.patches.adult

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch

private object PermanentSnippetBlurFingerprint : Fingerprint(
    definingClass = "Lru/wildberries/catalogcommon/domain/usecase/HasPermanentSnippetBlurUseCase;",
    name = "isFeatureAvailable",
    returnType = "Z",
    parameters = listOf("Lru/wildberries/language/CountryCode;"),
)

@Suppress("unused")
val disableAdultContentRestrictionsPatch = bytecodePatch(
    name = "Disable Wildberries adult content restrictions",
    description = "Disables Belarus-specific permanent hiding of adult product images. " +
        "Delivery addresses and ordinary age confirmation are unchanged.",
    default = false,
) {
    compatibleWith(
        Compatibility(
            name = "Wildberries",
            packageName = "com.wildberries.ru",
            apkFileType = ApkFileType.APK,
            appIconColor = 0xA73AFD,
            targets = listOf(
                AppTarget(version = "7.8.3002", versionCode = 10061085, minSdk = 26),
            ),
        ),
    )

    execute {
        val method = PermanentSnippetBlurFingerprint.methodOrNull
            ?: throw PatchException("Wildberries adult-content gate not found.")
        method.addInstructions(
            0,
            """
                const/4 v0, 0x0
                return v0
            """,
        )
    }
}
