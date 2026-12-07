import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingPropsFile = rootProject.file("keystore/signing.properties")
    .takeIf { it.isFile }
    ?: rootProject.file("signing.properties")
val signingProps = Properties().apply {
    if (signingPropsFile.isFile) {
        signingPropsFile.inputStream().use { load(it) }
    }
}

fun signingProp(key: String, envKey: String): String =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: signingProps.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: ""

val releaseStoreFile = rootProject.file(
    signingProp("storeFile", "SSX_STORE_FILE").ifEmpty { "keystore/release.jks" }
)
val hasReleaseSigning = releaseStoreFile.isFile &&
    signingProp("storePassword", "SSX_STORE_PASSWORD").isNotBlank() &&
    signingProp("keyAlias", "SSX_KEY_ALIAS").isNotBlank()

val gitCommitCount: Int = runCatching {
    providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }
        .standardOutput.asText.get().trim().toIntOrNull()
}.getOrNull() ?: 1

val baseReleaseName: String =
    System.getenv("SSX_VERSION_NAME")?.trim()?.removePrefix("v")?.takeIf { it.isNotEmpty() }
        ?: rootProject.findProperty("releaseName")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        ?: "1.0.0"

val computedVersionCode: Int =
    System.getenv("SSX_VERSION_CODE")?.toIntOrNull() ?: gitCommitCount

val requestedAbis: List<String> = (
    findProperty("ssxAbis")?.toString()
        ?: System.getenv("SSX_ABIS")
        ?: "arm64-v8a"
    ).split(",").map { it.trim() }.filter { it.isNotEmpty() }

android {
    namespace = "io.github.twtwilight.sponsorskipper"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.twtwilight.sponsorskipper"
        minSdk = 26
        targetSdk = 35
        versionCode = computedVersionCode
        versionName = baseReleaseName
        buildConfigField("String", "RELEASE_NAME", "\"$baseReleaseName\"")

        ndk {
            abiFilters += requestedAbis
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = signingProp("storePassword", "SSX_STORE_PASSWORD")
                keyAlias = signingProp("keyAlias", "SSX_KEY_ALIAS")
                keyPassword = signingProp("keyPassword", "SSX_KEY_PASSWORD")
                    .ifEmpty { signingProp("storePassword", "SSX_STORE_PASSWORD") }
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Compress .so inside APK (~22 MB saved) and extract to nativeLibraryDir at install time
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/*.version",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
                "kotlin/**",
                "DebugProbesKt.bin",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    implementation("org.luckypray:dexkit:2.3.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
