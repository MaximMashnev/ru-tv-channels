import java.util.Properties

plugins {
    id("com.android.application")
}

val keystoreProps = Properties()
val keystorePropsFile = rootProject.file("keystore/keystore.properties")
if (keystorePropsFile.exists()) {
    keystorePropsFile.inputStream().use { keystoreProps.load(it) }
}

val envKsFile = System.getenv("KEYSTORE_FILE")
val envKsPass = System.getenv("KEYSTORE_PASS")
val envKeyAlias = System.getenv("KEY_ALIAS")
val envKeyPass = System.getenv("KEY_PASS")

val relStorePath = envKsFile?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty("storeFile")
val relStorePass = envKsPass?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty("storePassword")
val relKeyAlias = envKeyAlias?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty("keyAlias")
val relKeyPass = envKeyPass?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty("keyPassword")
val hasReleaseSigning = !relStorePath.isNullOrBlank()
        && !relStorePass.isNullOrBlank()
        && !relKeyAlias.isNullOrBlank()
        && !relKeyPass.isNullOrBlank()
        && rootProject.file(relStorePath).exists()

android {
    namespace = "com.faizi.tvchannels"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rustv.tvchannels"
        minSdk = 19
        targetSdk = 28
        versionCode = 14
        versionName = "1.7.1-ru"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(relStorePath!!)
                storePassword = relStorePass
                keyAlias = relKeyAlias
                keyPassword = relKeyPass
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
}
