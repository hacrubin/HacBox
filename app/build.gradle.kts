import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val releaseSigningProperties = Properties().apply {
    val signingFile = rootProject.file("release-signing.properties")
    if (signingFile.isFile) {
        signingFile.inputStream().use { load(it) }
    }
}
fun releaseSigningValue(name: String): String? =
    System.getenv(name)?.takeIf { it.isNotBlank() }
        ?: releaseSigningProperties.getProperty(name)?.takeIf { it.isNotBlank() }

val releaseKeystoreFile = releaseSigningValue("KEYSTORE_PATH")?.let { rootProject.file(it) }
val releaseStorePassword = releaseSigningValue("KEYSTORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("KEY_PASSWORD")

val validateReleaseSigning by tasks.registering {
    group = "verification"
    description = "Require a persistent signing key for every release build."
    doLast {
        check(releaseKeystoreFile?.isFile == true &&
            releaseStorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null) {
            "Release signing is required. Set KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS and " +
                "KEY_PASSWORD via environment variables or root release-signing.properties. " +
                "Use the same keystore for all releases; debug signing cannot provide stable upgrades."
        }
    }
}

val singBoxVersionFromGoMod: String = run {
    val goMod = rootProject.file("libcore/go.mod")
    if (goMod.isFile) {
        goMod.useLines { lines ->
            lines.firstOrNull { it.trim().startsWith("github.com/sagernet/sing-box ") }
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.getOrNull(1)
                ?.removePrefix("v")
        }
    } else {
        null
    }
} ?: "1.14.6"

android {
    namespace = "com.hacrubin.hacbox"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hacrubin.hacbox"
        minSdk = 26
        targetSdk = 35
        versionCode = providers.gradleProperty("versionCode").get().toInt()
        versionName = providers.gradleProperty("versionName").get()
        buildConfigField("String", "SING_BOX_VERSION", "\"$singBoxVersionFromGoMod\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        create("release") {
            storeFile = releaseKeystoreFile
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    buildTypes {
        debug {
            if (providers.gradleProperty("releaseSignedDebug").orNull == "true") {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // Compress arm64 libhacboxcore.so (~70 MB raw -> ~23 MB DEFLATE) for direct APK / OTA
            // distribution while keeping 16 KB ELF page alignment intact inside the shared library.
            useLegacyPackaging = true
        }
    }
}

tasks.configureEach {
    if (name == "preReleaseBuild" || (name == "preDebugBuild" && providers.gradleProperty("releaseSignedDebug").orNull == "true")) {
        dependsOn(validateReleaseSigning)
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.datastore.preferences)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.snakeyaml)
    implementation(libs.haze.android)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    debugImplementation(libs.androidx.ui.tooling)
}
