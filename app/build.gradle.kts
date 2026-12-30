plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.tvproxy.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tvproxy.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions += "core"

    productFlavors {
        create("singbox") {
            dimension = "core"
            applicationIdSuffix = ".singbox"
            versionNameSuffix = "-singbox"
            buildConfigField("String", "CORE_TYPE", "\"singbox\"")
            buildConfigField("String", "CORE_DISPLAY_NAME", "\"Sing-box\"")
            buildConfigField("String", "CONFIG_FORMAT", "\"json\"")
            manifestPlaceholders["fgsSubtype"] = "sing_box_vpn_proxy"
        }

        create("mihomo") {
            dimension = "core"
            applicationIdSuffix = ".mihomo"
            versionNameSuffix = "-mihomo"
            buildConfigField("String", "CORE_TYPE", "\"mihomo\"")
            buildConfigField("String", "CORE_DISPLAY_NAME", "\"Mihomo\"")
            buildConfigField("String", "CONFIG_FORMAT", "\"yaml\"")
            manifestPlaceholders["fgsSubtype"] = "mihomo_vpn_proxy"
        }
    }

    sourceSets {
        getByName("singbox") {
            java.setSrcDirs(listOf("src/singbox/java"))
            res.setSrcDirs(listOf("src/singbox/res"))
            jniLibs.setSrcDirs(listOf("src/singbox/jniLibs"))
        }
        getByName("mihomo") {
            java.setSrcDirs(listOf("src/mihomo/java"))
            res.setSrcDirs(listOf("src/mihomo/res"))
            jniLibs.setSrcDirs(listOf("src/mihomo/jniLibs"))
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

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // 公共本地依赖（仅放置与内核无关的通用 jar/aar）
    implementation(fileTree(mapOf("dir" to "libs/common", "include" to listOf("*.jar", "*.aar"))))

    // Sing-box 专属核心依赖（仅 singbox flavor 编译打包：将 libbox.aar 置于 app/src/singbox/libs/）
    "singboxImplementation"(
        fileTree(mapOf("dir" to "src/singbox/libs", "include" to listOf("*.jar", "*.aar")))
    )

    // Mihomo 专属核心依赖（仅 mihomo flavor 编译打包：将 mihomo.aar / libclash.aar 置于 app/src/mihomo/libs/）
    "mihomoImplementation"(
        fileTree(mapOf("dir" to "src/mihomo/libs", "include" to listOf("*.jar", "*.aar")))
    )

    // Core Android & Lifecycle
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    // Jetpack Compose BOM & TV Material3
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.tv:tv-material:1.0.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // OkHttp for sing-box Clash API REST + WebSocket (127.0.0.1:9090)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Lightweight local HTTP server for LAN config & split-tunneling Web UI
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // QR Code generation for TV screen
    implementation("com.google.zxing:core:3.5.3")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
