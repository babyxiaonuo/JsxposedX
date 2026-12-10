package com.jsxposed.x.core.utils.shell

import android.annotation.SuppressLint
import com.jsxposed.x.core.utils.log.LogX
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * 标准化 Shell 工具类（ANR 修复版）
 *
 * 相比原版的三处关键修复：
 *
 * 1. redirectErrorStream(true)
 *    原版先 readText() 读 stdout 到 EOF，再读 stderr。当子进程 stderr 输出
 *    超过管道缓冲区（约 64KB）时会写阻塞，导致 stdout 永不 EOF，
 *    readText() 永久挂起。合并流后只读一个管道，彻底消除死锁。
 *
 * 2. waitFor(timeout) + destroyForcibly()
 *    原版 executeWithTimeout 超时后调用 thread.interrupt()，但 interrupt 无法
 *    中断 Process.waitFor() / BufferedReader.read() 这类阻塞式 native IO，
 *    子进程和线程会永久泄漏。改为真正 kill 进程组。
 *
 * 3. 输出读取放到独立守护线程
 *    即使调用方线程被取消，读取线程也不会泄漏；同时配合 waitFor 超时
 *    实现"到点必返回"的硬保证。
 */
class Shell(private val su: Boolean = false) {

    companion object {
        private const val TAG = "Shell"

        /** 无显式超时参数的 execute() 使用的默认超时（秒） */
        private const val DEFAULT_TIMEOUT_SEC = 5

        /** 输出上限，防止超大输出撑爆内存 */
        private const val MAX_OUTPUT_BYTES = 8 * 1024 * 1024

        /** 进程结束后，等待读取线程排空剩余数据的宽限时间 */
        private const val DRAIN_GRACE_MS = 2000L
    }

    /**
     * 唯一标准化执行器（使用默认 5 秒超时）
     */
    fun execute(command: String): String = execute(command, DEFAULT_TIMEOUT_SEC)

    /**
     * 带超时的标准化执行器。
     *
     * 本方法保证在 timeoutSeconds + 少量开销内返回，绝不会无限阻塞。
     *
     * @param command 要执行的命令
     * @param timeoutSeconds 超时秒数，超时后强制终止整个进程组
     * @return 成功时返回 stdout；失败返回 ERROR(exitCode): ... /
     *         EXCEPTION: ... / TIMEOUT: ...
     */
    fun execute(command: String, timeoutSeconds: Int): String {
        val finalExecArray = if (su) {
            arrayOf("su", "-c", command)
        } else {
            arrayOf("sh", "-c", command)
        }

        var process: Process? = null
        return try {
            val pb = ProcessBuilder(*finalExecArray)
            // 修复点 1：合并 stderr 到 stdout，只读一个管道，避免 pipe 满死锁
            pb.redirectErrorStream(true)
            process = pb.start()

            // 修复点 3：输出在守护线程读取，主流程用 waitFor 超时控制
            val output = readWithTimeout(process, timeoutSeconds)

            if (output == null) {
                // 超时：真正杀掉进程组
                killProcessTree(process)
                LogX.e(TAG, "Shell TIMEOUT(${timeoutSeconds}s): $command")
                return "TIMEOUT: command exceeded ${timeoutSeconds}s limit"
            }

            val exitCode = try {
                if (process.waitFor(1, TimeUnit.SECONDS)) process.exitValue() else -1
            } catch (e: Exception) {
                -1
            }

            if (exitCode != 0) {
                val errorMsg = output.trim()
                LogX.e(TAG, "Shell execute ERROR($exitCode): $errorMsg | Command: $command")
                if (errorMsg.isNotEmpty()) "ERROR($exitCode): $errorMsg" else "ERROR($exitCode)"
            } else {
                output.trim()
            }
        } catch (e: Exception) {
            LogX.e(TAG, "Shell exec exception: ${e.message}")
            process?.let { killProcessTree(it) }
            "EXCEPTION: ${e.message}"
        }
    }

    /**
     * 在限定时间内读取进程输出。
     *
     * @return 输出内容；超时返回 null
     */
    private fun readWithTimeout(process: Process, timeoutSeconds: Int): String? {
        val bos = ByteArrayOutputStream()
        val reader = Thread {
            try {
                process.inputStream.use { input ->
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_OUTPUT_BYTES) {
                            bos.write(
                                "\n...[output truncated at $MAX_OUTPUT_BYTES bytes]".toByteArray()
                            )
                            break
                        }
                        bos.write(buf, 0, n)
                    }
                }
            } catch (e: Exception) {
                // 进程被 kill 时 read 会抛异常，属预期行为，忽略
            }
        }
        reader.isDaemon = true
        reader.start()

        // 修复点 2：带超时等待，绝不无限阻塞
        val finished = try {
            process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            return null
        }

        // 进程已退出，等读取线程收尾
        try {
            reader.join(DRAIN_GRACE_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        return try {
            bos.toString("UTF-8")
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * 强制终止进程及其所有子进程。
     *
     * su 会 fork 出实际执行命令的子进程，只 kill 父进程会留下孤儿，
     * 因此这里同时尝试杀掉整个进程组。
     */
    private fun killProcessTree(process: Process) {
        try {
            val pid = try {
                val f = process.javaClass.getDeclaredField("pid")
                f.isAccessible = true
                f.getInt(process)
            } catch (e: Exception) {
                -1
            }

            if (pid > 0) {
                try {
                    Runtime.getRuntime().exec(
                        arrayOf("sh", "-c", "kill -9 -$pid 2>/dev/null; kill -9 $pid 2>/dev/null")
                    )
                } catch (e: Exception) {
                    // 忽略
                }
            }
            process.destroyForcibly()
        } catch (e: Exception) {
            LogX.e(TAG, "killProcessTree error: ${e.message}")
            try {
                process.destroyForcibly()
            } catch (e2: Exception) {
                // 忽略
            }
        }
    }

    /**
     * 标准写入：使用 cat 配合重定向，支持多行和大数据量内容
     */
    fun write(content: String, path: String) = write(content, path, append = false)

    /**
     * 标准追加：使用 cat 配合重定向追加内容，规避 echo 转义问题
     */
    fun append(content: String, path: String) = write(content, path, append = true)

    private fun write(content: String, path: String, append: Boolean): Boolean {
        try {
            val redirect = if (append) ">>" else ">"
            val execArray = if (su) {
                arrayOf("su", "-c", "cat $redirect '$path'")
            } else {
                arrayOf("sh", "-c", "cat $redirect '$path'")
            }
            val process = Runtime.getRuntime().exec(execArray)

            process.outputStream.bufferedWriter().use { writer ->
                writer.write(content)
                writer.flush()
            }

            val finished = process.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                killProcessTree(process)
                LogX.e(TAG, "Write/Append TIMEOUT to $path")
                return false
            }
            val exitCode = process.exitValue()
            if (exitCode != 0) {
                LogX.e(TAG, "Write/Append failed to $path, exitCode: $exitCode")
                return false
            }
            if (su) Runtime.getRuntime().exec(arrayOf("su", "-c", "sync"))
            return true
        } catch (e: Exception) {
            LogX.e(TAG, "Write/Append error: $e")
            return false
        }
    }

    /**
     * 接管输入流写入文件：利用 Root 权限写入受限目录
     */
    fun takeStream(input: InputStream, path: String) {
        try {
            val execArray = if (su) {
                arrayOf("su", "-c", "cat > '$path'")
            } else {
                arrayOf("sh", "-c", "cat > '$path'")
            }
            val process = Runtime.getRuntime().exec(execArray)
            process.outputStream.use { output ->
                input.copyTo(output)
                output.flush()
            }
            val finished = process.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                killProcessTree(process)
                LogX.e(TAG, "takeStream TIMEOUT to $path")
                return
            }
            if (process.exitValue() != 0) {
                LogX.e(TAG, "takeStream failed to $path")
            }
        } catch (e: Exception) {
            LogX.e(TAG, "takeStream error: $e")
        }
    }

    fun readBytes(path: String): ByteArray? {
        val finalExecArray = if (su) {
            arrayOf("su", "-c", "cat '$path'")
        } else {
            arrayOf("sh", "-c", "cat '$path'")
        }

        var process: Process? = null
        return try {
            val pb = ProcessBuilder(*finalExecArray)
            pb.redirectErrorStream(true)
            process = pb.start()
            val bytes = process.inputStream.readBytes()
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                killProcessTree(process)
                LogX.e(TAG, "readBytes TIMEOUT for $path")
                return null
            }
            if (process.exitValue() == 0) {
                bytes
            } else {
                LogX.e(TAG, "readBytes failed for $path")
                null
            }
        } catch (e: Exception) {
            LogX.e(TAG, "Shell readBytes exception: ${e.message}")
            process?.let { killProcessTree(it) }
            null
        }
    }

    // --- 以下所有操作均标准化调用 execute ---

    fun read(path: String): String = execute("cat '$path'")

    fun remove(path: String) = execute("rm -rf '$path'")

    fun copy(src: String, dst: String) = execute("cp -r '$src' '$dst'")

    fun move(src: String, dst: String) = execute("mv '$src' '$dst'")

    fun mkdir(path: String) = execute("mkdir -p '$path'")

    /**
     * 解压文件
     * @param zipPath ZIP文件路径 (例如 base.apk)
     * @param destPath 目标目录
     * @param entryName 指定要解压的文件名 (可选)
     */
    fun unzip(zipPath: String, destPath: String, entryName: String? = null): String {
        return if (entryName != null) {
            execute("unzip -o -d '$destPath' '$zipPath' '$entryName'")
        } else {
            execute("unzip -o -d '$destPath' '$zipPath'")
        }
    }

    fun getFileList(path: String): List<String> {
        val result = execute("ls '$path'")
        if (result.isEmpty() || result.startsWith("ERROR")) return emptyList()

        return result.split("\n")
            .filter { it.isNotBlank() }
            .map { if (path.endsWith("/")) "$path$it" else "$path/$it" }
    }

    fun isFolder(path: String): Boolean {
        return execute("[ -d '$path' ] && echo true").trim() == "true"
    }

    fun isFile(path: String): Boolean {
        return execute("[ -f '$path' ] && echo true").trim() == "true"
    }

    fun getRawTree(path: String): String {
        return execute("find '$path' -type d -o -type f")
    }

    /**
     * 将指定的 XML 文件解析为 Map
     * 利用反射调用系统隐藏类 com.android.internal.util.XmlUtils
     */
    @SuppressLint("PrivateApi")
    fun readXmlAsMap(path: String): Map<String, *> {
        return try {
            val bytes = readBytes(path)
            if (bytes == null) {
                LogX.e(TAG, "readXmlAsMap: readBytes returned null for $path")
                return emptyMap<String, Any>()
            }
            val inputStream: InputStream = ByteArrayInputStream(bytes)

            val xmlUtilsClass = Class.forName("com.android.internal.util.XmlUtils")
            val readMapXmlMethod = xmlUtilsClass.getMethod("readMapXml", InputStream::class.java)

            @Suppress("UNCHECKED_CAST")
            val result = (readMapXmlMethod.invoke(null, inputStream) as? Map<String, *>)
                ?: emptyMap<String, Any>()
            result
        } catch (e: Exception) {
            LogX.e(TAG, "readXmlAsMap error for $path: ${e.message}")
            emptyMap<String, Any>()
        }
    }

    /**
     * 将 Map 写入指定的 XML 文件（标准 SharedPreferences 格式）
     */
    @SuppressLint("PrivateApi")
    fun writeMapAsXml(path: String, map: Map<String, *>) {
        try {
            val xmlUtilsClass = Class.forName("com.android.internal.util.XmlUtils")
            val writeMapXmlMethod =
                xmlUtilsClass.getMethod("writeMapXml", Map::class.java, OutputStream::class.java)

            val bos = ByteArrayOutputStream()
            writeMapXmlMethod.invoke(null, map, bos)
            val content = bos.toString("UTF-8")

            write(content, path)
        } catch (e: Exception) {
            LogX.e(TAG, "writeMapAsXml error for $path: ${e.message}")
        }
    }
}