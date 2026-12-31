import org.gradle.internal.os.OperatingSystem
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.maven.publish)
}

group = rootProject.group
version = rootProject.version

val libhvDir = rootProject.projectDir.resolve("includes/libhv")

val hostOs = OperatingSystem.current()

// Reads sdk.dir from local.properties (the standard place Gradle's Android
// plugins put the SDK path).
fun localSdkDir(): String? {
    val f = rootProject.file("local.properties")
    if (!f.isFile) return null
    return f.readLines()
        .firstOrNull { it.trimStart().startsWith("sdk.dir=") }
        ?.substringAfter('=')
        ?.trim()
}

// Locates an installed Android NDK, preferring the highest version under
// $ANDROID_HOME (or $ANDROID_SDK_ROOT, or local.properties' sdk.dir, or
// ~/Android/Sdk). androidNative targets cross-compile the libhv static
// archive with this toolchain.
fun androidNdkPath(): String? {
    val home = System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: localSdkDir()
        ?: System.getProperty("user.home") + "/Android/Sdk"
    val ndkDir = File(home, "ndk")
    if (!ndkDir.isDirectory) return null
    return ndkDir.listFiles()
        ?.filter { it.isDirectory && it.name.matches(Regex("\\d+\\.\\d+\\.\\d+.*")) }
        ?.sortedBy { it.name }
        ?.lastOrNull()
        ?.absolutePath
}

fun canBuildNativeTarget(targetName: String): Boolean {
    return when {
        hostOs.isMacOsX && (
            targetName.startsWith("macos") ||
                targetName.startsWith("ios") ||
                targetName.startsWith("tvos")
            ) -> true

        // Linux and MinGW archives are cross-compiled with the clang and GCC
        // sysroot that Kotlin/Native itself uses for the target (provisioned
        // on demand), so the C++ objects match the libstdc++ that K/N links
        // statically. System compilers (GCC 13+/UCRT or Ubuntu's GCC 13
        // against K/N's GCC 8.3 sysroot) produce symbols K/N's runtime lacks.
        hostOs.isLinux && (targetName == "linuxX64" || targetName == "linuxArm64") -> true
        (hostOs.isMacOsX || hostOs.isLinux) && targetName == "mingwX64" -> true
        targetName.startsWith("androidNative") && androidNdkPath() != null -> true
        else -> false
    }
}

fun resolveCmakeExecutable(): String {
    val exeName = if (OperatingSystem.current().isWindows) "cmake.exe" else "cmake"
    System.getenv("PATH")?.split(File.pathSeparator).orEmpty().forEach { dir ->
        val candidate = File(dir, exeName)
        if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
    }
    val extraPaths = listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/opt/local/bin")
    extraPaths.forEach { dir ->
        val candidate = File(dir, exeName)
        if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
    }
    return exeName
}

val cmakeExecutable: String by lazy { resolveCmakeExecutable() }

// ==================== Kotlin/Native MinGW toolchain ====================
// Kotlin/Native links mingwX64 binaries against its own bundled MinGW-w64
// sysroot (GCC 9.2 headers/libs, msvcrt) using the LLVM clang shipped in
// ~/.konan/dependencies. libhv's C++ HTTP layer is compiled with that same
// clang + sysroot so its objects match the runtime K/N links.
val pinnedKotlinVersion: String = libs.versions.kotlin.get()

fun konanDataDir(): File {
    val env = System.getenv("KONAN_DATA_DIR")
    return if (!env.isNullOrBlank() && env != "\$KONAN_DATA_DIR") File(env)
    else File(System.getProperty("user.home"), ".konan")
}

fun konanMingwSysroot(): File? =
    File(konanDataDir(), "dependencies/msys2-mingw-w64-x86_64-2").takeIf { it.isDirectory }

fun konanLlvmClang(): File? {
    val deps = File(konanDataDir(), "dependencies")
    val all = deps.listFiles { f -> f.isDirectory && f.name.startsWith("llvm-") }
        ?.sortedByDescending { it.name }
        .orEmpty()
    // Prefer the LLVM 21 distribution matching the pinned Kotlin/Native.
    val ordered = all.filter { it.name.startsWith("llvm-21-") } + all.filterNot { it.name.startsWith("llvm-21-") }
    for (dir in ordered) {
        for (name in listOf("clang", "clang.exe")) {
            val candidate = File(dir, "bin/$name")
            if (candidate.isFile) return candidate
        }
    }
    return null
}

// K/N's GCC 8.3 Linux sysroots (headers + libstdc++ matching what K/N links).
fun konanLinuxToolchainDir(targetName: String): File? {
    val prefix = when (targetName) {
        "linuxX64" -> "x86_64-unknown-linux-gnu-gcc-"
        "linuxArm64" -> "aarch64-unknown-linux-gnu-gcc-"
        else -> return null
    }
    return File(konanDataDir(), "dependencies")
        .listFiles { f -> f.isDirectory && f.name.startsWith(prefix) }
        ?.sortedBy { it.name }
        ?.lastOrNull()
}

fun konanLinuxTriple(targetName: String): String = when (targetName) {
    "linuxX64" -> "x86_64-unknown-linux-gnu"
    "linuxArm64" -> "aarch64-unknown-linux-gnu"
    else -> throw GradleException("not a Linux target: $targetName")
}

fun registerKonanProvisionTask(
    taskName: String,
    konanTarget: String,
    isReady: () -> Boolean,
): TaskProvider<Task> = tasks.register(taskName) {
    group = "build"
    description = "Provisions Kotlin/Native's $konanTarget toolchain/sysroot by letting the K/N compiler fetch its target dependencies."
    dependsOn("downloadKotlinNativeDistribution")
    onlyIf { !isReady() }
    doLast {
        val dataDir = konanDataDir()
        val konanHome = dataDir.listFiles { f ->
            f.isDirectory && f.name.startsWith("kotlin-native-prebuilt-") && f.name.endsWith("-$pinnedKotlinVersion")
        }?.sortedBy { it.name }?.lastOrNull()
            ?: throw GradleException(
                "Kotlin/Native distribution for $pinnedKotlinVersion not found under ${dataDir.listFiles()?.joinToString { it.name }}",
            )
        val isWindows = OperatingSystem.current().isWindows
        val konanc = File(konanHome, if (isWindows) "bin/konanc.bat" else "bin/konanc")
        if (!konanc.isFile) throw GradleException("konanc not found at $konanc")
        val probeDir = layout.buildDirectory.dir("konan-probe").get().asFile
        probeDir.mkdirs()
        val probe = File(probeDir, "Probe.kt")
        probe.writeText("fun main() { println(\"libhv-kmp konan probe\") }\n")
        val output = File(probeDir, "probe-$konanTarget" + if (isWindows) ".exe" else ".kexe")
        val process = ProcessBuilder(
            konanc.absolutePath,
            "-target", konanTarget,
            "-o", output.absolutePath,
            probe.absolutePath,
        ).directory(probeDir).inheritIO().start()
        val code = process.waitFor()
        if (code != 0) {
            throw GradleException("Kotlin/Native dependency provisioning for $konanTarget failed (konanc exit code $code)")
        }
        if (!isReady()) {
            throw GradleException(
                "Kotlin/Native dependencies for $konanTarget are still missing after provisioning " +
                    "(looked under ${konanDataDir()}/dependencies)",
            )
        }
    }
}

val provisionKonanMingwDependencies = registerKonanProvisionTask(
    "provisionKonanMingwDependencies",
    "mingw_x64",
) { konanMingwSysroot() != null && konanLlvmClang() != null }

val provisionKonanLinuxX64Dependencies = registerKonanProvisionTask(
    "provisionKonanLinuxX64Dependencies",
    "linux_x64",
) { konanLinuxToolchainDir("linuxX64") != null && konanLlvmClang() != null }

val provisionKonanLinuxArm64Dependencies = registerKonanProvisionTask(
    "provisionKonanLinuxArm64Dependencies",
    "linux_arm64",
) { konanLinuxToolchainDir("linuxArm64") != null && konanLlvmClang() != null }

fun mingwFlags(): List<String> {
    val sysroot = konanMingwSysroot()
        ?: throw GradleException("Kotlin/Native MinGW sysroot is missing; run :libhv-kmp:provisionKonanMingwDependencies first")
    val clang = konanLlvmClang()
        ?: throw GradleException("Kotlin/Native LLVM clang is missing; run :libhv-kmp:provisionKonanMingwDependencies first")
    val isWindows = OperatingSystem.current().isWindows
    val clangxx = File(clang.parentFile, if (isWindows) "clang++.exe" else "clang++")
    val llvmAr = File(clang.parentFile, if (isWindows) "llvm-ar.exe" else "llvm-ar")
    val targetFlags = "--target=x86_64-pc-windows-gnu --sysroot=${sysroot.absolutePath} -fuse-ld=lld -femulated-tls"
    return listOf(
        "-DCMAKE_SYSTEM_NAME=Windows",
        "-DCMAKE_SYSTEM_PROCESSOR=x86_64",
        "-DCMAKE_C_COMPILER=${clang.absolutePath}",
        "-DCMAKE_CXX_COMPILER=${clangxx.absolutePath}",
        "-DCMAKE_C_FLAGS=$targetFlags",
        "-DCMAKE_CXX_FLAGS=$targetFlags",
        "-DCMAKE_AR=${llvmAr.absolutePath}",
        "-DCMAKE_RANLIB=",
    )
}

fun linuxFlags(targetName: String): List<String> {
    val toolchain = konanLinuxToolchainDir(targetName)
        ?: throw GradleException(
            "Kotlin/Native Linux toolchain for $targetName is missing; run :libhv-kmp:provisionKonan" +
                "${if (targetName == "linuxX64") "LinuxX64" else "LinuxArm64"}Dependencies first",
        )
    val clang = konanLlvmClang()
        ?: throw GradleException("Kotlin/Native LLVM clang is missing; run the provisionKonan*Dependencies task first")
    val isWindows = OperatingSystem.current().isWindows
    val clangxx = File(clang.parentFile, if (isWindows) "clang++.exe" else "clang++")
    val llvmAr = File(clang.parentFile, if (isWindows) "llvm-ar.exe" else "llvm-ar")
    val triple = konanLinuxTriple(targetName)
    val root = File(toolchain, triple)
    val cxxDir = File(root, "include/c++").listFiles { f -> f.isDirectory }
        ?.sortedBy { it.name }?.lastOrNull()
        ?: throw GradleException("C++ headers not found under ${root}/include/c++")
    // The GCC internal include dir is intentionally omitted: clang must use
    // its own stdatomic.h/stddef.h, while C++ headers and the glibc sysroot
    // come from K/N's GCC 8.3 toolchain (matching K/N's static libstdc++).
    val targetFlags = "--target=$triple --sysroot=${File(root, "sysroot").absolutePath} " +
        "-isystem ${cxxDir.absolutePath} " +
        "-isystem ${File(cxxDir, triple).absolutePath} " +
        "-isystem ${File(root, "include").absolutePath}"
    return listOf(
        "-DCMAKE_SYSTEM_NAME=Linux",
        "-DCMAKE_SYSTEM_PROCESSOR=${if (targetName == "linuxX64") "x86_64" else "aarch64"}",
        "-DCMAKE_C_COMPILER=${clang.absolutePath}",
        "-DCMAKE_CXX_COMPILER=${clangxx.absolutePath}",
        "-DCMAKE_C_FLAGS=$targetFlags",
        "-DCMAKE_CXX_FLAGS=$targetFlags",
        "-DCMAKE_AR=${llvmAr.absolutePath}",
        "-DCMAKE_RANLIB=",
        // Compiler checks only compile; linking is done by Kotlin/Native.
        "-DCMAKE_TRY_COMPILE_TARGET_TYPE=STATIC_LIBRARY",
    )
}

// Minimum deployment targets matching Kotlin/Native 2.4 defaults (macos 12.0,
// ios/tvos 15.0) so the libhv objects never exceed the final binary's minimum
// version.
val appleDeploymentTargets = mapOf(
    "macos" to "12.0",
    "ios" to "15.0",
    "tvos" to "15.0",
)

fun deploymentTargetFor(targetName: String): String {
    val prefix = listOf("macos", "ios", "tvos").first { targetName.startsWith(it) }
    return appleDeploymentTargets.getValue(prefix)
}

kotlin {
    // ==================== JVM ====================
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()
        }
    }

    // ==================== Android (JVM) ====================
    // The Android target shares the JVM implementation: androidMain reuses
    // src/jvmMain (JNI bridge via libhv_jni.so) and depends on the
    // libhv-kmp-android-jvm AAR, which bundles libhv_jni.so for every ABI.
    android {
        namespace = "cn.enaium.hv"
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

    // ==================== Native ====================
    macosArm64()
    macosX64()

    linuxX64()
    linuxArm64()
    androidNativeArm64()
    androidNativeArm32()
    androidNativeX64()
    androidNativeX86()

    mingwX64()

    iosArm64()
    iosX64()
    iosSimulatorArm64()

    tvosArm64()
    tvosX64()
    tvosSimulatorArm64()

    // ==================== cinterop for all native targets ====================
    targets.withType<KotlinNativeTarget> {
        val targetName = this.name
        val canBuild = canBuildNativeTarget(targetName)

        compilations.getByName("main") {
            cinterops {
                create("hv") {
                    defFile(project.file("src/nativeInterop/cinterop/hv.def"))
                    includeDirs(project.file("native"))
                    if (canBuild) {
                        // Embed the per-target static archive into the produced
                        // cinterop klib. Targets that cannot be built on this
                        // host still get bindings (for klib publishing); the
                        // archive is built and embedded on the matching host.
                        val outputDir = layout.buildDirectory.dir("native/$targetName").get().asFile
                        extraOpts(
                            "-libraryPath", outputDir.absolutePath,
                            "-staticLibrary", "libhv.a",
                        )
                    }
                }
            }
            defaultSourceSet.kotlin.srcDir("src/nativeMain/kotlin")
        }
    }

    // ==================== Source sets ====================
    sourceSets {
        commonMain {
            dependencies {
                implementation(kotlin("stdlib-common"))
            }
        }

        commonTest {
            dependencies {
                implementation(libs.kotlin.test)
            }
        }

        jvmMain {
            dependencies {
                // libhv_jni comes from our own per-OS/arch JNI artifacts.
                // Bundle all five so consumers get the right native binary out
                // of the box; NativeLoader picks one at runtime by
                // os.name/os.arch.
                runtimeOnly(project(":jni-jvm-linux-x86_64"))
                runtimeOnly(project(":jni-jvm-linux-aarch64"))
                runtimeOnly(project(":jni-jvm-darwin-x86_64"))
                runtimeOnly(project(":jni-jvm-darwin-aarch64"))
                runtimeOnly(project(":jni-jvm-windows-x86_64"))
            }
        }

        jvmTest {
            dependencies {
                implementation(libs.junit.jupiter)
                runtimeOnly(libs.junit.platform.launcher)
            }
        }

        getByName("androidMain") {
            // Share the JNI source code with the JVM target. On Android the
            // native loader falls back to System.loadLibrary, since the .so is
            // packaged in the APK's jniLibs by libhv-kmp-android-jvm.
            kotlin.srcDir("src/jvmMain/kotlin")
            dependencies {
                api(project(":android-jvm"))
            }
        }
    }
}

// ==================== Native: build static libhv archive per target ====================
val nativeDir = projectDir.resolve("native")

fun registerNativeBuildTasks(targetName: String, cmakeFlags: List<String> = emptyList()) {
    val outputDir = layout.buildDirectory.dir("native/$targetName").get().asFile
    val cmakeBuildDir = layout.buildDirectory.dir("cmake-$targetName").get().asFile

    val commonFlags = listOf(
        cmakeExecutable, nativeDir.absolutePath,
        "-DCMAKE_BUILD_TYPE=Release",
        "-DLIBHV_SOURCE_DIR=${libhvDir.absolutePath}",
        "-DHV_KMP_OUTPUT_DIR=${outputDir.absolutePath}",
    )

    val configureTask = tasks.register<Exec>("configureNative_$targetName") {
        onlyIf { canBuildNativeTarget(targetName) }
        val usesKonanToolchain = targetName == "mingwX64" || targetName == "linuxX64" || targetName == "linuxArm64"
        if (usesKonanToolchain && canBuildNativeTarget(targetName)) {
            when (targetName) {
                "mingwX64" -> dependsOn(provisionKonanMingwDependencies)
                "linuxX64" -> dependsOn(provisionKonanLinuxX64Dependencies)
                "linuxArm64" -> dependsOn(provisionKonanLinuxArm64Dependencies)
            }
        }
        doFirst {
            cmakeBuildDir.mkdirs()
            outputDir.mkdirs()
            if (usesKonanToolchain) {
                val clang = konanLlvmClang()
                    ?: throw GradleException("Kotlin/Native LLVM clang is missing after provisioning")
                environment(
                    "PATH",
                    "${clang.parentFile.absolutePath}${File.pathSeparator}${System.getenv("PATH")}",
                )
                commandLine(
                    commonFlags + if (targetName == "mingwX64") mingwFlags() else linuxFlags(targetName),
                )
            } else {
                commandLine(commonFlags + cmakeFlags)
            }
        }
        workingDir = cmakeBuildDir
    }

    val buildTask = tasks.register<Exec>("buildNative_$targetName") {
        onlyIf { canBuildNativeTarget(targetName) }
        dependsOn(configureTask)
        workingDir = cmakeBuildDir
        commandLine(cmakeExecutable, "--build", ".", "--config", "Release")
    }

    // Only targets actually built on this host embed the archive, so only
    // they declare it as an input to cinterop (a skipped target would fail
    // input validation with a missing file).
    if (canBuildNativeTarget(targetName)) {
        tasks.matching {
            it.name.startsWith("cinteropHv") &&
                it.name.endsWith(targetName.replaceFirstChar { c -> c.uppercase() })
        }.configureEach {
            dependsOn(buildTask)
            // The cinterop task's up-to-date check only watches headers and
            // the def file; the archive is a real input because it is embedded
            // into the produced klib.
            inputs.file(outputDir.resolve("libhv.a"))
        }
    }
}

if (hostOs.isMacOsX) {
    registerNativeBuildTasks(
        "macosArm64",
        listOf(
            "-DCMAKE_OSX_ARCHITECTURES=arm64",
            "-DCMAKE_SYSTEM_PROCESSOR=arm64",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=${deploymentTargetFor("macosArm64")}",
        ),
    )
    registerNativeBuildTasks(
        "macosX64",
        listOf(
            "-DCMAKE_OSX_ARCHITECTURES=x86_64",
            "-DCMAKE_SYSTEM_PROCESSOR=x86_64",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=${deploymentTargetFor("macosX64")}",
        ),
    )
    registerNativeBuildTasks(
        "iosArm64",
        listOf(
            "-DCMAKE_SYSTEM_NAME=iOS",
            "-DCMAKE_SYSTEM_PROCESSOR=arm64",
            "-DCMAKE_OSX_ARCHITECTURES=arm64",
            "-DCMAKE_OSX_SYSROOT=iphoneos",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=${deploymentTargetFor("iosArm64")}",
        ),
    )
    registerNativeBuildTasks(
        "iosX64",
        listOf(
            "-DCMAKE_SYSTEM_NAME=iOS",
            "-DCMAKE_SYSTEM_PROCESSOR=x86_64",
            "-DCMAKE_OSX_ARCHITECTURES=x86_64",
            "-DCMAKE_OSX_SYSROOT=iphonesimulator",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=${deploymentTargetFor("iosX64")}",
        ),
    )
    registerNativeBuildTasks(
        "iosSimulatorArm64",
        listOf(
            "-DCMAKE_SYSTEM_NAME=iOS",
            "-DCMAKE_SYSTEM_PROCESSOR=arm64",
            "-DCMAKE_OSX_ARCHITECTURES=arm64",
            "-DCMAKE_OSX_SYSROOT=iphonesimulator",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=${deploymentTargetFor("iosSimulatorArm64")}",
        ),
    )
    registerNativeBuildTasks(
        "tvosArm64",
        listOf(
            "-DCMAKE_SYSTEM_NAME=tvOS",
            "-DCMAKE_SYSTEM_PROCESSOR=arm64",
            "-DCMAKE_OSX_ARCHITECTURES=arm64",
            "-DCMAKE_OSX_SYSROOT=appletvos",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=${deploymentTargetFor("tvosArm64")}",
        ),
    )
    registerNativeBuildTasks(
        "tvosX64",
        listOf(
            "-DCMAKE_SYSTEM_NAME=tvOS",
            "-DCMAKE_SYSTEM_PROCESSOR=x86_64",
            "-DCMAKE_OSX_ARCHITECTURES=x86_64",
            "-DCMAKE_OSX_SYSROOT=appletvsimulator",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=${deploymentTargetFor("tvosX64")}",
        ),
    )
    registerNativeBuildTasks(
        "tvosSimulatorArm64",
        listOf(
            "-DCMAKE_SYSTEM_NAME=tvOS",
            "-DCMAKE_SYSTEM_PROCESSOR=arm64",
            "-DCMAKE_OSX_ARCHITECTURES=arm64",
            "-DCMAKE_OSX_SYSROOT=appletvsimulator",
            "-DCMAKE_OSX_DEPLOYMENT_TARGET=${deploymentTargetFor("tvosSimulatorArm64")}",
        ),
    )
    // Cross-compiled with the Kotlin/Native clang + MinGW sysroot.
    registerNativeBuildTasks("mingwX64")
} else if (hostOs.isLinux) {
    registerNativeBuildTasks("linuxX64")
    registerNativeBuildTasks("linuxArm64")
    registerNativeBuildTasks("mingwX64")
}

// Android native targets cross-compile libhv with the NDK (see
// canBuildNativeTarget); the NDK can be used from any host OS.
androidNdkPath()?.let { ndk ->
    val toolchain = "$ndk/build/cmake/android.toolchain.cmake"
    val androidFlags = { abi: String, platform: String ->
        listOf(
            "-DCMAKE_TOOLCHAIN_FILE=$toolchain",
            "-DANDROID_ABI=$abi",
            "-DANDROID_PLATFORM=$platform",
            "-DANDROID_STL=c++_static",
        )
    }
    registerNativeBuildTasks("androidNativeArm64", androidFlags("arm64-v8a", "android-21"))
    registerNativeBuildTasks("androidNativeArm32", androidFlags("armeabi-v7a", "android-21"))
    registerNativeBuildTasks("androidNativeX64", androidFlags("x86_64", "android-21"))
    registerNativeBuildTasks("androidNativeX86", androidFlags("x86", "android-21"))
}

// ==================== Publishing ====================
val enableSigning = providers.gradleProperty("signing.keyId").orNull?.isNotBlank() == true

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    if (enableSigning) signAllPublications()

    coordinates(
        groupId = group.toString(),
        artifactId = "libhv-kmp",
        // null -> the plugin falls back to project.version
        version = null,
    )

    pom {
        name.set("libhv-kmp")
        description.set(
            "Kotlin Multiplatform bindings for libhv. " +
                "JVM/Android use a self-contained JNI shared library built from the libhv source; " +
                "native targets embed the statically compiled libhv archive into the published klib.",
        )
        url.set("https://github.com/Enaium/libhv-kmp")
        inceptionYear.set("2026")

        licenses {
            license {
                name.set("MIT")
                url.set("https://opensource.org/license/mit")
                distribution.set("repo")
            }
        }

        developers {
            developer {
                id.set("Enaium")
            }
        }

        scm {
            url.set("https://github.com/Enaium/libhv-kmp")
            connection.set("scm:git:git@github.com:Enaium/libhv-kmp.git")
            developerConnection.set("scm:git:git@github.com:Enaium/libhv-kmp.git")
        }

        issueManagement {
            system.set("GitHub")
            url.set("https://github.com/Enaium/libhv-kmp/issues")
        }
    }
}
