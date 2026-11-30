plugins { alias(libs.plugins.android.application) }

android {
    namespace = "io.github.user4ooksk.stopcard.fixtures"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.user4ooksk.stopcard.test"
        minSdk = 37
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }
    flavorDimensions += "role"
    productFlavors {
        val labels = mapOf("a" to "A", "b" to "B", "c" to "C", "sharedA" to "Shared A", "sharedB" to "Shared B")
        for ((role, label) in labels) create(role) {
            dimension = "role"
            applicationIdSuffix = ".${role.lowercase()}"
            manifestPlaceholders["probeLabel"] = "Stop Card Test $label"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Fixtures expose deliberate cross-app test components. Ship only the clearly labelled debug APKs.
androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) { it.enable = false }
