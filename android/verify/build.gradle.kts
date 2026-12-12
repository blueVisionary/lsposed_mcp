plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.vector.mapsverify"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.vector.mapsverify"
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

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
}
