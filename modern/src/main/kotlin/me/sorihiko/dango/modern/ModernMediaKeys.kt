package me.sorihiko.dango.modern

import me.sorihiko.dango.music.MediaKeys

/**
 * 高版本客户端会话内的媒体键转发。26.3+ 使用 SDL 键位（标准媒体键会送到窗口焦点事件）；
 * 1.20.1～26.2 的 GLFW 不提供标准媒体键码，主要依靠 Windows RegisterHotKey 全局层或用户自定义游戏内快捷键。
 */
object ModernMediaKeys {
    @JvmStatic
    fun onSdlKey(key: Int): Boolean {
        val action = MediaKeys.actionForSdlKey(key) ?: return false
        return MediaKeys.dispatch(action)
    }

    /** GLFW 没有标准媒体键码；保留这个兼容入口给后续平台层接入。 */
    @JvmStatic
    fun onGlfwKey(key: Int): Boolean = false
}
