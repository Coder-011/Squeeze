plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.squeeze"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "app.squeeze"
        minSdk = 33
        targetSdk = 37
        versionCode = 4
        versionName = "1.3"
    }
    val keystore = System.getenv("KEYSTORE_PATH")
    signingConfigs {
        if (!keystore.isNullOrEmpty()) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
    }
    buildTypes { release { signingConfig = signingConfigs.findByName("release") } }
    buildFeatures { compose = true }
    lint { checkReleaseBuilds = false }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.media3:media3-transformer:1.11.1")
    implementation("androidx.heifwriter:heifwriter:1.2.0")
}
