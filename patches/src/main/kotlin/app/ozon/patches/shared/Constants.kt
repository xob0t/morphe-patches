package app.ozon.patches.shared

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal object Constants {
    const val PACKAGE_NAME = "ru.ozon.app.android"

    val COMPATIBILITY_OZON = Compatibility(
        name = "Ozon",
        packageName = PACKAGE_NAME,
        apkFileType = ApkFileType.APK,
        appIconColor = 0x005BFF,
        targets = listOf(
            AppTarget(
                version = "19.49.1",
                versionCode = 2740,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.48.1",
                versionCode = 2738,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.47.0",
                versionCode = 2736,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.46.0",
                versionCode = 2735,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.45.0",
                versionCode = 2733,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.44.0",
                versionCode = 2732,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.42.0",
                versionCode = 2730,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.41.0",
                versionCode = 2728,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.40.1",
                versionCode = 2727,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.40.0",
                versionCode = 2726,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.39.0",
                versionCode = 2725,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.38.2",
                versionCode = 2724,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.38.0",
                versionCode = 2721,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.37.0",
                versionCode = 2720,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.36.1",
                versionCode = 2719,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.36.0",
                versionCode = 2718,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.35.0",
                versionCode = 2717,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.34.0",
                versionCode = 2714,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.33.1",
                versionCode = 2712,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.32.0",
                versionCode = 2710,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.31.0",
                versionCode = 2706,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.30.0",
                versionCode = 2705,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.29.0",
                versionCode = 2700,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.28.0",
                versionCode = 2698,
                minSdk = 26,
            ),
            AppTarget(
                version = "19.27.0",
                versionCode = 2697,
                minSdk = 26,
            ),
        ),
    )
}
