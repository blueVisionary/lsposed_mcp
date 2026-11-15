plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.lsposedmcp.probe"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.lsposedmcp.probe"
        minSdk = 27
        targetSdk = 35
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
