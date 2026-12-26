package app.avito.patches.shared

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal object Constants {
    const val PACKAGE_NAME = "com.avito.android"

    val COMPATIBILITY_AVITO = Compatibility(
        name = "Avito",
        packageName = PACKAGE_NAME,
        apkFileType = ApkFileType.APK,
        appIconColor = 0x00AAFF,
        targets = listOf(
            AppTarget(
                version = "240.0",
                versionCode = 3695,
                minSdk = 28,
            ),
            AppTarget(
                version = "239.1",
                versionCode = 3684,
                minSdk = 28,
            ),
            AppTarget(
                version = "238.5",
                versionCode = 3653,
                minSdk = 28,
            ),
            AppTarget(
                version = "238.0",
                versionCode = 3646,
                minSdk = 28,
            ),
            AppTarget(
                version = "237.5",
                versionCode = 3630,
                minSdk = 28,
            ),
            AppTarget(
                version = "236.6",
                versionCode = 3615,
                minSdk = 28,
            ),
            AppTarget(
                version = "236.1",
                versionCode = 3600,
                minSdk = 28,
            ),
            AppTarget(
                version = "235.5",
                versionCode = 3587,
                minSdk = 28,
            ),
            AppTarget(
                version = "235.1",
                versionCode = 3581,
                minSdk = 28,
            ),
            AppTarget(
                version = "234.5",
                versionCode = 3561,
                minSdk = 28,
            ),
            AppTarget(
                version = "234.0",
                versionCode = 3556,
                minSdk = 28,
            ),
            AppTarget(
                version = "233.5",
                versionCode = 3548,
                minSdk = 28,
            ),
            AppTarget(
                version = "233.1",
                versionCode = 3541,
                minSdk = 28,
            ),
            AppTarget(
                version = "232.0",
                versionCode = 3517,
                minSdk = 28,
            ),
            AppTarget(
                version = "231.5",
                versionCode = 3502,
                minSdk = 28,
            ),
            AppTarget(
                version = "231.0",
                versionCode = 3489,
                minSdk = 28,
            ),
            AppTarget(
                version = "230.5",
                versionCode = 3476,
                minSdk = 28,
            ),
            AppTarget(
                version = "230.0",
                versionCode = 3472,
                minSdk = 28,
            ),
            AppTarget(
                version = "229.1",
                versionCode = 3444,
                minSdk = 28,
            ),
        ),
    )
}
