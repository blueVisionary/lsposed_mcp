plugins {
    id("com.android.application")
}

android {
    namespace = "dev.runtime.service"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.runtime.service"
        minSdk = 27
        targetSdk = 35
    }

    buildTypes {
        getByName("release") { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
