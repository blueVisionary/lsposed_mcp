plugins { alias(libs.plugins.agp.lib) }

android {
    buildFeatures { aidl = true }

    buildTypes { release { isMinifyEnabled = false } }

    namespace = "org.matrix.frame.managerservice"
}

dependencies { api(libs.rikkax.parcelablelist) }
