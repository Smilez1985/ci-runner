plugins {
    id("com.android.application")
}

android {
    namespace = "org.cirunner.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.cirunner.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }
}
