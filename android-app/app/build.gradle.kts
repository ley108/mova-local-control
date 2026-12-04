plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mova.local"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mova.local"
        minSdk = 23
        targetSdk = 34
        versionCode = 22
        versionName = "6.22"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

// 不引入任何第三方依赖：UDP + AES + JSON 全部用系统自带的库，
// 保证在离线环境也能编译，且安装包极小。
