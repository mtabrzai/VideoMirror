plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.videomirror.tv"
    defaultConfig.applicationId = "com.videomirror.tv"
}

dependencies {
    implementation(project(":rtc"))
    implementation(project(":shared"))
    implementation(libs.androidx.activity)
    implementation(libs.zxing)
}
