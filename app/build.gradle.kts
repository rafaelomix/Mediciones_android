plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.navartek.mediciones"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.navartek.mediciones"
        minSdk = 26
        targetSdk = 34
        // Cada compilación en GitHub sube la versión sola (número de ejecución)
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        // Dirección de la web de mediciones (se puede cambiar dentro de la app)
        buildConfigField("String", "URL_WEB", "\"https://mediciones.navartek.com/\"")
    }

    signingConfigs {
        create("firma") {
            storeFile = file("firma.jks")
            storePassword = "navartek2026"
            keyAlias = "mediciones"
            keyPassword = "navartek2026"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("firma")
        }
        debug {
            signingConfig = signingConfigs.getByName("firma")
        }
    }
    buildFeatures { buildConfig = true }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
}
