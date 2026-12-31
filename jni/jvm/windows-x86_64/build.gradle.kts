/*
 * Per-OS/arch JNI artifact: windows-x86_64.
 * Ships hv_jni.dll as a classpath resource at
 * /cn/enaium/hv/native/windows-x86_64/, which NativeLoader
 * (in :libhv-kmp's jvmMain) extracts and System.load()s at runtime.
 */
import org.gradle.internal.os.OperatingSystem

plugins {
    `java-library`
    alias(libs.plugins.maven.publish)
}

group = rootProject.group
version = rootProject.version

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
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

val host = OperatingSystem.current()
val hostArch = System.getProperty("os.arch").lowercase()
val hostIsWindowsX64 = host.isWindows && (hostArch == "amd64" || hostArch == "x86_64")

val jniOs = "windows"
val jniArch = "x86_64"
val classifier = "$jniOs-$jniArch"
val libFile = "hv_jni.dll"
val resourceDir = "cn/enaium/hv/native/$classifier"

val canBuildHere = hostIsWindowsX64

val nativeOutputDir = layout.buildDirectory.dir("jni-native/$classifier")
val cmakeBuildDir = layout.buildDirectory.dir("cmake-jni/$classifier")

val configureJniLibrary by tasks.registering(Exec::class) {
    group = "build"
    description = "cmake-configures libhv_jni for $classifier."
    onlyIf { canBuildHere }
    val outDir = nativeOutputDir.get().asFile
    val buildDir = cmakeBuildDir.get().asFile
    doFirst {
        outDir.mkdirs()
        buildDir.mkdirs()
    }
    workingDir = buildDir
    val javaHome = System.getProperty("java.home") ?: System.getenv("JAVA_HOME") ?: ""
    val jniInclude = if (javaHome.isNotEmpty()) "$javaHome/include" else ""
    val makeGenerator = if (System.getenv("MSYSTEM") != null) "MSYS Makefiles" else "MinGW Makefiles"
    commandLine(
        cmakeExecutable,
        rootProject.file("jni").absolutePath,
        "-G", makeGenerator,
        "-DCMAKE_BUILD_TYPE=Release",
        "-DJNI_INCLUDE_DIR=$jniInclude",
        "-DJNI_INCLUDE_DIR_PLATFORM=$jniInclude/win32",
        // DLLs are RUNTIME outputs in CMake, not LIBRARY outputs.
        "-DCMAKE_RUNTIME_OUTPUT_DIRECTORY=${outDir.absolutePath}",
        "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${outDir.absolutePath}",
        // Statically link the MinGW runtime (libgcc, libstdc++ and
        // libwinpthread) so the published DLL is self-contained.
        "-DCMAKE_SHARED_LINKER_FLAGS=-static -static-libgcc -static-libstdc++",
    )
}

val buildJniLibrary by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds hv_jni.dll for $classifier."
    onlyIf { canBuildHere }
    dependsOn(configureJniLibrary)
    workingDir = cmakeBuildDir.get().asFile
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
    outputs.file(nativeOutputDir.map { it.file(libFile) })
}

tasks.named<Copy>("processResources") {
    dependsOn(buildJniLibrary)
    from(buildJniLibrary.map { it.outputs.files }) {
        include(libFile)
        into(resourceDir)
    }
}

val enableSigning = providers.gradleProperty("signing.keyId").orNull?.isNotBlank() == true

mavenPublishing {
    publishToMavenCentral(automaticRelease = true)
    if (enableSigning) signAllPublications()
    coordinates(
        groupId = rootProject.group.toString(),
        artifactId = "libhv-kmp-jni-jvm-$classifier",
        version = rootProject.version.toString(),
    )
    pom {
        name.set("libhv-kmp-jni-jvm-$classifier")
        description.set(
            "Prebuilt JNI shared library for libhv-kmp on $jniOs/$jniArch. " +
                "Loaded automatically by NativeLoader; not intended to be depended on directly.",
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
