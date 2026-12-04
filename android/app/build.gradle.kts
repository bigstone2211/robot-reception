plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.robotkiosk"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.robotkiosk"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    // 発券機の画面（kiosk.html など）は、リポジトリ直下の public/ をそのままアプリに同梱する
    sourceSets {
        getByName("main") {
            assets.srcDir("../../public")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.zxing.core)
    implementation(libs.usb.serial)
}
