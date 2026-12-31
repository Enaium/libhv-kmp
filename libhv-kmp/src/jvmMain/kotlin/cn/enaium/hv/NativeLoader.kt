/*
 * Copyright (c) 2026 Enaium
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package cn.enaium.hv

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Resolves and loads the JNI shared library bundled in the matching
 * `libhv-kmp-jni-jvm-{os}-{arch}` artifact's resources.
 *
 * Falls back to `System.loadLibrary("hv_jni")` if no bundled binary matches
 * the host (Android, where the `.so` is packaged in the APK's jniLibs by
 * `libhv-kmp-android-jvm`, or a developer build with `java.library.path`).
 */
internal object NativeLoader {
    private const val LIB_NAME = "hv_jni"
    private const val RESOURCE_BASE = "/cn/enaium/hv/native"

    fun load() {
        val resourceError = try {
            loadFromResources()
            null
        } catch (t: Throwable) {
            t
        }
        if (resourceError == null) {
            return
        }

        try {
            System.loadLibrary(LIB_NAME)
        } catch (e: UnsatisfiedLinkError) {
            throw UnsatisfiedLinkError(
                "Unable to load $LIB_NAME: ${resourceError.message} " +
                    "and System.loadLibrary(\"$LIB_NAME\") failed: ${e.message}",
            )
        }
    }

    private fun loadFromResources() {
        val classifier = detectClassifier()
            ?: throw UnsatisfiedLinkError(
                "No bundled libhv_jni for os=${System.getProperty("os.name")}, arch=${System.getProperty("os.arch")}",
            )
        // Windows DLLs don't use the "lib" prefix (hv_jni.dll), while Unix
        // shared libraries do (libhv_jni.so/.dylib).
        val prefix = if (classifier.startsWith("windows")) "" else "lib"
        val libFile = "$prefix$LIB_NAME.${libExtension()}"
        val resourcePath = "$RESOURCE_BASE/$classifier/$libFile"
        val stream = NativeLoader::class.java.getResourceAsStream(resourcePath)
        if (stream == null) {
            val found = NativeLoader::class.java.classLoader
                ?.getResources("cn/enaium/hv/native")
                ?.toList()
                ?.flatMap { url ->
                    runCatching {
                        (url.openConnection() as java.net.JarURLConnection)
                            .jarFile.entries().toList().map { it.name }
                    }.getOrDefault(emptyList())
                }
                ?.filter { it.contains("native/") }
            throw UnsatisfiedLinkError(
                "Resource $resourcePath not found. " +
                    "os=${System.getProperty("os.name")}, arch=${System.getProperty("os.arch")}, " +
                    "classifier=$classifier. Native resources on classpath: ${found ?: "n/a"}",
            )
        }
        val bytes = stream.use { it.readBytes() }
        val target = extractToTemp(bytes, libFile)
        try {
            System.load(target.absolutePath)
        } catch (e: UnsatisfiedLinkError) {
            throw UnsatisfiedLinkError(
                "Failed to load $libFile from $resourcePath (os=${System.getProperty("os.name")}, " +
                    "arch=${System.getProperty("os.arch")}): ${e.message}",
            )
        }
    }

    private fun extractToTemp(bytes: ByteArray, libFile: String): File {
        // Use a fresh private temp directory (owned by this process/user)
        // instead of a predictable path in the shared temp directory; never
        // reuse a pre-existing file based only on its size.
        val tempDir = Files.createTempDirectory("libhv-kmp-").toFile()
        tempDir.deleteOnExit()
        val target = File(tempDir, libFile)
        Files.write(
            target.toPath(),
            bytes,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        )
        target.deleteOnExit()
        return target
    }

    private fun detectClassifier(): String? {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        val osArch = System.getProperty("os.arch").orEmpty().lowercase()
        val os = when {
            osName.contains("linux") -> "linux"
            osName.contains("mac") || osName.contains("darwin") || osName.contains("osx") -> "darwin"
            osName.contains("win") -> "windows"
            else -> return null
        }
        val arch = when (osArch) {
            "amd64", "x86_64", "x64" -> "x86_64"
            "aarch64", "arm64" -> "aarch64"
            // Android 32-bit/x86 devices have no bundled desktop resource;
            // returning null lets load() fall back to System.loadLibrary().
            else -> return null
        }
        return "$os-$arch"
    }

    private fun libExtension(): String {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            osName.contains("win") -> "dll"
            osName.contains("mac") || osName.contains("darwin") || osName.contains("osx") -> "dylib"
            else -> "so"
        }
    }
}
