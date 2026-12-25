plugins {
    id("com.android.application")
}

android {
    namespace = "com.snapvision.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.snapvision.app"
        minSdk = 21
        targetSdk = 35
        versionCode = 20
        versionName = "0.2.15"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
