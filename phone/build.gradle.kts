plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.videomirror.phone"
    // The id stays the one that version 1 had.
    defaultConfig.applicationId = "com.videomirror.remote"
}

dependencies {
    implementation(project(":rtc"))
    implementation(project(":shared"))
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core)
    implementation(libs.material)
    implementation(libs.zxing)
    testImplementation(libs.junit)
}
