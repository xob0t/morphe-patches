package app.tbank.patches.shared

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal object Constants {
    const val PACKAGE_NAME = "com.idamob.tinkoff.android"

    val COMPATIBILITY_TBANK = Compatibility(
        name = "TBank",
        packageName = PACKAGE_NAME,
        apkFileType = ApkFileType.APK,
        appIconColor = 0xFFDD2D,
        targets = listOf(
            AppTarget(
                version = "8.9.1",
                versionCode = 13626,
                minSdk = 29,
            ),
            AppTarget(
                version = "8.8.1",
                versionCode = 13526,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.7.1",
                versionCode = 13463,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.7.0",
                versionCode = 13431,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.6.0",
                versionCode = 13408,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.4.2",
                versionCode = 13282,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.3.0",
                versionCode = 13196,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.2.3",
                versionCode = 13126,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.2.1",
                versionCode = 13085,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.1.0",
                versionCode = 12998,
                minSdk = 28,
            ),
            AppTarget(
                version = "8.0.0",
                versionCode = 12925,
                minSdk = 28,
            ),
            AppTarget(
                version = "7.40.1",
                versionCode = 12861,
                minSdk = 28,
            ),
            AppTarget(
                version = "7.39.0",
                versionCode = 12782,
                minSdk = 28,
            ),
        ),
    )
}
