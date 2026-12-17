plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.astravpn.admin"
    compileSdk = 34

    defaultConfig {
        minSdk = 26
        targetSdk = 34
        versionCode = 12
        versionName = "2.5.0"
    }

    // Match the client APK: the Commercial Admin edition must know the production
    // control plane on first launch, while still allowing an operator override.
    val bakedControlPlane = (project.findProperty("astraControlPlaneUrl") as String?)?.trim().orEmpty()

    /**
     * demo       → `com.astravpn.admin`      ("AstraVPN Admin Lab")   — keeps Live Cloud Demo + offline demo cluster
     * commercial → `com.astravpn.pro.admin`  ("AstraVPN Admin")       — clean, production-only owner console
     */
    flavorDimensions += "edition"

    productFlavors {
        create("demo") {
            dimension = "edition"
            applicationId = "com.astravpn.admin"
            versionNameSuffix = "-lab"
            manifestPlaceholders["appLabel"] = "AstraVPN Admin Lab"
            // Lab edition ships its own violet/cyan + «LAB» adaptive icon (src/demo/res)
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher_lab"
            manifestPlaceholders["appIconRound"] = "@mipmap/ic_launcher_lab_round"
            buildConfigField("boolean", "IS_COMMERCIAL", "false")
            buildConfigField(
                "String",
                "DEFAULT_CONTROL_PLANE_URL",
                "\"${bakedControlPlane.ifBlank { "https://astravpn79.duckdns.org" }}\""
            )
        }
        create("commercial") {
            dimension = "edition"
            applicationId = "com.astravpn.pro.admin"
            manifestPlaceholders["appLabel"] = "AstraVPN Admin"
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"
            manifestPlaceholders["appIconRound"] = "@mipmap/ic_launcher_round"
            buildConfigField("boolean", "IS_COMMERCIAL", "true")
            buildConfigField(
                "String",
                "DEFAULT_CONTROL_PLANE_URL",
                "\"${bakedControlPlane.ifBlank { "https://astravpn79.duckdns.org" }}\""
            )
        }
    }

    signingConfigs {
        val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
        if (!ksPath.isNullOrBlank()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "astravpn123"
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "astravpn"
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: "astravpn123"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
            signingConfig = if (!ksPath.isNullOrBlank()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
