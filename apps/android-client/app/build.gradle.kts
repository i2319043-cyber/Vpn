plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val releaseSigningConfigured = releaseKeystorePath != null &&
    !System.getenv("ANDROID_KEYSTORE_PASSWORD").isNullOrBlank() &&
    !System.getenv("ANDROID_KEY_ALIAS").isNullOrBlank() &&
    !System.getenv("ANDROID_KEY_PASSWORD").isNullOrBlank()

android {
    namespace = "com.astravpn.client"
    compileSdk = 34

    defaultConfig {
        minSdk = 26
        targetSdk = 34
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 65
        versionName = "2.10.29"
        // CI-only test builds may vary the displayed name, but must keep the production
        // versionCode so a later official APK can always replace the test APK.
        System.getenv("ASTRA_TEST_VERSION_NAME")?.takeIf { it.isNotBlank() }?.let { versionName = it }
    }

    /**
     * Two independent editions ship side-by-side on the same phone:
     *
     *  • demo       → `com.astravpn.client`  ("AstraVPN Lab")        — owner's Live Cloud Demo testbench
     *  • commercial → `com.astravpn.pro`     ("AstraVPN")            — clean customer build, no demo UI
     *
     * Distinct applicationIds + `${applicationId}.fileprovider` authorities mean all four APKs
     * (AstraVPN, AstraVPN Admin, AstraVPN Lab, AstraVPN Admin Lab) install simultaneously.
     */
    flavorDimensions += "edition"

    // Optional: bake the operator's production domain into the commercial APK.
    // Build with  -PastraControlPlaneUrl=https://vpn.example.com
    val bakedControlPlane = (project.findProperty("astraControlPlaneUrl") as String?)?.trim().orEmpty()

    productFlavors {
        create("demo") {
            dimension = "edition"
            applicationId = "com.astravpn.client"
            versionNameSuffix = "-lab"
            manifestPlaceholders["appLabel"] = "AstraVPN Lab"
            manifestPlaceholders["deepLinkScheme"] = "astravpn-lab"
            manifestPlaceholders["allowCleartextTraffic"] = "true"
            // Lab edition ships its own violet + «LAB» adaptive icon (src/demo/res)
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher_lab"
            manifestPlaceholders["appIconRound"] = "@mipmap/ic_launcher_lab_round"
            buildConfigField("boolean", "IS_COMMERCIAL", "false")
            buildConfigField("String", "DEFAULT_APP_TITLE", "\"AstraVPN Lab\"")
            // The Lab build is the owner's own testbed, so it ships pointed at the owner's
            // server, not at the throwaway CI demo stand. The demo server behind
            // live-demo-endpoint.json lives in GitHub Actions and is torn down when that job
            // finishes, so "connect to the cloud demo" reliably produced
            // "TLS 1.3 handshake: read tcp ..." — a dead address, not a broken VPN.
            buildConfigField(
                "String",
                "DEFAULT_CONTROL_PLANE_URL",
                "\"${bakedControlPlane.ifBlank { "https://astravpn79.duckdns.org" }}\""
            )
        }
        create("commercial") {
            dimension = "edition"
            applicationId = "com.astravpn.pro"
            manifestPlaceholders["appLabel"] = "AstraVPN"
            manifestPlaceholders["deepLinkScheme"] = "astravpn"
            manifestPlaceholders["allowCleartextTraffic"] = "false"
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"
            manifestPlaceholders["appIconRound"] = "@mipmap/ic_launcher_round"
            buildConfigField("boolean", "IS_COMMERCIAL", "true")
            buildConfigField("String", "DEFAULT_APP_TITLE", "\"AstraVPN\"")
            // First launch must be usable, not interrogative. A build with an empty default
            // opened straight onto «Укажите адрес сервера» — the customer had to be told a
            // hostname before the app could do anything. Ship the operator's own HTTPS
            // control plane instead; anyone else can still override it in «Профиль», and
            // `-PastraControlPlaneUrl=…` wins when a different domain is wanted.
            //
            // HTTPS, not http://IP:8080: the panel is fronted by Caddy with a real
            // certificate, so the first launch works on networks that block bare ports,
            // and nothing sensitive travels in clear text.
            buildConfigField(
                "String",
                "DEFAULT_CONTROL_PLANE_URL",
                "\"${bakedControlPlane.ifBlank { "https://astravpn79.duckdns.org" }}\""
            )
        }
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")!!
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")!!
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")!!
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

tasks.configureEach {
    // Gate only the final APK packaging tasks. Resource/manifest packaging tasks also
    // contain "Release" in their names and must remain runnable during unit tests.
    if (name.matches(Regex("package(Demo|Commercial)Release"))) {
        doFirst {
            if (!releaseSigningConfigured) {
                throw GradleException("Release APKs require protected keystore and password environment variables; debug/default signing is forbidden.")
            }
        }
    }
}

dependencies {
    // Compiled Go SDK bridge (`gomobile bind -target=android -o app/libs/astravpn.aar ./pkg/mobilecore`)
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // QR Code Scanner (Google Play Services Code Scanner - zero camera boilerplate)
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.06.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation(platform("androidx.compose:compose-bom:2024.06.00"))
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
