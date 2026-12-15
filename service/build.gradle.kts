plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.langtou.service"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.langtou"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    // 依赖 :api 拿生成好的 binder 桩，不重复声明 AIDL：
    // 两处生成会让服务与客户端拿到不同的 descriptor，握手直接失败。
    buildFeatures { aidl = true }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation(project(":api"))
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.junit)
}
