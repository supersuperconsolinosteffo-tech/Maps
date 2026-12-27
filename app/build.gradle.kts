import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.maps.navigator"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.maps.navigator"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = false
        }

        val mapStyleUrl = providers.gradleProperty("MAP_STYLE_URL")
            .getOrElse("https://tiles.openfreemap.org/styles/liberty")
        val darkMapStyleUrl = providers.gradleProperty("DARK_MAP_STYLE_URL")
            .getOrElse("https://tiles.openfreemap.org/styles/dark")
        val photonBaseUrl = providers.gradleProperty("PHOTON_BASE_URL")
            .getOrElse("https://photon.komoot.io/api/")
        val osrmBaseUrl = providers.gradleProperty("OSRM_BASE_URL")
            .getOrElse("https://router.project-osrm.org")

        // Road intelligence. The TomTom key is supplied at build time (gradle property or env var)
        // and is never committed. Without it, the traffic layer reports "not configured".
        val tomTomApiKey = providers.gradleProperty("TOMTOM_API_KEY")
            .orElse(providers.environmentVariable("TOMTOM_API_KEY"))
            .getOrElse("")
        val overpassBaseUrl = providers.gradleProperty("OVERPASS_BASE_URL")
            .getOrElse("https://overpass.private.coffee/api/interpreter")

        buildConfigField("String", "TOMTOM_API_KEY", "\"$tomTomApiKey\"")
        buildConfigField("String", "DEFAULT_OVERPASS_BASE_URL", "\"$overpassBaseUrl\"")
        buildConfigField("String", "DEFAULT_MAP_STYLE_URL", "\"$mapStyleUrl\"")
        buildConfigField("String", "DEFAULT_DARK_MAP_STYLE_URL", "\"$darkMapStyleUrl\"")
        buildConfigField("String", "DEFAULT_PHOTON_BASE_URL", "\"$photonBaseUrl\"")
        buildConfigField("String", "DEFAULT_OSRM_BASE_URL", "\"$osrmBaseUrl\"")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        disable += setOf("GradleDependency")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.maplibre.android.sdk)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
