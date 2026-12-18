plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

/**
 * Release signing is opt-in via env vars (MORPH_KEYSTORE_FILE etc.). Without them — the normal
 * local workflow — release builds use the debug key so the installed app updates in place.
 */
val signing: Map<String, String>? = System.getenv("MORPH_KEYSTORE_FILE")?.let { file ->
    mapOf(
        "storeFile" to file,
        "storePassword" to System.getenv("MORPH_KEYSTORE_PASSWORD").orEmpty(),
        "keyAlias" to (System.getenv("MORPH_KEY_ALIAS") ?: "morph"),
        "keyPassword" to System.getenv("MORPH_KEYSTORE_PASSWORD").orEmpty(),
    )
}

// The version lives in gradle.properties (morphyVersion). Release builds (scripts/release.sh) pass
// -PversionCode=yyMMddNN -PversionName=<morphyVersion>-nightly.yyyyMMdd.N; plain builds are "<morphyVersion>-dev".
val morphyVersion = findProperty("morphyVersion") as String
val morphyVersionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1
val morphyVersionName = (findProperty("versionName") as String?) ?: "$morphyVersion-dev"
val hostSignerSha256 = (findProperty("hostSignerSha256") as String?)
    ?: "46862024024f79e8dafd3b4b99cf5edfbe9be919af21e7530cf33efbdc9b2c15,68cb3bb628967abc6c7c083e2ade62e683e0f54661ec4247dcf61bbeddcd668d"

android {
    namespace = "bhupendra.morphy"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "bhupendra.morphy"
        // Android 16+ only: Morphy leans on recent platform APIs (assistant role, Live audio, accessibility screenshots).
        minSdk = 36
        targetSdk = 37
        versionCode = morphyVersionCode
        versionName = morphyVersionName
        manifestPlaceholders["hostSignerSha256"] = hostSignerSha256
    }

    signingConfigs {
        if (signing != null) create("release") {
            storeFile = file(signing.getValue("storeFile"))
            storePassword = signing["storePassword"]
            keyAlias = signing["keyAlias"]
            keyPassword = signing["keyPassword"]
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3Api",
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "androidx.compose.foundation.layout.ExperimentalLayoutApi",
        )
    }
}

dependencies {
    implementation(project(":core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.graphics.shapes)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.extended)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
}

composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("app/compose-stability.conf"))
    // `./gradlew :app:assembleRelease -PcomposeReports` writes stability reports to app/build/compose
    if (providers.gradleProperty("composeReports").isPresent) {
        reportsDestination = layout.buildDirectory.dir("compose")
        metricsDestination = layout.buildDirectory.dir("compose")
    }
}
