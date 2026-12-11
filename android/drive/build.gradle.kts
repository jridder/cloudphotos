import java.util.Properties

// "iCloud Drive": puts iCloud Drive in the Files app under its own name.
// It's a front for Cloud Photos (../app), which holds the sign-in and
// does the work (DriveService.kt).
plugins {
    id("com.android.application")
}

// APKs are named after the app (iCloudDrive-release.apk), not app-release.apk.
base {
    archivesName = "iCloudDrive"
}

// Release builds are signed with the key named in
// ~/.config/android-signing/cloudphotos-release.properties (storeFile,
// storePassword, keyAlias, keyPassword), or the file CLOUDPHOTOS_SIGNING
// points to. Cloud Photos and iCloud Drive must share it: Cloud Photos'
// drive service only lets in apps signed with its own key. Without the
// file, release builds fall back to the debug key.
val releaseSigning = Properties().apply {
    val file = File(
        System.getenv("CLOUDPHOTOS_SIGNING")
            ?: "${System.getProperty("user.home")}/.config/android-signing/cloudphotos-release.properties"
    )
    if (file.exists()) file.inputStream().use(::load)
}

android {
    namespace = "com.jridder.iclouddrive"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "com.jridder.iclouddrive"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        if (!releaseSigning.isEmpty) {
            create("release") {
                storeFile = file(releaseSigning.getProperty("storeFile"))
                storePassword = releaseSigning.getProperty("storePassword")
                keyAlias = releaseSigning.getProperty("keyAlias")
                keyPassword = releaseSigning.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
