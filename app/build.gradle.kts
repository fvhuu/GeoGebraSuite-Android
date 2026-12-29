plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.geogebra.suite.offline"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.geogebra.suite.offline"
        minSdk = 24
        targetSdk = 36
        versionCode = 6000940
        versionName = "6.0.940.0"
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("keystore/geogebra-suite.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "geogebra123"
            keyAlias = System.getenv("KEY_ALIAS") ?: "geogebra"
            keyPassword = System.getenv("KEY_PASSWORD") ?: "geogebra123"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    androidResources {
        // 保留原始资源文件名（assets 内的 suite 资源由脚本生成）
        noCompress += listOf("ggb", "ggs", "ggt", "woff", "woff2", "ttf", "otf", "ico")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
}
