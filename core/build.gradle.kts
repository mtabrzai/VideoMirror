plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    testImplementation(libs.junit)
}

// A second phone for scripts/e2e.py: ./gradlew :core:fakePhone --args="127.0.0.1 8772 BCDF"
tasks.register<JavaExec>("fakePhone") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.videomirror.core.FakePhoneKt"
}
