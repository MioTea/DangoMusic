package me.sorihiko.dango.party

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.DangoMusic
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.NeteaseTrack
import me.sorihiko.dango.music.MusicSource
import me.sorihiko.dango.music.PlaybackPolicy

import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * 一起听歌（通过 [PartyTransport] 同步，默认是 Firebase 实时数据库）：
 *   房主：开房间 → 得到房间码；自己正常放歌，切歌 / 拖进度 / 暂停时把状态写到数据库
 *   成员：输入房间码加入 → 监听房间，自动放同一首歌、跳到同一位置、跟着暂停
 *   成员控制：房主开着"允许成员控制"时，成员切歌 / 拖进度 / 暂停会写一条请求（[PartyRequest]），
 *     房主的游戏自动执行（不用房主确认），再照常把新状态发给所有人。播放状态始终只有房主在写。
 * 每个人按歌曲音源从自己的账号取歌，只同步歌曲信息、进度和播放状态。
 *
 * 数据结构：rooms/{房间码} = { host, hostName, memberControl, members/{uid} = {name, lastSeen}, state = {...}, req = {...} }
 * 旧版房主开的房间没有 memberControl，成员只能跟着放；旧版成员不认识 req，照样能加入、跟着放。
 * 每人只开一条监听，推下来的增量直接合并进本地 [RoomMirror]，平时不再读数据库。
 */
object ListenParty {

    private const val CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    private const val CODE_LENGTH = 5
    private const val ABANDONED_MS = 11 * 60_000L
    private const val HEARTBEAT_MS = 30_000L
    /** 房主没有变化时多久重发一次状态（兜底，正常的切歌 / 暂停 / 拖进度会立刻发） */
    private const val STATE_REFRESH_MS = 30_000L
    /** 成员多久没心跳算离开，至少要比 [HEARTBEAT_MS] 多留几轮 */
    private const val MEMBER_TIMEOUT_MS = 90_000L
    /** 跟随 / 房主状态轮询间隔；状态推送和本地操作会通过 [notifyTick] 立刻唤醒，不等这个轮询 */
    private const val TICK_MS = 100L
    /** 后台定期重新对时，防止电脑晶振漂移（每 60 秒一次，在独立后台线程跑，不阻塞播放 / 渲染 / 事件线程） */
    private const val CLOCK_RESYNC_MS = 60_000L
    /** 误差超过这个值（毫秒）就不靠 PCM 微调，直接硬 seek 追齐 */
    private const val HARD_SYNC_MS = 350L
    /** 硬 seek 后的短冷却，防止刚重启解码时来回抖动 */
    private const val HARD_SYNC_COOLDOWN_MS = 250L
    /** 暂停状态下的对齐阈值（没有声音时略宽一点，但拖动进度后仍会跟上） */
    private const val PAUSED_SYNC_MS = 50L
    /** 有其它成员时，房主切歌 / 恢复播放的齐播缓冲时间（毫秒） */
    private const val SCHEDULE_LEAD_MS = 1_000L

    enum class Role { NONE, HOST, MEMBER }

    class Member(val uid: String, val name: String, val failedTrack: String = "")

    /** 房主收到的新失败提示（去重后每成员 + 每首歌只发一条，界面用轻量状态条展示） */
    data class FailureNotice(val id: Long, val memberName: String, val trackName: String, val count: Int)

    /** 一起听歌同步诊断快照；只读，不触发任何网络请求。 */
    data class SyncDiagnostics(
        val transport: String,
        val rttMs: Long,
        val clockOffsetMs: Long,
        val clockErrorMs: Long,
        val driftMs: Double?,
        val correctorBypassed: Boolean,
        val correctorRatio: Double,
        val waitingStartAt: Boolean,
        val hardSyncCount: Int,
    ) {
        fun summary(): String {
            val drift = driftMs?.let { String.format(Locale.ROOT, "%+.0fms", it) } ?: "-"
            val pcm = if (correctorBypassed) "bypass" else String.format(Locale.ROOT, "x%.3f", correctorRatio)
            return buildString {
                append(transport).append(" · RTT ").append(rttMs).append("ms ±").append(clockErrorMs).append("ms")
                append(" · offset ").append(if (clockOffsetMs >= 0) "+" else "").append(clockOffsetMs).append("ms")
                append(" · drift ").append(drift)
                append(" · PCM ").append(pcm)
                if (waitingStartAt) append(" · wait startAt")
                append(" · hard ").append(hardSyncCount)
            }
        }
    }

    /**
     * 房主写出的播放状态。带可选字段 startAt 时（新版房主）：
     *   - 语义保持旧字段原义：pos 是 at 时刻的歌曲位置；此时 at == startAt
     *   - 不变量：serverNow() < startAt 时预期位置固定为 pos（等齐播）；
     *     serverNow() >= startAt 时预期位置为 pos + (serverNow() - startAt)
     * 没有 startAt（旧版房主 / 旧 Firebase 规则回退）时按原来的 pos + (now - at) 计算。
     * 旧版客户端直接忽略不认识的 startAt 字段，照常跟着放。
     */
    private class RemoteState(
        val track: NeteaseTrack,
        val pos: Long, val playing: Boolean, val at: Long,
        val startAt: Long? = null,
    )

    @Volatile var role = Role.NONE
        private set
    @Volatile var code = ""
        private set
    @Volatile var hostName = ""
        private set
    @Volatile var hostUid = ""
        private set
    @Volatile var members: List<Member> = emptyList()
        private set
    /** 房间是否允许成员控制；旧版房主开的房间没有这一项，算 null */
    @Volatile var memberControl: Boolean? = null
        private set
    /** 成员现在能不能控制播放 */
    val canControl: Boolean get() = role == Role.MEMBER && memberControl == true
    /** 给界面看的状态 / 错误信息 */
    @Volatile var status = ""
        private set
    @Volatile var busy = false
        private set

    /** 当前服务器房间列表（只读摘要） */
    @Volatile var roomList: List<PartyRoomSummary> = emptyList()
        private set
    @Volatile var roomListLoading = false
        private set
    /** null = 还没查过；true = 支持；false = 旧版服务端 / 网络失败，界面显示手输兜底 */
    @Volatile var roomListSupported: Boolean? = null
        private set
    @Volatile private var roomListAt = 0L

    /** 房主侧最新成员失败提示；界面比较 id 变化，只提示一次 */
    @Volatile var failureNotice: FailureNotice? = null
        private set
    private var failureNoticeSerial = 0L
    private val failureTracker = MemberFailureTracker()
    private val knownTrackNames = ConcurrentHashMap<String, String>()
    @Volatile private var hardSyncCount = 0
    @Volatile private var lastDriftMs: Double? = null

    /** 同步层：开房 / 加入时选好（当前服务器能用就用服务器，否则 Firebase），在房间里不再换 */
    @Volatile var transport: PartyTransport = Firebase

    private val probing = AtomicBoolean(false)

    /** 界面：后台看看当前服务器能不能直接一起听（结果在 [ServerTransport.connected]） */
    fun probeServer() {
        if (role != Role.NONE || !probing.compareAndSet(false, true)) return
        worker.execute {
            try { ServerTransport.ready() } finally { probing.set(false) }
        }
    }

    /**
     * 刷新当前服务器的房间列表。3 秒内自动调用不重复请求；手动点刷新传 [force] = true。
     * 旧版服务端 / 网络失败时把 [roomListSupported] 设为 false，界面保留手输房间码入口。
     */
    fun refreshRooms(force: Boolean = false) {
        if (role != Role.NONE || !ServerTransport.connected) return
        if (roomListLoading) return
        if (!force && roomListSupported != null) return
        roomListLoading = true
        roomListAt = System.currentTimeMillis()
        worker.execute {
            try {
                val result = ServerTransport.listRooms()
                when (result) {
                    is RoomListResult.Ok -> {
                        roomList = result.rooms
                        roomListSupported = true
                    }
                    RoomListResult.Unsupported -> {
                        roomList = emptyList()
                        roomListSupported = false
                    }
                    RoomListResult.Failed -> {
                        if (roomListSupported == null) roomListSupported = false
                    }
                }
            } catch (_: Exception) {
                if (roomListSupported == null) roomListSupported = false
            } finally {
                roomListLoading = false
                roomListAt = System.currentTimeMillis()
            }
        }
    }

    /** 开房用哪个：当前服务器（房主的游戏）装了这个 mod 就用它，不用 Firebase */
    private fun pickForCreate(): PartyTransport = if (ServerTransport.ready()) ServerTransport else Firebase

    /** 离开了服务器：经这个服务器开的房间已经没了，本地退出 */
    fun serverLinkLost() {
        worker.execute {
            if (transport !== ServerTransport) return@execute
            if (role != Role.NONE) {
                abandonLocally()
                status = "You left the server, so the Listen Together room has closed."
            }
            transport = Firebase
            roomList = emptyList()
            roomListLoading = false
            roomListSupported = null
            roomListAt = 0L
        }
    }

    /** 成员：当前播放位置对应的服务器时间预期歌曲位置；不适用（不是成员 / 没在放 / 不是这首）返回 null */
    fun expectedPlaybackPosition(trackKey: String): Long? {
        if (role != Role.MEMBER) return null
        val s = remote ?: return null
        if (!s.playing || MusicPlayer.current?.key != trackKey || s.track.key != trackKey) return null
        return expectedPos(s, transport.serverNow())
    }

    internal fun serverNowMs(): Long = transport.serverNow()

    internal const val MEMBER_GATE_CANCEL = Long.MIN_VALUE
    internal const val MEMBER_GATE_PAUSED = -1L

    /**
     * 成员开始出声前的齐播闸门：>0 = 等到这个服务器时间再 start；0 = 立即开始；
     * -1 = 房主已暂停（停在这个位置）；Long.MIN_VALUE = 房主切到别的歌 / 房间状态失效。
     */
    internal fun memberStartGate(trackKey: String?): Long {
        if (role != Role.MEMBER) return 0L
        val s = remote ?: return 0L
        if (trackKey == null || MusicPlayer.current?.key != trackKey || s.track.key != trackKey) {
            // 成员自己点了歌，本地先加载播放（乐观更新）时不要被旧 remote 状态取消
            if (trackKey != null && requestedKey == trackKey && System.nanoTime() < optimisticUntilNano) return 0L
            return MEMBER_GATE_CANCEL
        }
        if (!s.playing) return MEMBER_GATE_PAUSED
        val sa = s.startAt ?: return 0L
        val now = transport.serverNow()
        return if (now < sa) sa else 0L
    }

    internal fun memberPausedPosition(trackKey: String?): Long {
        val s = remote ?: return MusicPlayer.positionMs
        if (s.track.key == trackKey && !s.playing) return s.pos
        return if (s.track.key == trackKey) expectedPos(s) else MusicPlayer.positionMs
    }

    /** 房主这边要不要给切歌 / 恢复做卡点齐播：只有房间里有别的成员且 startAt 可用时才延迟 */
    internal fun hostStartLeadMs(): Long =
        if (role == Role.HOST && hasOtherMembers() && startAtSupported) SCHEDULE_LEAD_MS else 0L

    private fun hasOtherMembers(): Boolean = members.any { it.uid != hostUid }

    @Volatile private var remote: RemoteState? = null
    private var stopListen: (() -> Unit)? = null
    private val mirror = RoomMirror()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Dango-Party").apply { isDaemon = true } }
    private val refreshPending = AtomicBoolean(false)
    private val rng = SecureRandom()

    /** 含可选 startAt 的卡点齐播是否可用；旧 Firebase 规则拒绝新字段后本房间退回旧协议 */
    @Volatile private var startAtSupported = true
    /** 本地刚操作过（成员乐观更新 / 房主本地变化）：立刻唤醒 tick */
    private val tickLock = Object()
    private var tickSignaled = false
    @Volatile private var forceHostSend = false
    // 房主：上一次发出去的状态
    private var sentKey = ""
    private var sentPlaying = false
    private var sentPos = 0L
    private var sentAt = 0L
    private var sentStartAt = 0L
    @Volatile private var roomProtocol = 1
    // 成员：已经请求加载的歌、本地乐观操作保护窗口（单调时钟纳秒）、上次硬对齐时间
    @Volatile private var requestedKey = ""
    @Volatile private var optimisticUntilNano = 0L
    @Volatile private var optimisticRemoteAt = 0L
    @Volatile private var lastHardSyncNano = 0L
    private var lastHeartbeat = 0L
    @Volatile private var lastClockResyncNano = System.nanoTime()
    // 房主：最后处理过的成员请求；还没执行的请求
    private var lastReqId = ""
    @Volatile private var pendingReq: PartyRequest? = null
    /** 定期重对时专用后台线程：不和房间变化 / tick / 播放 / 渲染抢线程 */
    private val syncWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "Dango-PartyClock").apply { isDaemon = true } }

    init {
        Thread({
            while (true) {
                try {
                    synchronized(tickLock) {
                        if (!tickSignaled) tickLock.wait(TICK_MS)
                        tickSignaled = false
                    }
                    when (role) {
                        Role.HOST -> hostTick()
                        Role.MEMBER -> followTick()
                        Role.NONE -> {}
                    }
                    reportPlayback()
                    if (role != Role.NONE && System.currentTimeMillis() - lastHeartbeat > HEARTBEAT_MS) heartbeat()
                    val mono = System.nanoTime()
                    if (role != Role.NONE && mono - lastClockResyncNano >= CLOCK_RESYNC_MS * 1_000_000L) {
                        lastClockResyncNano = mono
                        val net = transport
                        syncWorker.execute {
                            if (role == Role.NONE || transport !== net) return@execute
                            try {
                                net.syncClock()
                            } catch (e: Exception) {
                                DangoLogger.warn("Listen party periodic clock resync failed: {}", e.toString())
                            }
                        }
                    }
                } catch (e: InterruptedException) {
                    return@Thread
                } catch (e: Exception) {
                    DangoLogger.warn("Listen party tick failed: {}", e.toString())
                }
            }
        }, "Dango-PartyTick").apply { isDaemon = true }.start()
        Runtime.getRuntime().addShutdownHook(Thread { if (role != Role.NONE) leaveNow() })
    }

    private fun notifyTick() {
        synchronized(tickLock) {
            tickSignaled = true
            tickLock.notifyAll()
        }
    }

    /**
     * 播放器 / 界面本地操作（切歌、暂停、拖进度、加载完成）立即通知：
     * 房主立刻把新状态发出去（不等 100ms 轮询和 1.5s 误差阈值）；成员立刻重新对齐。
     * 任何线程都能调用，只做标记 + 唤醒，不阻塞。
     */
    fun notifyLocalChange() {
        if (role == Role.HOST) forceHostSend = true
        notifyTick()
    }

    /** 成员解码线程发现误差 > 350ms：唤醒跟随线程做硬 seek */
    internal fun requestHardSync() {
        notifyTick()
    }

    private fun myName(): String = try { DangoMusic.instance.platform.playerName } catch (_: Exception) { "Player" }

    private fun sv(): JsonElement = transport.serverTimestamp()

    private fun newCode(): String =
        "D-" + (1..CODE_LENGTH).map { CODE_ALPHABET[rng.nextInt(CODE_ALPHABET.length)] }.joinToString("")

    fun supportsSource(source: MusicSource): Boolean = source != MusicSource.LOCAL && (
        source == MusicSource.NETEASE ||
        (source == MusicSource.QQ && (role == Role.NONE || roomProtocol >= 2)) ||
        (source == MusicSource.KUGOU && (role == Role.NONE || roomProtocol >= 3))
    )

    /**
     * 房主超过 [ABANDONED_MS] 没心跳的房间算废弃，可以被新房间接管。
     * 数据库规则里是 10 分钟，这里多留 1 分钟，免得两边时钟差一点就被规则拒绝。
     */
    private fun isAbandoned(room: JsonObject): Boolean {
        val host = room.get("host")?.takeIf { it.isJsonPrimitive }?.asString ?: return false
        val seen = ((room.get("members") as? JsonObject)?.get(host) as? JsonObject)
            ?.get("lastSeen")?.takeIf { it.isJsonPrimitive }?.asLong ?: return false
        return transport.serverNow() - seen > ABANDONED_MS
    }

    // ---------------------------------------------------------------- 开房 / 加入 / 离开

    fun create() {
        if (busy || role != Role.NONE) return
        if (MusicPlayer.current?.source == MusicSource.LOCAL) {
            status = PlaybackPolicy.LOCAL_IN_PARTY
            return
        }
        if (MusicPlayer.current?.let { me.sorihiko.dango.music.CloudDrives.privateTrack(it) } == true) {
            status = "Switch away from the private Kugou cloud track before creating a room."
            return
        }
        busy = true
        status = "正在创建房间…"
        worker.execute {
            try {
                val net = pickForCreate()
                transport = net
                if (!net.configured) return@execute fail("还没配置 Firebase（firebase.properties）")
                if (!net.ensureAuth()) return@execute fail(connectError(net, "连不上 Firebase（" + net.lastStatus + "）"))
                net.syncClock()
                lastClockResyncNano = System.nanoTime()
                repeat(8) {
                    val c = newCode()
                    // 先看这个码有没有人在用：没人用，或者房主已经很久没心跳（崩溃 / 直接关游戏留下的），才能拿来用
                    val snap = net.getWithEtag("rooms/$c")
                    if (snap == null) {
                        // 网络不通就别再换 7 个码挨个超时了
                        if (net.lastStatus == -1) return@execute fail(connectError(net, "创建房间失败（-1）"))
                        return@repeat
                    }
                    val existing = snap.value as? JsonObject
                    if (existing != null && !isAbandoned(existing)) return@repeat
                    val room = JsonObject().apply {
                        addProperty("protocol", 3)
                        addProperty("host", net.uid)
                        addProperty("hostName", myName())
                        addProperty("memberControl", true)
                        add("createdAt", sv())
                        add("members", JsonObject().apply {
                            add(net.uid, JsonObject().apply {
                                addProperty("name", myName())
                                add("lastSeen", sv())
                            })
                        })
                    }
                    // 带上刚才读到的版本号：这期间要是别人抢先建了同一个码，写入会失败（412），换个码再试
                    if (net.putIfUnchanged("rooms/$c", room, snap.etag) != null) {
                        code = c
                        hostUid = net.uid
                        hostName = myName()
                        role = Role.HOST
                        roomProtocol = 3
                        sentKey = ""
                        sentPlaying = false
                        sentPos = 0L
                        sentAt = 0L
                        sentStartAt = 0L
                        startAtSupported = true
                        forceHostSend = false
                        memberControl = true
                        lastReqId = ""
                        pendingReq = null
                        lastHardSyncNano = 0L
                        optimisticUntilNano = 0L
                        lastClockResyncNano = System.nanoTime()
                        lastHeartbeat = System.currentTimeMillis()
                        beginSession()
                        startListening()
                        status = ""
                        return@execute
                    }
                }
                fail(connectError(net, "创建房间失败（" + net.lastStatus + "）"))
            } finally {
                busy = false
            }
        }
    }

    fun join(input: String) {
        val c = input.trim().uppercase()
        if (busy || role != Role.NONE || c.isEmpty()) return
        busy = true
        status = "正在加入 $c …"
        worker.execute {
            try {
                // 先在当前服务器上找（局域网联机时房间多半开在这里），没有再找 Firebase
                val tries = listOfNotNull(ServerTransport.takeIf { it.ready() }, Firebase.takeIf { it.configured })
                if (tries.isEmpty()) return@execute fail("还没配置 Firebase（firebase.properties）")
                var found: Pair<PartyTransport, JsonElement>? = null
                var error = ""
                for (candidate in tries) {
                    if (!candidate.ensureAuth()) {
                        error = connectError(candidate, "连不上 Firebase（" + candidate.lastStatus + "）")
                        continue
                    }
                    candidate.syncClock()
                    val got = candidate.get("rooms/$c")
                    if (got == null) {
                        // 读失败（null）和房间不存在（读到空值）分开说
                        error = connectError(candidate, "加入失败（" + candidate.lastStatus + "）")
                        continue
                    }
                    if (!got.isJsonObject) {
                        if (error.isEmpty()) error = "房间 $c 不存在"
                        continue
                    }
                    found = candidate to got
                    break
                }
                val (net, room) = found ?: return@execute fail(error.ifEmpty { "房间 $c 不存在" })
                transport = net
                if (isAbandoned(room.asJsonObject)) return@execute fail("房间 $c 已经没人了")
                val protocol = room.asJsonObject.get("protocol")?.asInt ?: 1
                if (protocol !in 1..3) return@execute fail("This room requires a newer DangoMusic version.")
                val me = JsonObject().apply {
                    addProperty("name", myName())
                    add("lastSeen", sv())
                }
                startAtSupported = true
                forceHostSend = false
                lastHardSyncNano = 0L
                optimisticUntilNano = 0L
                lastClockResyncNano = System.nanoTime()
                if (net.put("rooms/$c/members/${net.uid}", me) == null) {
                    return@execute fail(connectError(net, "加入失败（" + net.lastStatus + "）"))
                }
                code = c
                role = Role.MEMBER
                roomProtocol = protocol
                requestedKey = ""
                MusicPlayer.followMode = true
                if (MusicPlayer.current?.source == MusicSource.LOCAL) {
                    MusicPlayer.stop()
                    MusicPlayer.message = PlaybackPolicy.LOCAL_IN_PARTY
                }
                lastHeartbeat = System.currentTimeMillis()
                beginSession()
                apply(room.asJsonObject)
                notifyTick()
                startListening()
                status = ""
            } finally {
                busy = false
            }
        }
    }

    fun leave() {
        if (role == Role.NONE) return
        worker.execute { leaveNow() }
    }

    private fun leaveNow() {
        val c = code
        val wasHost = role == Role.HOST
        abandonLocally()
        try {
            val net = transport
            if (wasHost) net.delete("rooms/$c") else net.delete("rooms/$c/members/${net.uid}")
        } catch (_: Exception) {
        }
    }

    /** 只清本地状态，不动数据库 */
    private fun abandonLocally() {
        stopListen?.invoke()
        stopListen = null
        mirror.clear()
        role = Role.NONE
        code = ""
        hostUid = ""
        hostName = ""
        members = emptyList()
        remote = null
        memberControl = null
        pendingReq = null
        roomProtocol = 1
        requestedKey = ""
        optimisticUntilNano = 0L
        optimisticRemoteAt = 0L
        lastHardSyncNano = 0L
        forceHostSend = false
        startAtSupported = true
        sentKey = ""
        sentStartAt = 0L
        MusicPlayer.followMode = false
        MusicPlayer.clearPendingHostStart()
        reportedRoom = ""
        failureTracker.reset()
        knownTrackNames.clear()
        failureNotice = null
        hardSyncCount = 0
        lastDriftMs = null
        roomList = emptyList()
        roomListLoading = false
        roomListSupported = null
        roomListAt = 0L
    }

    /** 加入 / 创建新房间时清空上一间房的去重与诊断状态（房间列表也刷新） */
    private fun beginSession() {
        failureTracker.reset()
        knownTrackNames.clear()
        failureNotice = null
        hardSyncCount = 0
        lastDriftMs = null
        roomList = emptyList()
        roomListLoading = false
        roomListAt = 0L
    }

    /** 成员：重新和房主对齐（自己点了别的歌之后想回来时用） */
    fun resync() {
        requestedKey = ""
        optimisticUntilNano = 0L
        optimisticRemoteAt = 0L
        lastHardSyncNano = 0L
        hardSyncCount = 0
        lastDriftMs = null
    }

    /** 房主：打开 / 关闭"允许成员控制" */
    fun setMemberControl(on: Boolean) {
        if (role != Role.HOST) return
        val c = code
        memberControl = on
        worker.execute {
            if (transport.patch("rooms/$c", JsonObject().apply { addProperty("memberControl", on) }) == null && code == c) {
                status = connectError(transport, "设置失败（" + transport.lastStatus + "）")
            }
        }
    }

    // ---------------------------------------------------------------- 成员：把操作交给房主

    /** 成员点了一首歌：本地先开始加载（快一点），同时请房主切过去 */
    fun requestPlay(track: NeteaseTrack) = requestPlayList(listOf(track), 0)

    /**
     * 成员在列表里点了一首（或者"播放全部"）：本地先开始加载这首，同时把列表交给房主，房主换成这个列表从这首开始放。
     * 列表太长时只带这首前后的一段（最多 [PartyRequest.MAX_TRACKS] 首）
     */
    fun requestPlayList(tracks: List<NeteaseTrack>, start: Int) {
        val track = tracks.getOrNull(start) ?: return
        if (track.source == MusicSource.LOCAL) {
            status = PlaybackPolicy.LOCAL_IN_PARTY
            return
        }
        if (!canControl || !supportsSource(track.source)) return
        if (me.sorihiko.dango.music.CloudDrives.privateTrack(track)) {
            status = PlaybackPolicy.PRIVATE_CLOUD_IN_PARTY
            return
        }
        requestedKey = track.key
        optimisticRemoteAt = remote?.at ?: 0L
        optimisticUntilNano = System.nanoTime() + 4_000_000_000L
        MusicPlayer.playTrackAt(track, { 0L }, false)
        val from = (start - PartyRequest.MAX_TRACKS / 4).coerceIn(0, maxOf(0, tracks.size - PartyRequest.MAX_TRACKS))
        val list = tracks.subList(from, minOf(tracks.size, from + PartyRequest.MAX_TRACKS))
            .filter { supportsSource(it.source) && !me.sorihiko.dango.music.CloudDrives.privateTrack(it) }
        sendRequest(PartyRequest.PLAY, 0L, track, if (list.size > 1) list else emptyList())
    }

    fun requestNext() = sendRequest(PartyRequest.NEXT, 0L, null)

    fun requestPrev() = sendRequest(PartyRequest.PREV, MusicPlayer.positionMs, null)

    /** 拖进度 / 暂停 / 继续：本地已经先生效了，这里只是告诉房主，并在房主的新状态到之前先别把自己拉回去 */
    fun requestState(op: String, pos: Long) {
        optimisticRemoteAt = remote?.at ?: 0L
        optimisticUntilNano = System.nanoTime() + 2_500_000_000L
        sendRequest(op, pos, null)
    }

    private fun sendRequest(op: String, pos: Long, track: NeteaseTrack?, tracks: List<NeteaseTrack> = emptyList()) {
        if (!canControl) return
        val c = code
        worker.execute {
            val net = transport
            val r = PartyRequest(newCode(), net.uid, myName(), op, pos, 0L, track, tracks)
            var ok = net.put("rooms/$c/req", PartyRequest.writeFitted(r, sv())) != null
            if (!ok && tracks.isNotEmpty() && (net.lastStatus == 401 || net.lastStatus == 403 || net.lastStatus == 413) && code == c) {
                // 401 / 403：房间所在的 Firebase 还是旧的数据库规则（不认识整个列表）；
                // 413：中转仍嫌请求太大（比如部署的 Worker 上限更小）。都退回只发这一首
                val single = PartyRequest(newCode(), net.uid, myName(), op, pos, 0L, track)
                ok = net.put("rooms/$c/req", PartyRequest.write(single, sv())) != null
            }
            if (!ok && code == c) {
                // 401 / 403：数据库规则里还没有 req 这一条
                status = if (net.lastStatus == 401 || net.lastStatus == 403) "成员控制被数据库拒绝了，请房间所在的 Firebase 更新数据库规则"
                    else connectError(net, "操作没发出去（" + net.lastStatus + "）")
                resync()
            }
        }
    }

    /** 连不上时告诉玩家卡在哪：登录服务、数据库还是代理；服务器拒绝等其他情况用 [fallback] */
    private fun connectError(net: PartyTransport, fallback: String): String = if (net === ServerTransport) {
        if (net.lastFailure == PartyTransport.Failure.REJECTED) "The server rejected this Listen Together action." else "Cannot reach Listen Together on this server. Please retry."
    } else when (net.lastFailure) {
        PartyTransport.Failure.AUTH_UNREACHABLE -> "连不上 Google 登录服务。国内网络通常需要开代理，可在“连接方式”里设置"
        PartyTransport.Failure.SERVER_UNREACHABLE -> "连不上 Firebase 数据库。国内网络通常需要开代理，可在“连接方式”里设置"
        PartyTransport.Failure.PROXY_UNREACHABLE -> "代理连不上。请确认代理软件已打开、端口正确，或在“连接方式”里换一种"
        PartyTransport.Failure.RELAY_UNREACHABLE -> "中转和直连 Firebase 都连不上。请检查网络，或在“连接方式”里开代理"
        else -> fallback
    }

    private fun fail(msg: String) {
        status = msg
        busy = false
    }

    // ---------------------------------------------------------------- 房间变化

    private fun startListening() {
        stopListen?.invoke()
        mirror.clear()
        val c = code
        stopListen = transport.listen("rooms/$c") { e ->
            // 已经退出 / 换了房间时，旧连接最后推来的一条不要混进来
            if (code != c) return@listen
            mirror.apply(e)
            // 变化可能一下来好几条（比如几个人的心跳），合并成一次处理
            if (refreshPending.compareAndSet(false, true)) {
                worker.execute {
                    refreshPending.set(false)
                    if (code != c || role == Role.NONE) return@execute
                    onRoomChanged()
                }
            }
        }
    }

    private fun onRoomChanged() {
        val gone = mirror.read { room ->
            when {
                room == null -> "closed"
                (room.get("host")?.takeIf { it.isJsonPrimitive }?.asString ?: "").let { hostUid.isNotEmpty() && it != hostUid } -> "taken"
                else -> {
                    apply(room)
                    null
                }
            }
        }
        when (gone) {
            "closed" -> if (role == Role.MEMBER) {
                leaveNow()
                status = "房主关闭了房间"
            }
            // 掉线太久，房间码已经被别人的新房间接管了：本地退出，别去碰别人的房间
            "taken" -> {
                abandonLocally()
                status = "房间已失效（掉线太久），请重新创建或加入"
            }
        }
        // 推送来了新状态：立刻唤醒跟随 / 房主循环，不等 100ms 轮询
        notifyTick()
    }

    private fun apply(room: JsonObject) {
        hostUid = room.get("host")?.asString ?: ""
        hostName = room.get("hostName")?.asString ?: ""
        memberControl = room.get("memberControl")?.takeIf { it.isJsonPrimitive }?.asBoolean
        val now = transport.serverNow()

        val st = room.get("state") as? JsonObject
        val parsedRemote = if (st == null) null else try {
            val track = PartyTrackCodec.read(st)
            if (track == null || !supportsSource(track.source)) null else RemoteState(
                track = track,
                pos = st.get("pos")?.asLong ?: 0L,
                playing = st.get("playing")?.asBoolean ?: false,
                at = st.get("at")?.asLong ?: now,
                // 可选字段：只有正数才认，旧版房主没有这个字段（null）
                startAt = st.get("startAt")?.takeIf { it.isJsonPrimitive }?.asLong?.takeIf { it > 0L },
            )
        } catch (_: Exception) {
            null
        }
        remote = parsedRemote
        parsedRemote?.track?.let(::rememberTrack)

        val parsedMembers = (room.get("members") as? JsonObject)?.entrySet()?.mapNotNull { (uid, v) ->
            val o = v as? JsonObject ?: return@mapNotNull null
            val seen = o.get("lastSeen")?.let { if (it.isJsonPrimitive) it.asLong else 0L } ?: 0L
            if (now - seen > MEMBER_TIMEOUT_MS) null else Member(uid, o.get("name")?.asString ?: "?", o.get("failedTrack")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
        }?.sortedBy { if (it.uid == hostUid) 0 else 1 } ?: emptyList()
        members = parsedMembers
        observeMemberFailures(parsedMembers)

        if (role == Role.HOST) {
            val r = PartyRequest.read(room.get("req") as? JsonObject)
            if (PartyRequest.accept(r, lastReqId, hostUid, parsedMembers.map { it.uid }, memberControl == true, now)) {
                lastReqId = r!!.id
                pendingReq = r
            } else if (r != null && lastReqId.isEmpty()) {
                // 刚开房 / 刚收到第一条快照时留着的旧请求：记下来，不执行
                lastReqId = r.id
            }
        }
    }

    /** 当前房间正在播放的歌曲 key（房主用自己的播放器，成员用房主同步来的状态） */
    fun currentTrackKey(): String? {
        if (role == Role.HOST) return MusicPlayer.current?.key ?: remote?.track?.key
        if (role == Role.MEMBER) return remote?.track?.key
        return null
    }

    /** 成员列表用：该成员是否在当前歌曲上失败；返回可显示的歌名，否则 null */
    fun failureFor(member: Member): String? {
        val cur = currentTrackKey() ?: return null
        val key = failureTracker.activeFor(member.uid, cur)
            ?: member.failedTrack.takeIf { it.isNotEmpty() && it == cur }
            ?: return null
        return resolveTrackName(key)
    }

    private fun rememberTrack(track: NeteaseTrack?) {
        if (track == null || track.name.isEmpty()) return
        if (knownTrackNames.size > 512) knownTrackNames.clear()
        knownTrackNames[track.key] = track.name
    }

    private fun resolveTrackName(key: String): String =
        knownTrackNames[key]
            ?: MusicPlayer.current?.takeIf { it.key == key }?.name
            ?: remote?.track?.takeIf { it.key == key }?.name
            ?: MusicPlayer.queue.firstOrNull { it.key == key }?.name
            ?: I18n.text("this song")

    private fun observeMemberFailures(list: List<Member>) {
        if (role == Role.NONE) return
        val notices = failureTracker.observe(list, currentTrackKey(), ::resolveTrackName, role == Role.HOST)
        if (notices.isEmpty()) return
        val first = notices[0]
        failureNoticeSerial++
        failureNotice = FailureNotice(failureNoticeSerial, first.memberName, first.trackName, notices.size)
        DangoLogger.info("Listen Together: {} member playback failure notice(s)", notices.size)
    }

    /**
     * 只读同步诊断快照：传输层、最新 RTT、时钟偏移 / 估计误差、当前 drift、
     * PcmDriftCorrector 状态与硬纠正次数。不发起网络请求，可在渲染线程调用。
     */
    fun diagnostics(): SyncDiagnostics {
        val net = transport
        val drift = if (role == Role.MEMBER) lastDriftMs else null
        val offset = (net.serverNow() - System.currentTimeMillis()).toDouble()
        return SyncDiagnostics(
            transport = if (net === ServerTransport) "Server" else "Firebase",
            rttMs = net.clockRttMs,
            clockOffsetMs = kotlin.math.round(offset).toLong(),
            clockErrorMs = net.clockErrorMs,
            driftMs = drift,
            correctorBypassed = MusicPlayer.driftBypassed,
            correctorRatio = MusicPlayer.driftRatio,
            waitingStartAt = MusicPlayer.partyStartWaiting,
            hardSyncCount = hardSyncCount,
        )
    }

    @Volatile private var reportedRoom = ""
    private var reportedFailure = ""
    private var lastReport = 0L

    /** 只同步歌曲引用和失败状态，不发送平台错误文本、账号或会员信息。 */
    private fun reportPlayback() {
        val c = code
        if (role == Role.NONE || c.isEmpty()) { reportedRoom = ""; return }
        if (reportedRoom != c) { reportedRoom = c; reportedFailure = ""; lastReport = 0L }
        val failure = if (MusicPlayer.state == MusicPlayer.State.ERROR) MusicPlayer.current?.key.orEmpty() else ""
        val now = System.currentTimeMillis()
        if (failure == reportedFailure || now - lastReport < 5000) return
        lastReport = now
        val net = transport
        val result = net.patch("rooms/$c/members/${net.uid}", JsonObject().apply { addProperty("failedTrack", failure) })
        if (result != null && code == c) reportedFailure = failure
        else lastReport = now + 55000 // 旧规则或网络故障时每分钟最多重试一次。
    }

    private fun heartbeat() {
        lastHeartbeat = System.currentTimeMillis()
        val c = code
        if (c.isEmpty()) return
        val net = transport
        net.patch("rooms/$c/members/${net.uid}", JsonObject().apply { add("lastSeen", sv()) })
    }

    // ---------------------------------------------------------------- 房主：把自己的播放状态发出去

    private fun hostTick() {
        pendingReq?.let {
            pendingReq = null
            runRequest(it)
        }
        val cur = MusicPlayer.current ?: return
        rememberTrack(cur)
        failureTracker.switchTrack(cur.key)
        if (!supportsSource(cur.source)) return
        if (me.sorihiko.dango.music.CloudDrives.privateTrack(cur)) return
        // 房主准备齐播：先等 MusicPlayer 给出 startAt 信息（一般几毫秒），期间别发旧状态的抢跑包
        if (MusicPlayer.hostStartArmed() && MusicPlayer.pendingHostStart(cur.key) == null) return
        val scheduled = MusicPlayer.pendingHostStart(cur.key)
        if (scheduled != null) {
            if (sentKey != cur.key || !sentPlaying || sentStartAt != scheduled.startAt) {
                sendScheduled(cur, scheduled.posMs, scheduled.startAt)
                forceHostSend = false
            }
            return
        }
        val st = MusicPlayer.state
        val now = System.currentTimeMillis()
        if (st == MusicPlayer.State.LOADING || st == MusicPlayer.State.ERROR) {
            // 切歌了先告诉大家开始加载这首（暂停状态），真正开始放时再发一次
            if (cur.key != sentKey || forceHostSend) {
                send(cur, 0L, false)
                forceHostSend = false
            }
            return
        }
        val playing = st == MusicPlayer.State.PLAYING
        // pos 和 at 取相邻时刻（pos 是 MusicPlayer 按声卡实际播放位置算出的真实位置；
        // at 用 transport.serverNow()，其中已经包含对时补偿，这里不再重复扣半 RTT）
        val pos = MusicPlayer.positionMs
        val at = transport.serverNow()
        val predicted = sentPos + if (sentPlaying) now - sentAt else 0L
        val changed = forceHostSend || cur.key != sentKey || playing != sentPlaying ||
            abs(pos - predicted) > 250 || now - sentAt > STATE_REFRESH_MS
        if (changed) {
            send(cur, pos, playing, at)
            forceHostSend = false
        }
    }

    /** 房主执行成员的请求（不用确认），执行完 [hostTick] 会照常把新状态发出去 */
    private fun runRequest(r: PartyRequest) {
        DangoLogger.info("Listen Together: member request {}", r.op)
        r.track?.let(::rememberTrack)
        r.tracks.forEach(::rememberTrack)
        when (r.op) {
            PartyRequest.PLAY -> r.track?.let { track ->
                if (!supportsSource(track.source)) return@let
                // 成员带了整个列表：换成这个列表，从成员点的那首开始；没带（旧版本）就插在当前这首后面
                val list = r.tracks.filter { supportsSource(it.source) }
                val at = list.indexOfFirst { it.key == track.key }
                if (list.size > 1 && at >= 0) MusicPlayer.playQueue(list, at) else MusicPlayer.playNext(track)
            }
            PartyRequest.NEXT -> MusicPlayer.next()
            PartyRequest.PREV -> MusicPlayer.prev()
            PartyRequest.SEEK, PartyRequest.PAUSE, PartyRequest.RESUME -> {
                val st = MusicPlayer.state
                if (st != MusicPlayer.State.PLAYING && st != MusicPlayer.State.PAUSED) return
                val play = if (r.op == PartyRequest.SEEK) st == MusicPlayer.State.PLAYING else r.op == PartyRequest.RESUME
                // 请求在路上花的时间补上：成员那边一直在放的话，现在应该已经放到后面了
                val travel = if (r.op != PartyRequest.PAUSE && play) (transport.serverNow() - r.at).coerceIn(0L, 5000L) else 0L
                val target = r.pos + travel
                val here = MusicPlayer.positionMs
                if (r.op != PartyRequest.SEEK && abs(here - target) < 1500) {
                    if ((st == MusicPlayer.State.PLAYING) != play) MusicPlayer.togglePause()
                } else {
                    MusicPlayer.syncTo(target, play)
                }
            }
        }
        // 马上把新状态发出去，不等进度差够大
        sentAt = 0L
        sentKey = ""
        sentStartAt = 0L
        forceHostSend = true
    }

    /**
     * 房主立即写普通状态（不含 startAt）：pos 是 at 时刻的歌曲位置。
     * 注意 at 由调用方在读取 pos 的相邻时刻用 transport.serverNow() 采样（已经补偿过对时），这里不再二次扣 RTT。
     */
    private fun send(t: NeteaseTrack, pos: Long, playing: Boolean, at: Long = transport.serverNow()) {
        val now = System.currentTimeMillis()
        sentKey = t.key
        sentPlaying = playing
        sentPos = pos
        sentAt = now
        sentStartAt = 0L
        val o = PartyTrackCodec.write(t).apply {
            addProperty("pos", pos)
            addProperty("playing", playing)
            addProperty("at", at)
        }
        putState(o, false)
    }

    /**
     * 房主卡点齐播状态：pos 是 startAt 时刻的位置（at == startAt），并附带可选 startAt。
     * 兼容：旧 Firebase 规则不认识 startAt 时回退为只写旧字段（at/pos 语义不变），并关闭本房间后续 startAt。
     */
    private fun sendScheduled(t: NeteaseTrack, pos: Long, startAt: Long) {
        val now = System.currentTimeMillis()
        val serverNow = transport.serverNow()
        // 本地预计在什么时候到达 pos（用于 hostTick 的进度预测；不是网络时间）
        val localAt = now + (startAt - serverNow).coerceAtLeast(0L)
        sentKey = t.key
        sentPlaying = true
        sentPos = pos
        sentAt = localAt
        sentStartAt = startAt
        val o = PartyTrackCodec.write(t).apply {
            addProperty("pos", pos)
            addProperty("playing", true)
            addProperty("at", startAt)
            addProperty("startAt", startAt)
        }
        putState(o, true)
    }

    private fun putState(o: JsonObject, hasStartAt: Boolean) {
        val c = code
        val net = transport
        val ok = net.put("rooms/$c/state", o) != null
        if (!ok && hasStartAt && code == c && (net.lastStatus == 401 || net.lastStatus == 403)) {
            // 旧 Firebase 规则 state 下 $other=false，不认识 startAt 会整条拒绝：
            // 退回旧字段保证 1.8.x 房间协议仍能写；at/pos 语义保持不变（at 仍是 pos 对应时刻）。
            startAtSupported = false
            o.remove("startAt")
            net.put("rooms/$c/state", o)
        }
    }

    // ---------------------------------------------------------------- 成员：跟着房主放

    private fun expectedPos(s: RemoteState, now: Long = transport.serverNow()): Long {
        if (!s.playing) return s.pos
        val sa = s.startAt
        return if (sa != null) {
            if (now < sa) s.pos else s.pos + (now - sa)
        } else {
            s.pos + (now - s.at).coerceAtLeast(0L)
        }
    }

    private fun followTick() {
        val s = remote
        if (s == null) {
            lastDriftMs = null
            return
        }
        val cur = MusicPlayer.current
        if (cur?.key != s.track.key || (MusicPlayer.state == MusicPlayer.State.ERROR && requestedKey != s.track.key)) {
            lastDriftMs = null
            if (requestedKey != s.track.key) {
                requestedKey = s.track.key
                MusicPlayer.playTrackAt(s.track, { expectedPos(s) }, !s.playing)
                lastHardSyncNano = System.nanoTime()
            }
            return
        }
        val st = MusicPlayer.state
        if (st == MusicPlayer.State.LOADING || st == MusicPlayer.State.ERROR) {
            lastDriftMs = null
            return
        }
        val nowNano = System.nanoTime()
        // 房主已经针对这次本地操作写出新状态：乐观保护立刻结束，马上按房主状态对齐
        if (optimisticUntilNano != 0L && s.at != optimisticRemoteAt) optimisticUntilNano = 0L
        if (nowNano < optimisticUntilNano) return

        val nowServer = transport.serverNow()
        val exp = expectedPos(s, nowServer)
        val localPlaying = st == MusicPlayer.State.PLAYING
        val startAt = s.startAt
        val scheduledWait = s.playing && startAt != null && nowServer < startAt
        if (scheduledWait && localPlaying && !MusicPlayer.isPartyStartWaiting()) {
            // 房主已经排好 startAt 齐播：本地若提前放起来了，回到 pos 等同一个 startAt
            lastDriftMs = null
            MusicPlayer.syncTo(s.pos, true)
            lastHardSyncNano = nowNano
            return
        }
        if (s.playing != localPlaying) {
            // 播放 / 暂停切换立即对齐（带 startAt 时 MusicPlayer 解码线程会等到 startAt 再出声）
            lastDriftMs = null
            MusicPlayer.syncTo(exp, s.playing)
            lastHardSyncNano = nowNano
            return
        }
        val drift = MusicPlayer.positionMs - exp
        lastDriftMs = drift.toDouble()
        val threshold = if (s.playing) HARD_SYNC_MS else PAUSED_SYNC_MS
        if (abs(drift) > threshold && nowNano - lastHardSyncNano >= HARD_SYNC_COOLDOWN_MS * 1_000_000L) {
            // 播放中 > 350ms 不靠重采样变调追，直接硬 seek；20..350ms 交给 PcmDriftCorrector
            lastDriftMs = null
            MusicPlayer.syncTo(exp, s.playing)
            lastHardSyncNano = nowNano
            hardSyncCount++
        }
    }
}
