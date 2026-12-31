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

enum class HvFileType { NONE, FILE, DIR, LINK, OTHER }

data class HvFileStat(val type: HvFileType, val size: Long)

data class HvDirEntry(val name: String, val type: Char, val size: Long)

/** Filesystem and path helpers (libhv `hbase` / `hfile` / `hdir` / `hpath`). */
object HvFile {
    fun stat(path: String): HvFileStat {
        val parts = HvRaw.callString(HvOp.FILE_STAT, s1 = path).split('\u001f')
        val type = when (parts.getOrNull(0)) {
            "file" -> HvFileType.FILE
            "dir" -> HvFileType.DIR
            "link" -> HvFileType.LINK
            "other" -> HvFileType.OTHER
            else -> HvFileType.NONE
        }
        return HvFileStat(type, parts.getOrNull(1)?.toLongOrNull() ?: 0L)
    }

    fun exists(path: String): Boolean = stat(path).type != HvFileType.NONE
    fun isFile(path: String): Boolean = stat(path).type == HvFileType.FILE
    fun isDir(path: String): Boolean = stat(path).type == HvFileType.DIR
    fun isLink(path: String): Boolean = stat(path).type == HvFileType.LINK
    fun size(path: String): Long = stat(path).size

    /** Reads the whole file, or null when it cannot be opened. */
    fun readBytes(path: String): ByteArray? {
        if (!isFile(path)) return null
        return HvRaw.callBytes(HvOp.FILE_READ, s1 = path)
    }

    fun readText(path: String): String? = readBytes(path)?.decodeToString()

    /** Writes [data] to [path], creating/truncating it. */
    fun writeBytes(path: String, data: ByteArray): Boolean =
        HvRaw.call(HvOp.FILE_WRITE, s1 = path, data = data) == 0L

    fun writeText(path: String, text: String): Boolean = writeBytes(path, text.encodeToByteArray())

    fun remove(path: String): Boolean = HvRaw.call(HvOp.FILE_REMOVE, s1 = path) == 0L
    fun rename(from: String, to: String): Boolean = HvRaw.call(HvOp.FILE_RENAME, s1 = from, s2 = to) == 0L
    fun mkdirs(path: String): Boolean = HvRaw.call(HvOp.MKDIR_P, s1 = path) == 0L
    fun rmdirs(path: String): Boolean = HvRaw.call(HvOp.RMDIR_P, s1 = path) == 0L
    fun basename(path: String): String = HvRaw.callString(HvOp.BASENAME, s1 = path)
    fun suffixname(path: String): String = HvRaw.callString(HvOp.SUFFIXNAME, s1 = path)

    /** Lists a directory (`hv::listdir`), excluding `.` / `..`. */
    fun list(path: String): List<HvDirEntry> =
        HvRaw.callString(HvOp.LIST_DIR, s1 = path).lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 3 || parts[0].isEmpty()) return@mapNotNull null
            HvDirEntry(parts[0], parts[1].firstOrNull() ?: '?', parts[2].toLongOrNull() ?: 0L)
        }.toList()

    fun executablePath(): String = HvRaw.callString(HvOp.EXECUTABLE_PATH, a = 0)
    fun executableDir(): String = HvRaw.callString(HvOp.EXECUTABLE_PATH, a = 1)
    fun executableFile(): String = HvRaw.callString(HvOp.EXECUTABLE_PATH, a = 2)
    fun runDir(): String = HvRaw.callString(HvOp.EXECUTABLE_PATH, a = 3)
}
