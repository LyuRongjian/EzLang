plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.langtou.api"
    compileSdk = 36

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
    }

    // AIDL 是本模块存在的理由：契约必须由构建生成，不能手写 Proxy。
    buildFeatures { aidl = true }
}

dependencies {
    implementation(libs.androidx.core.ktx)
}
