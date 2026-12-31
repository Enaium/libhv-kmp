/*
 * Android library that packages the per-ABI libhv_jni shared library
 * (libhv + hv-kmp shim + JNI bridge, built with the NDK from the same jni/
 * sources the desktop JVM artifacts use).
 *
 * Consumers get the artifact transitively through libhv-kmp's android variant;
 * NativeLoader falls back to System.loadLibrary("hv_jni") there.
 */
import org.gradle.internal.os.OperatingSystem

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.maven.publish)
}

group = rootProject.group
version = rootProject.version

// ---------------------------------------------------------------------------
// Toolchain discovery
// ---------------------------------------------------------------------------

fun localSdkDir(): String? {
    val f = rootProject.file("local.properties")
    if (!f.isFile) return null
    return f.readLines()
        .firstOrNull { it.trimStart().startsWith("sdk.dir=") }
        ?.substringAfter('=')
        ?.trim()
}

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

fun resolveNinjaExecutable(ndk: String): String {
    val names = if (OperatingSystem.current().isWindows) listOf("ninja.exe", "ninja") else listOf("ninja")
    val dirs = mutableListOf(
        "$ndk/prebuilt/${hostPrebuiltDir()}/bin",
        "$ndk/build/tools",
    )
    // Android Studio installs CMake/Ninja under $ANDROID_HOME/cmake/<ver>/bin.
    File(ndk).parentFile?.parentFile?.let { sdkRoot ->
        File(sdkRoot, "cmake").listFiles { f -> f.isDirectory }
            ?.sortedByDescending { it.name }
            ?.forEach { dirs += File(it, "bin").absolutePath }
    }
    for (dir in dirs) {
        for (name in names) {
            val f = File(dir, name)
            if (f.isFile && f.canExecute()) return f.absolutePath
        }
    }
    return "ninja"
}

fun hostPrebuiltDir(): String {
    val os = OperatingSystem.current()
    val arch = System.getProperty("os.arch").lowercase()
    return when {
        os.isMacOsX && (arch.contains("aarch64") || arch.contains("arm64")) -> "darwin-arm64"
        os.isMacOsX -> "darwin-x86_64"
        os.isLinux && (arch.contains("aarch64") || arch.contains("arm64")) -> "linux-aarch64"
        os.isLinux -> "linux-x86_64"
        os.isWindows -> "windows-x86_64"
        else -> error("Unsupported host for android-jvm build: $os/$arch")
    }
}

val cmakeExecutable: String by lazy { resolveCmakeExecutable() }
val ndkPath: String? = androidNdkPath()
val ninjaExecutable: String by lazy { ndkPath?.let { resolveNinjaExecutable(it) } ?: "ninja" }

// All four NDK ABIs (SDK 24+, matching the androidNative targets of :libhv-kmp).
val androidAbis = mapOf(
    "androidNativeArm64" to "arm64-v8a",
    "androidNativeArm32" to "armeabi-v7a",
    "androidNativeX64" to "x86_64",
    "androidNativeX86" to "x86",
)

// ---------------------------------------------------------------------------
// Android library
// ---------------------------------------------------------------------------

android {
    namespace = "cn.enaium.hv.android"
    compileSdk = 36
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("proguard-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        abortOnError = false
    }
}

// ---------------------------------------------------------------------------
// Native: build libhv_jni.so for every ABI with the NDK.
// Outputs land in build/generated/jniLibs/<abi>/libhv_jni.so.
// ---------------------------------------------------------------------------

val jniSourceDir = rootProject.file("jni").absolutePath
val generatedJniLibs = layout.buildDirectory.dir("generated/jniLibs")

abstract class PrepareJniLibsTask : DefaultTask() {

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Input
    abstract val abis: MapProperty<String, String>

    @TaskAction
    fun run() {
        outputDir.get().asFile.deleteRecursively()
        abis.get().forEach { (_, abi) ->
            val src = File(project.layout.buildDirectory.get().asFile, "cmake-jni/$abi/libhv_jni.so")
            if (!src.isFile) {
                throw GradleException("Missing native library for $abi: $src")
            }
            val dstDir = File(outputDir.get().asFile, abi)
            dstDir.mkdirs()
            src.copyTo(File(dstDir, "libhv_jni.so"), overwrite = true)
        }
    }
}

ndkPath?.let { ndk ->
    val toolchain = "$ndk/build/cmake/android.toolchain.cmake"

    // No -DJNI_INCLUDE_DIR* here: the NDK sysroot ships a self-contained
    // jni.h (sysroot/usr/include) that is on the compiler's default include
    // path, and the host JDK's headers are wrong for Android cross-compilation.

    androidAbis.forEach { (_, abi) ->
        val buildDir = layout.buildDirectory.dir("cmake-jni/$abi")

        val configureTask = tasks.register<Exec>("configureJniLib_$abi") {
            doFirst {
                buildDir.get().asFile.mkdirs()
            }
            workingDir = buildDir.get().asFile
            commandLine(
                cmakeExecutable,
                "-G", "Ninja",
                "-DCMAKE_MAKE_PROGRAM=$ninjaExecutable",
                jniSourceDir,
                "-DCMAKE_BUILD_TYPE=Release",
                "-DCMAKE_TOOLCHAIN_FILE=$toolchain",
                "-DANDROID_ABI=$abi",
                "-DANDROID_PLATFORM=android-24",
                "-DANDROID_STL=c++_static",
                "-DANDROID_JNI=ON",
                "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${buildDir.get().asFile.absolutePath}",
                "-UJNI_INCLUDE_DIR",
                "-UJNI_INCLUDE_DIR_PLATFORM",
            )
        }

        tasks.register<Exec>("buildJniLib_$abi") {
            dependsOn(configureTask)
            workingDir = buildDir.get().asFile
            commandLine(cmakeExecutable, "--build", ".", "--config", "Release")
            inputs.files(
                rootProject.file("jni/CMakeLists.txt"),
                rootProject.file("jni/hv_jni_bridge.h"),
                rootProject.file("jni/hv_jni_bridge.cpp"),
                rootProject.file("libhv-kmp/native/hv_kmp_shim.h"),
                rootProject.file("libhv-kmp/native/hv_kmp_shim.cpp"),
                rootProject.file("libhv-kmp/native/hv_kmp_ext.inc.cpp"),
                rootProject.file("libhv-kmp/native/patch_libhv.cmake"),
                rootProject.file("libhv-kmp/native/nghttp2/CMakeLists.txt"),
                rootProject.file("libhv-kmp/native/win32/afunix.h"),
            )
            inputs.dir(rootProject.file("includes/libhv"))
            inputs.dir(rootProject.file("includes/mbedtls"))
            inputs.dir(rootProject.file("includes/nghttp2"))
            outputs.file(buildDir.map { it.file("libhv_jni.so") })
        }
    }
}

val prepareJniLibs = tasks.register<PrepareJniLibsTask>("prepareJniLibs") {
    outputDir.set(generatedJniLibs)
    abis.set(androidAbis)
}
prepareJniLibs.configure {
    if (ndkPath != null) {
        // Depend on the per-ABI build tasks and treat their produced .so
        // files as inputs so changes cannot leave a stale native library.
        androidAbis.values.forEach { abi ->
            val buildTask = tasks.named("buildJniLib_$abi")
            dependsOn(buildTask)
            inputs.files(buildTask.map { it.outputs.files })
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(prepareJniLibs) { it.outputDir }
    }
}

// ---------------------------------------------------------------------------
// Publishing
// ---------------------------------------------------------------------------

val enableSigning = providers.gradleProperty("signing.keyId").orNull?.isNotBlank() == true

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    if (enableSigning) signAllPublications()
    coordinates(
        groupId = rootProject.group.toString(),
        artifactId = "libhv-kmp-android-jvm",
        version = rootProject.version.toString(),
    )
    pom {
        name.set("libhv-kmp-android-jvm")
        description.set(
            "Android library packaging the per-ABI libhv_jni shared library (libhv + hv-kmp shim + " +
                "JNI bridge, built with the NDK). Loaded by libhv-kmp's Android target via " +
                "System.loadLibrary(\"hv_jni\").",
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
