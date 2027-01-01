plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI exports these through GITHUB_ENV; local property overrides are also supported.
// An absent STORE_FILE leaves release unsigned and does not affect debug builds.
val signingStoreFile = System.getenv("STORE_FILE")
    ?: providers.gradleProperty("STORE_FILE").orNull
val signingStorePassword = System.getenv("STORE_PASSWORD")
    ?: providers.gradleProperty("STORE_PASSWORD").orNull
val signingKeyAlias = System.getenv("KEY_ALIAS")
    ?: providers.gradleProperty("KEY_ALIAS").orNull
val signingKeyPassword = System.getenv("KEY_PASSWORD")
    ?: providers.gradleProperty("KEY_PASSWORD").orNull

android {
    namespace = "com.deltadeck.manager"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.deltadeck.manager"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            if (signingStoreFile != null) {
                storeFile = file(signingStoreFile)
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (signingStoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3") // 1.3.1 via the BOM
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}
