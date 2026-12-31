import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.CommonExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
}

subprojects {
    tasks.withType<KotlinJvmCompile>().configureEach {
        compilerOptions.jvmTarget = JvmTarget.JVM_17
    }

    fun CommonExtension<*, *, *, *, *, *>.common() {
        compileSdk = 36
        // Android 7, which includes Fire TVs from Fire OS 6 on.
        defaultConfig.minSdk = 24
        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        lint {
            warningsAsErrors = false
            abortOnError = true
            checkDependencies = true
        }
    }

    plugins.withId("com.android.library") {
        extensions.configure<com.android.build.api.dsl.LibraryExtension> { common() }
    }

    plugins.withId("com.android.application") {
        extensions.configure<ApplicationExtension> {
            common()
            defaultConfig {
                // Google Play asks for 36 since August 2026. From 37 on, reaching devices on the
                // Wi-Fi needs the ACCESS_LOCAL_NETWORK permission, so ask for that before raising this.
                targetSdk = 36
                versionCode = providers.gradleProperty("appVersionCode").get().toInt()
                versionName = providers.gradleProperty("appVersion").get()
            }
            buildFeatures.buildConfig = true

            // Without a key the release build comes out unsigned. See docs/releasing.md.
            val keystore = providers.environmentVariable("VM_KEYSTORE").orNull
            if (!keystore.isNullOrEmpty()) {
                signingConfigs.create("release") {
                    storeFile = file(keystore)
                    storePassword = providers.environmentVariable("VM_KEYSTORE_PASSWORD").get()
                    keyAlias = "videomirror"
                    keyPassword = storePassword
                }
            }

            buildTypes {
                getByName("debug") {
                    // Phone emulators are x86_64.
                    ndk.abiFilters += listOf("x86_64", "arm64-v8a", "armeabi-v7a")
                }
                getByName("release") {
                    isMinifyEnabled = true
                    isShrinkResources = true
                    proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
                    ndk.abiFilters += listOf("arm64-v8a", "armeabi-v7a")
                    signingConfig = signingConfigs.findByName("release")
                }
                // The release build as it ships, but for emulators and signed for testing.
                create("releaseTest") {
                    initWith(getByName("release"))
                    ndk.abiFilters.clear()
                    ndk.abiFilters += listOf("x86_64", "x86") // TV emulators are x86.
                    signingConfig = signingConfigs.getByName("debug")
                    matchingFallbacks += "release"
                }
            }
        }
    }
}
