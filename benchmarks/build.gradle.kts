import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
        mainRun {
            mainClass = "cn.enaium.hv.benchmarks.Main_jvmKt"
        }
    }

    macosArm64 { binaries.executable() }
    macosX64 { binaries.executable() }
    linuxX64 { binaries.executable() }
    linuxArm64 { binaries.executable() }
    mingwX64 { binaries.executable() }

    sourceSets {
        val nativeMain = create("nativeMain") {
            dependsOn(getByName("commonMain"))
        }
        listOf(
            "macosArm64Main",
            "macosX64Main",
            "linuxX64Main",
            "linuxArm64Main",
            "mingwX64Main",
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
