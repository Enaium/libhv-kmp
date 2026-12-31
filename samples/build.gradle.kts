import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
        mainRun {
            mainClass = "cn.enaium.hv.samples.Main_jvmKt"
        }
    }

    // JVM Android: the shared commonMain samples compile to dex and run on ART
    // through the same libhv_jni.so bridge as desktop JVM.
    android {
        namespace = "cn.enaium.hv.samples"
        compileSdk = 36
        minSdk = 24
        compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_21)
                }
            }
        }
    }

    // Desktop Kotlin/Native executables
    macosArm64 { binaries.executable() }
    macosX64 { binaries.executable() }
    linuxX64 { binaries.executable() }
    linuxArm64 { binaries.executable() }
    mingwX64 { binaries.executable() }

    // Android native executables (push to a device with adb and run)
    androidNativeArm64 { binaries.executable() }
    androidNativeArm32 { binaries.executable() }
    androidNativeX64 { binaries.executable() }
    androidNativeX86 { binaries.executable() }

    // Apple targets compile the same commonMain/nativeMain sample sources
    // into klibs (no runnable binary is produced for iOS/tvOS here).
    iosArm64()
    iosX64()
    iosSimulatorArm64()
    tvosArm64()
    tvosX64()
    tvosSimulatorArm64()

    sourceSets {
        // Kotlin 2.4's default hierarchy template does not create nativeMain
        // automatically; declare it and attach every native target.
        val nativeMain = create("nativeMain") {
            dependsOn(getByName("commonMain"))
        }
        listOf(
            "macosArm64Main",
            "macosX64Main",
            "linuxX64Main",
            "linuxArm64Main",
            "mingwX64Main",
            "androidNativeArm64Main",
            "androidNativeArm32Main",
            "androidNativeX64Main",
            "androidNativeX86Main",
            "iosArm64Main",
            "iosX64Main",
            "iosSimulatorArm64Main",
            "tvosArm64Main",
            "tvosX64Main",
            "tvosSimulatorArm64Main",
        ).forEach { name ->
            getByName(name).dependsOn(nativeMain)
        }

        commonMain {
            dependencies {
                implementation(project(":libhv-kmp"))
            }
        }
    }
}
