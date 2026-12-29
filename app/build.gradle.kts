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
        // 版本号对齐官方计算器套件 6.0.940.0
        versionCode = 6000940
        versionName = "6.0.940.0"

        // 仅保留中英文资源，减小安装包体积（离线网页语言包同样只内置 zh-CN/zh-TW/en）
        resourceConfigurations += listOf("zh", "en")
    }

    signingConfigs {
        create("release") {
            storeFile = file("../keystore/geogebra-suite.jks")
            storePassword = "geogebra123"
            keyAlias = "geogebra"
            keyPassword = "geogebra123"
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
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

    buildFeatures {
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.12.2")
    implementation("com.google.android.material:material:1.13.0")
}
