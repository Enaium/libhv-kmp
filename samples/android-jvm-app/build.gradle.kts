plugins {
    alias(libs.plugins.android.application)
}

// Pure-JVM Android sample: the shared commonMain sample code from :samples
// runs on ART through libhv-kmp's Android variant (libhv-kmp-android +
// libhv-kmp-android-jvm, which carries libhv_jni.so for every ABI).
android {
    namespace = "cn.enaium.hv.samples.jvm"
    compileSdk = 36
    defaultConfig {
        applicationId = "cn.enaium.hv.samples.jvm"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":libhv-kmp"))
    implementation(project(":samples"))
}
