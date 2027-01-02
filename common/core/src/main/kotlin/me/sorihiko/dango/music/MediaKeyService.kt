package me.sorihiko.dango.music

import me.sorihiko.dango.DangoLogger
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Base64
import java.util.Locale

/**
 * Windows 失焦 / 全局媒体键：只使用 Win32 RegisterHotKey（不使用 WH_KEYBOARD_LL 底层钩子、不抢焦点），
 * 通过 PowerShell 启动极简隐藏消息循环；仅当本模组确实在放歌（或显示外部播放器）时挂载，
 * 没有活动歌曲时立即注销，避免抢占其它播放器的媒体键。非 Windows 平台完全旁路。
 */
object MediaKeyService {
    private val isWindows: Boolean = System.getProperty("os.name", "").lowercase(Locale.ROOT).contains("windows")
    private val lock = Object()
    @Volatile private var want = false
    private var started = false
    private var process: Process? = null
    private val script: String? by lazy {
        try {
            MediaKeyService::class.java.getResourceAsStream("/assets/dangomusic/media-keys.ps1")
                ?.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: Exception) {
            null
        }
    }

    init {
        try { Runtime.getRuntime().addShutdownHook(Thread({ stop() }, "Dango-MediaKeys-Stop")) } catch (_: Exception) {}
    }

    /** 每个客户端 tick 调用；[active] = MusicPlayer.shownActive（含 SystemMedia 外部播放器）。 */
    fun update(enabled: Boolean, active: Boolean) {
        val next = enabled && active && isWindows
        synchronized(lock) {
            if (want == next) return
            want = next
            if (next && !started) {
                started = true
                Thread({ runLoop() }, "Dango-MediaKeys").apply { isDaemon = true; start() }
            }
            if (!next) {
                try { process?.destroy() } catch (_: Exception) {}
            }
            lock.notifyAll()
        }
    }

    fun stop() = update(false, false)

    private fun runLoop() {
        while (true) {
            synchronized(lock) {
                while (!want) {
                    try { lock.wait() } catch (_: InterruptedException) { return }
                }
            }
            val code = runOnce()
            synchronized(lock) {
                process = null
                if (want) {
                    // 注册失败（例如被别的程序占用）时退避重试，避免刷日志 / 刷进程
                    val delay = if (code == 0) 1_500L else 8_000L
                    try { lock.wait(delay) } catch (_: InterruptedException) { return }
                }
            }
        }
    }

    private fun runOnce(): Int {
        val text = script ?: return 2
        var p: Process? = null
        try {
            val encoded = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_16LE))
            val proc = ProcessBuilder(
                "powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-EncodedCommand", encoded,
            ).redirectError(ProcessBuilder.Redirect.to(java.io.File("NUL"))).start()
            synchronized(lock) {
                if (!want) {
                    proc.destroy()
                    return 0
                }
                process = proc
                p = proc
            }
            DangoLogger.info("Media keys: Windows global hotkeys active")
            BufferedReader(InputStreamReader(proc.inputStream, Charsets.US_ASCII)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    MediaKeys.actionForName(line)?.let { MediaKeys.dispatch(it) }
                }
            }
            val code = proc.waitFor()
            if (want) DangoLogger.warn("Media keys: Windows hotkey helper exited ({})", code)
            return code
        } catch (e: Exception) {
            if (want) DangoLogger.warn("Media keys: Windows hotkey helper failed: {}", e.javaClass.simpleName)
            return 1
        } finally {
            synchronized(lock) { if (process === p) process = null }
            try { p?.destroy() } catch (_: Exception) {}
        }
    }
}
