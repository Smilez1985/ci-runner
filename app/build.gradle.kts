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
        versionCode = 2
        versionName = "0.2.0"
    }

    // STABILE SIGNATUR (23.12.2026): ohne signingConfig nimmt Gradle je Lauf
    // den frisch erzeugten Debug-Schluessel des CI-Rechners -- jeder neue APK
    // hatte eine andere Signatur und liess sich nicht ueber die installierte
    // Fassung legen (INSTALL_FAILED_UPDATE_INCOMPATIBLE). Dieser Schluessel
    // liegt im Repo (Debug-Qualitaet, kein Geheimnis) und bleibt gleich.
    signingConfigs {
        create("stable") {
            storeFile = rootProject.file("signing/ci-runner.jks")
            storePassword = "cirunner"
            keyAlias = "cirunner"
            keyPassword = "cirunner"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("stable")
        }
        getByName("release") {
            isMinifyEnabled = false
        }
    }
}
