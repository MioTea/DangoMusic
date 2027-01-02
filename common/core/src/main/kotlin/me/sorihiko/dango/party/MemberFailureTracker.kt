package me.sorihiko.dango.party

/**
 * 房主侧的成员播放失败去重：
 *   - 同一成员 + 同一首歌只产生一条通知（直到退出 / 重建房间才清空）
 *   - 成员换歌 / 修复后、或房主切换到下一首后清除当前活跃失败状态
 * 纯逻辑，不访问网络 / 房间数据。
 */
internal class MemberFailureTracker {
    class Notice(val memberUid: String, val memberName: String, val trackKey: String, val trackName: String)

    private val notified = HashSet<String>()
    private val active = LinkedHashMap<String, String>()

    fun observe(
        members: List<ListenParty.Member>,
        currentKey: String?,
        trackName: (String) -> String,
        host: Boolean,
    ): List<Notice> {
        val seen = HashSet<String>()
        val notices = ArrayList<Notice>()
        for (m in members) {
            seen += m.uid
            val track = m.failedTrack
            if (track.isEmpty()) {
                active.remove(m.uid)
                continue
            }
            active[m.uid] = track
            if (host && notified.add(m.uid + "|" + track)) {
                notices += Notice(m.uid, m.name, track, trackName(track))
            }
        }
        active.keys.retainAll(seen)
        // 当前歌曲已经切换：旧歌留下的失败状态不再算作“正在失败”
        if (currentKey != null) active.entries.removeIf { it.value != currentKey }
        return notices
    }

    fun switchTrack(currentKey: String?) {
        if (currentKey == null) {
            active.clear()
            return
        }
        active.entries.removeIf { it.value != currentKey }
    }

    fun activeFor(uid: String, currentKey: String?): String? =
        active[uid]?.takeIf { currentKey != null && it == currentKey }

    /** 离开房间 / 加入新房间时清空去重记忆 */
    fun reset() {
        notified.clear()
        active.clear()
    }
}
