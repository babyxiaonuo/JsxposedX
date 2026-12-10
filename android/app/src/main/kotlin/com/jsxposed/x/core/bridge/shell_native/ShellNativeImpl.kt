package com.jsxposed.x.core.bridge.shell_native

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.jsxposed.x.core.utils.shell.Shell
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * ShellNative 实现（ANR 修复版）
 *
 * 原版问题：
 *   ShellNative.g.kt 的 channel.setMessageHandler 回调运行在 Flutter 的
 *   platform 主线程（Android main thread）。原实现在这个回调里同步调用
 *   executeWithTimeout()，再用 FutureTask.get(timeout) 阻塞等待。
 *   于是「主线程被 shell 命令卡住」——只要命令耗时超过 8 秒，
 *   Android 的输入分发超时判定就会触发 ANR。
 *
 * 本版修复：
 *   1. executeShell 立即返回，把实际工作丢到后台线程池
 *   2. 结果通过 mainHandler.post 切回主线程后再调用 Pigeon 的 callback
 *   3. 不再使用 FutureTask + interrupt（interrupt 无法中断 native IO），
 *      超时控制下沉到 Shell.execute(command, timeoutSeconds)
 */
class ShellNativeImpl(context: Context) : ShellNative {

    companion object {
        /** 线程命名序号，必须在 executor 之前初始化 */
        private val THREAD_SEQ = AtomicInteger(0)

        /**
         * 后台执行线程池。
         * CachedThreadPool 保证并发命令互不阻塞；线程设 daemon 避免拖住进程退出。
         */
        private val executor = Executors.newCachedThreadPool { r ->
            Thread(r, "Jsx-Shell-" + THREAD_SEQ.incrementAndGet()).apply { isDaemon = true }
        }

        /** 主线程 Handler，用于把结果投递回 Flutter 侧 */
        private val mainHandler = Handler(Looper.getMainLooper())
    }

    override fun executeShell(
        command: String,
        useSu: Boolean,
        timeoutSeconds: Long,
        callback: (Result<ShellResult>) -> Unit
    ) {
        // 关键修复：不在主线程执行命令，立即把任务转交后台线程池
        executor.execute {
            val result = try {
                executeWithTimeout(command, useSu, timeoutSeconds.toInt())
            } catch (e: Throwable) {
                ShellResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "EXCEPTION: ${e.message}"
                )
            }

            // 结果切回主线程回调：Pigeon 的 reply 必须在 platform 主线程调用
            mainHandler.post {
                try {
                    callback(Result.success(result))
                } catch (e: Throwable) {
                    // Flutter engine 已销毁等情况下 reply 会失败，忽略即可
                }
            }
        }
    }

    /**
     * 超时控制完全交给 Shell.execute(command, timeoutSeconds)：
     * 内部使用 ProcessBuilder + redirectErrorStream + waitFor(timeout)
     * + destroyForcibly，保证到点必定返回且子进程被清理。
     */
    private fun executeWithTimeout(
        command: String,
        useSu: Boolean,
        timeoutSeconds: Int
    ): ShellResult {
        val raw = Shell(su = useSu).execute(command, timeoutSeconds)

        val exitCode: Long
        val stdout: String
        val stderr: String

        when {
            raw.startsWith("TIMEOUT:") -> {
                exitCode = -1
                stdout = ""
                stderr = raw
            }

            raw.startsWith("ERROR(") -> {
                val codeEnd = raw.indexOf(')')
                exitCode = if (codeEnd > 6) {
                    raw.substring(6, codeEnd).toLongOrNull() ?: -1
                } else {
                    -1
                }
                stderr = if (codeEnd >= 0 && raw.length > codeEnd + 1) {
                    raw.substring(codeEnd + 1).trimStart(':').trim()
                } else {
                    ""
                }
                stdout = ""
            }

            raw.startsWith("EXCEPTION:") -> {
                exitCode = -1
                stdout = ""
                stderr = raw.removePrefix("EXCEPTION:").trim()
            }

            else -> {
                exitCode = 0
                stdout = raw
                stderr = ""
            }
        }

        return ShellResult(exitCode, stdout, stderr)
    }
}