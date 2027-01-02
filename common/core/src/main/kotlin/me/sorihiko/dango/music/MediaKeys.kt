package me.sorihiko.dango.music

import java.util.Locale

/**
 * 多媒体按键的共用分发层：只调用 MusicPlayer 的公开控制入口，
 * 因此自动复用 SystemMedia 外部播放器转发与一起听歌成员权限拦截（lockedByHost）。
 */
object MediaKeys {
    enum class Action { TOGGLE_PLAY, PREVIOUS, NEXT }

    /** 由配置开关同步；关闭后所有媒体键都不再消费 */
    @Volatile var enabled = true

    private val lock = Any()
    private val lastAt = HashMap<Action, Long>()
    private const val DEBOUNCE_MS = 80L

    /** SDL3 标准媒体键码（与 org.lwjgl.sdl.SDLKeycode 的 SDLK_MEDIA_* 数值一致） */
    fun actionForSdlKey(key: Int): Action? = when (key) {
        1073742086, 1073742087, 1073742095 -> Action.TOGGLE_PLAY // MEDIA_PLAY / MEDIA_PAUSE / MEDIA_PLAY_PAUSE
        1073742091 -> Action.NEXT // MEDIA_NEXT_TRACK
        1073742092 -> Action.PREVIOUS // MEDIA_PREVIOUS_TRACK
        else -> null
    }

    fun actionForName(name: String): Action? = when (name.trim().lowercase(Locale.ROOT)) {
        "toggle", "play_pause", "play-pause" -> Action.TOGGLE_PLAY
        "next", "next_track" -> Action.NEXT
        "prev", "previous", "prev_track" -> Action.PREVIOUS
        else -> null
    }

    /** 返回 true 表示已处理（消费掉事件）；没有在放歌 / 关闭开关时返回 false。 */
    fun dispatch(action: Action): Boolean {
        if (!enabled || !MusicPlayer.shownActive) return false
        val now = System.nanoTime()
        synchronized(lock) {
            val previous = lastAt[action]
            if (previous != null && now - previous < DEBOUNCE_MS * 1_000_000L) return true
            lastAt[action] = now
        }
        when (action) {
            Action.TOGGLE_PLAY -> MusicPlayer.togglePause()
            Action.PREVIOUS -> MusicPlayer.prev()
            Action.NEXT -> MusicPlayer.next()
        }
        return true
    }
}
