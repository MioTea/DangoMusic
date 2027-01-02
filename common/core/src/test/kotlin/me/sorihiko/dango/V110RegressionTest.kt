package me.sorihiko.dango

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.sorihiko.dango.music.*
import me.sorihiko.dango.party.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class V110RegressionTest {

    // ---------------------------------------------------------------- helpers

    private fun unpackMessage(frame: String): JsonObject {
        val p1 = frame.indexOf('|')
        val p2 = frame.indexOf('|', p1 + 1)
        val p3 = frame.indexOf('|', p2 + 1)
        return JsonParser().parse(frame.substring(p3 + 1)).asJsonObject
    }

    private fun synchsafe(n: Int): ByteArray =
        byteArrayOf(((n ushr 21) and 127).toByte(), ((n ushr 14) and 127).toByte(), ((n ushr 7) and 127).toByte(), (n and 127).toByte())

    private fun u32le(n: Int): ByteArray = byteArrayOf(n.toByte(), (n ushr 8).toByte(), (n ushr 16).toByte(), (n ushr 24).toByte())

    private fun writeU24(out: ByteArrayOutputStream, n: Int) {
        out.write((n ushr 16) and 255); out.write((n ushr 8) and 255); out.write(n and 255)
    }

    // ---------------------------------------------------------------- PartyServer listRooms

    @Test
    fun partyServerListRoomsReturnsOnlySanitizedActiveSummaries() {
        val host = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val memberActive = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val memberStale = UUID.fromString("00000000-0000-0000-0000-000000000003")
        val otherHost = UUID.fromString("00000000-0000-0000-0000-000000000004")
        val replies = ArrayList<JsonObject>()
        try {
            PartyServer.clear()
            PartyNet.link = object : PartyNet.Link {
                override fun toServer(frame: String): Boolean = true
                override fun toPlayer(player: UUID, frame: String) {
                    replies += unpackMessage(frame)
                }
            }
            val now = System.currentTimeMillis()
            fun send(player: UUID, msg: JsonObject): JsonObject {
                replies.clear()
                PartyServer.handle(player, msg)
                return replies.last()
            }
            fun roomJson(hostId: UUID, hostSeen: Long, extraReq: Boolean): JsonObject = JsonObject().apply {
                addProperty("host", hostId.toString())
                addProperty("hostName", "HostName")
                addProperty("memberControl", true)
                add("members", JsonObject().apply {
                    add(hostId.toString(), JsonObject().apply {
                        addProperty("name", "PrivateMemberName")
                        addProperty("lastSeen", hostSeen)
                    })
                    add(memberActive.toString(), JsonObject().apply {
                        addProperty("name", "ActiveMember")
                        addProperty("lastSeen", now)
                    })
                    add(memberStale.toString(), JsonObject().apply {
                        addProperty("name", "StaleMember")
                        addProperty("lastSeen", now - 200_000L)
                    })
                })
                add("state", JsonObject().apply {
                    addProperty("name", "Current Song")
                    addProperty("artists", "Singer A / Singer B")
                    addProperty("playing", true)
                    addProperty("cover", "https://example.invalid/secret-cover.jpg")
                })
                if (extraReq) add("req", JsonObject().apply {
                    addProperty("op", "play")
                    addProperty("byName", "PrivateRequester")
                    addProperty("secret", "should-never-leak")
                })
            }
            // 两个活跃房间 + 一个废弃房间
            val putA = send(host, JsonObject().apply {
                addProperty("id", 1); addProperty("op", "put"); addProperty("path", "rooms/D-ZZZZZ")
                add("value", roomJson(host, now, true))
            })
            assertEquals(200, putA.get("status").asInt)
            send(host, JsonObject().apply {
                addProperty("id", 2); addProperty("op", "put"); addProperty("path", "rooms/D-AAAAA")
                add("value", roomJson(host, now, false))
            })
            val putOld = send(otherHost, JsonObject().apply {
                addProperty("id", 3); addProperty("op", "put"); addProperty("path", "rooms/D-OLDRO")
                add("value", roomJson(otherHost, now - 700_000L, true))
            })
            assertEquals(200, putOld.get("status").asInt)

            val reply = send(memberActive, JsonObject().apply {
                addProperty("id", 4); addProperty("op", "listRooms")
            })
            assertEquals(200, reply.get("status").asInt)
            val rooms = reply.getAsJsonArray("rooms")
            assertEquals(2, rooms.size())
            val first = rooms[0].asJsonObject
            val second = rooms[1].asJsonObject
            assertEquals("D-AAAAA", first.get("code").asString)
            assertEquals("D-ZZZZZ", second.get("code").asString)
            assertEquals("HostName", second.get("hostName").asString)
            assertEquals(2, second.get("members").asInt) // host + fresh member; stale member ignored
            assertEquals("Current Song", second.get("track").asString)
            assertEquals("Singer A / Singer B", second.get("artists").asString)
            assertTrue(second.get("playing").asBoolean)
            assertTrue(second.get("memberControl").asBoolean)
            assertEquals(setOf("code", "hostName", "members", "track", "artists", "playing", "memberControl"),
                second.entrySet().map { it.key }.toSet())
            val dump = reply.toString()
            assertFalse(dump.contains("req"))
            assertFalse(dump.contains("PrivateRequester"))
            assertFalse(dump.contains("PrivateMemberName"))
            assertFalse(dump.contains("secret-cover"))
            assertFalse(dump.contains("D-OLDRO"))
        } finally {
            PartyServer.clear()
            PartyNet.link = null
        }
    }

    @Test
    fun serverTransportListRoomsDegradesGracefullyOnOldServer() {
        var mode = "old"
        var order = 1
        PartyNet.link = object : PartyNet.Link {
            override fun toServer(frame: String): Boolean {
                val msg = unpackMessage(frame)
                val id = msg.get("id").asLong
                val op = msg.get("op")?.asString.orEmpty()
                val reply = JsonObject().apply {
                    addProperty("re", id)
                    when (op) {
                        "hello" -> {
                            addProperty("status", 200); addProperty("protocol", PartyNet.PROTOCOL)
                            addProperty("uid", "test-uid"); addProperty("now", System.currentTimeMillis())
                        }
                        "time" -> { addProperty("status", 200); addProperty("now", System.currentTimeMillis()) }
                        "listRooms" -> if (mode == "old") addProperty("status", 400) else {
                            addProperty("status", 200)
                            add("rooms", JsonArray().apply {
                                add(JsonObject().apply {
                                    addProperty("code", "D-ROOM1"); addProperty("hostName", "Host")
                                    addProperty("members", 2); addProperty("track", "Song")
                                    addProperty("artists", "Artist"); addProperty("playing", true)
                                    addProperty("memberControl", true)
                                })
                            })
                        }
                        else -> addProperty("status", 400)
                    }
                }
                PartyNet.clientReceived("${order++}|0|1|$reply")
                return true
            }
            override fun toPlayer(player: UUID, frame: String) {}
        }
        try {
            PartyNet.clientDisconnected()
            assertTrue(ServerTransport.ready())
            assertEquals(RoomListResult.Unsupported, ServerTransport.listRooms())
            mode = "new"
            val result = ServerTransport.listRooms()
            assertTrue(result is RoomListResult.Ok)
            val rooms = (result as RoomListResult.Ok).rooms
            assertEquals(1, rooms.size)
            assertEquals("D-ROOM1", rooms[0].code)
            assertEquals(2, rooms[0].members)
            assertEquals("Song", rooms[0].track)
            assertTrue(rooms[0].memberControl)
        } finally {
            PartyNet.link = null
            PartyNet.clientDisconnected()
        }
    }

    // ---------------------------------------------------------------- member failures / diagnostics

    @Test
    fun memberFailureTrackerDeduplicatesAndClearsOnSwitchOrFix() {
        val tracker = MemberFailureTracker()
        val a = ListenParty.Member("uidA", "Alice", "track1")
        val b = ListenParty.Member("uidB", "Bob", "")
        val resolver = { key: String -> if (key == "track1") "Song One" else "Song Two" }
        val first = tracker.observe(listOf(a, b), "track1", resolver, host = true)
        assertEquals(1, first.size)
        assertEquals("Alice", first[0].memberName)
        assertEquals("Song One", first[0].trackName)
        assertEquals("track1", tracker.activeFor("uidA", "track1"))
        assertTrue(tracker.observe(listOf(a, b), "track1", resolver, host = true).isEmpty())

        // 修复（failedTrack 清空）后 active 清除，但同一成员同一首歌不会再次提醒
        val fixed = ListenParty.Member("uidA", "Alice", "")
        assertTrue(tracker.observe(listOf(fixed, b), "track1", resolver, host = true).isEmpty())
        assertNull(tracker.activeFor("uidA", "track1"))
        assertTrue(tracker.observe(listOf(a, b), "track1", resolver, host = true).isEmpty())

        // 另一个成员失败同一首歌要提醒一次
        val bFailed = ListenParty.Member("uidB", "Bob", "track1")
        assertEquals(1, tracker.observe(listOf(a, bFailed), "track1", resolver, host = true).size)

        // 切歌后旧失败状态清除
        tracker.switchTrack("track2")
        assertNull(tracker.activeFor("uidA", "track1"))
        assertTrue(tracker.observe(listOf(a, bFailed), "track2", resolver, host = true).isEmpty())
        assertNull(tracker.activeFor("uidA", "track2"))

        // 退出 / 重建房间后清空去重记忆
        tracker.reset()
        assertEquals(1, tracker.observe(listOf(a), "track1", resolver, host = true).size)
    }

    @Test
    fun syncDiagnosticsSnapshotFormatsAllFields() {
        val snapshot = ListenParty.SyncDiagnostics(
            transport = "Server",
            rttMs = 18,
            clockOffsetMs = -23,
            clockErrorMs = 9,
            driftMs = -12.4,
            correctorBypassed = false,
            correctorRatio = 1.004,
            waitingStartAt = true,
            hardSyncCount = 2,
        )
        val text = snapshot.summary()
        assertTrue(text, text.contains("Server"))
        assertTrue(text, text.contains("RTT 18ms ±9ms"))
        assertTrue(text, text.contains("offset -23ms"))
        assertTrue(text, text.contains("drift -12ms"))
        assertTrue(text, text.contains("PCM x1.004"))
        assertTrue(text, text.contains("wait startAt"))
        assertTrue(text, text.contains("hard 2"))

        val live = ListenParty.diagnostics()
        assertEquals("Firebase", live.transport)
        assertNull(live.driftMs)
        assertTrue(live.correctorBypassed)
        assertEquals(1.0, live.correctorRatio, 0.0)
    }

    // ---------------------------------------------------------------- audio probe / retry / UI policy

    private fun fakeMp3(kbps: Int, durationMs: Int): ByteArray {
        val table = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
        val idx = table.indexOf(kbps)
        require(idx > 0)
        val frameLen = 144 * kbps * 1000 / 44100
        val size = (kbps.toLong() * durationMs / 8L).toInt().coerceAtLeast(frameLen + 4)
        val bytes = ByteArray(size)
        fun headerAt(offset: Int) {
            bytes[offset] = 0xFF.toByte()
            bytes[offset + 1] = 0xFB.toByte()
            bytes[offset + 2] = ((idx shl 4) or 0).toByte()
            bytes[offset + 3] = 0x00
        }
        headerAt(0)
        if (frameLen + 4 <= size) headerAt(frameLen)
        return bytes
    }

    @Test
    fun audioProbeClassifiesFlacAndMp3AndQualitySatisfactionWorks() {
        val flac = minimalFlac(withFrame = false)
        val flacResult = AudioQualityProbe.inspect(flac, 1000)
        assertEquals(AudioQuality.LOSSLESS, flacResult.level)
        assertEquals("FLAC", flacResult.label)

        val lowMp3 = AudioQualityProbe.inspect(fakeMp3(128, 10_000), 10_000)
        assertEquals(AudioQuality.STANDARD, lowMp3.level)
        assertEquals("128K", lowMp3.label)
        val highMp3 = AudioQualityProbe.inspect(fakeMp3(320, 10_000), 10_000)
        assertEquals(AudioQuality.HIGH, highMp3.level)
        assertEquals("320K", highMp3.label)

        assertTrue(PlaybackQuality.satisfies(AudioQuality.STANDARD, AudioQuality.STANDARD))
        assertFalse(PlaybackQuality.satisfies(AudioQuality.STANDARD, AudioQuality.HIGH))
        assertFalse(PlaybackQuality.satisfies(AudioQuality.STANDARD, AudioQuality.LOSSLESS))
        assertTrue(PlaybackQuality.satisfies(AudioQuality.HIGH, AudioQuality.HIGH))
        assertTrue(PlaybackQuality.satisfies(AudioQuality.LOSSLESS, AudioQuality.HIGH))
        assertFalse(PlaybackQuality.satisfies(AudioQuality.HIGH, AudioQuality.LOSSLESS))
        assertTrue(PlaybackQuality.satisfies(AudioQuality.LOSSLESS, AudioQuality.LOSSLESS))
        assertEquals("FLAC", PlaybackQuality.describe(flac, 1000))
    }

    @Test
    fun qualityRetryHappensAtMostOncePerTrackAndTargetAndFallbackIsReported() {
        val budget = QualityRetryBudget()
        val low = AudioQuality.STANDARD
        val high = AudioQuality.HIGH
        // 第一次降档：允许自动重取一次
        assertTrue(QualityPolicy.shouldRetry(false, high, low, false, budget, "qq:track1"))
        // 同一次加载已经重试过，或者同曲同档位再次加载：都不再重试
        assertFalse(QualityPolicy.shouldRetry(false, high, low, true, budget, "qq:track1"))
        assertFalse(QualityPolicy.shouldRetry(false, high, low, false, budget, "qq:track1"))
        // 换目标档位 / 换歌各自有一次独立预算
        assertTrue(QualityPolicy.shouldRetry(false, AudioQuality.LOSSLESS, low, false, budget, "qq:track1"))
        assertTrue(QualityPolicy.shouldRetry(false, high, low, false, budget, "qq:track2"))
        // 实际达标 / 本地文件不触发自动网络重取
        assertFalse(QualityPolicy.shouldRetry(false, high, AudioQuality.HIGH, false, budget, "qq:track3"))
        assertFalse(QualityPolicy.shouldRetry(true, AudioQuality.LOSSLESS, low, false, budget, "local:track1"))

        // 模拟一次降档加载：首次低档触发重试，第二次仍低则接受并显示 fallback，不再循环
        var attempts = 0
        var accepted: AudioInspection? = null
        var retried = false
        val loaderBudget = QualityRetryBudget()
        while (attempts < 10) {
            attempts++
            val inspection = AudioInspection(low, "128K", "mp3", 128)
            if (QualityPolicy.shouldRetry(false, high, inspection.level, retried, loaderBudget, "netease:42")) {
                retried = true
                continue
            }
            accepted = inspection
            break
        }
        assertEquals(2, attempts)
        assertEquals(low, accepted!!.level)
        assertFalse(PlaybackQuality.satisfies(accepted.level, high))

        // 同一首歌再次从低档缓冲恢复：预算已用尽，不再请求
        attempts = 0
        retried = false
        while (attempts < 10) {
            attempts++
            val inspection = AudioInspection(low, "128K", "mp3", 128)
            if (QualityPolicy.shouldRetry(false, high, inspection.level, retried, loaderBudget, "netease:42")) {
                retried = true
                continue
            }
            accepted = inspection
            break
        }
        assertEquals(1, attempts)
    }

    // ---------------------------------------------------------------- ClockSync / PcmDriftCorrector / FlacReader

    @Test
    fun clockSyncRegression() {
        val sample = ClockSync.sample(1000L, 0L, 20_000_000L, 1020L)
        assertEquals(20.0, sample.rttMs, 0.0001)
        assertEquals(10.0, sample.errorMs, 0.0001)
        assertEquals(10.0, sample.offsetMs, 0.0001)
        val best = ClockSync.chooseBest(listOf(
            ClockSync.Sample(50.0, 80.0),
            ClockSync.Sample(15.0, 12.0),
            ClockSync.Sample(999.0, 9000.0),
            ClockSync.Sample(Double.NaN, 5.0),
        ))
        assertNotNull(best)
        assertEquals(12.0, best!!.rttMs, 0.0001)
        assertNull(ClockSync.chooseBest(listOf(ClockSync.Sample(0.0, 5000.0))))
    }

    @Test
    fun pcmDriftCorrectorRegression() {
        val corrector = PcmDriftCorrector(2, 48_000)
        val frames = 480
        val pcm = ShortArray(frames * 2) { (it % 1000).toShort() }

        val bypass = corrector.process(pcm, pcm.size, 10.0)
        assertSame(pcm, bypass)
        assertTrue(corrector.bypassed)
        assertEquals(1.0, corrector.lastRatio, 0.0)
        assertEquals(pcm.size, corrector.lastLength)

        corrector.process(pcm, pcm.size, 100.0)
        assertFalse(corrector.bypassed)
        assertEquals(1.02, corrector.lastRatio, 0.0001)
        assertEquals(1.0 / 1.02, corrector.lastStep, 0.0001)
        assertTrue(corrector.lastLength > pcm.size)

        corrector.process(pcm, pcm.size, -50.0)
        assertEquals(0.99, corrector.lastRatio, 0.0001)
        assertTrue(corrector.hardSyncRequested.not())

        val hard = corrector.process(pcm, pcm.size, 400.0)
        assertSame(pcm, hard)
        assertTrue(corrector.hardSyncRequested)
        assertTrue(corrector.bypassed)
        corrector.reset()
        assertFalse(corrector.hardSyncRequested)
        assertEquals(1.0, corrector.lastRatio, 0.0)
    }

    @Test
    fun flacReaderToleratesTrailingGarbageAfterDecodedFrame() {
        val bytes = minimalFlac(withFrame = true) + "ID3tail-garbage".toByteArray(StandardCharsets.US_ASCII)
        FlacReader(bytes).use { reader ->
            val block = reader.readFrame()
            assertNotNull(block)
            assertEquals(16, block!!.samples.size)
            assertEquals(44100, block.rate)
            assertEquals(1, block.channels)
            // 尾部的非 FLAC 标签不应抛异常，正常结束
            assertNull(reader.readFrame())
        }
    }

    private fun crc8(bytes: ByteArray): Int {
        var crc = 0
        for (b in bytes) {
            crc = crc xor (b.toInt() and 255)
            repeat(8) {
                crc = if ((crc and 0x80) != 0) ((crc shl 1) xor 0x07) else (crc shl 1)
                crc = crc and 0xFF
            }
        }
        return crc
    }

    private fun crc16(bytes: ByteArray): Int {
        var crc = 0
        for (b in bytes) {
            crc = crc xor ((b.toInt() and 255) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x8005) else (crc shl 1)
                crc = crc and 0xFFFF
            }
        }
        return crc
    }

    private fun minimalFlac(withFrame: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
        out.write(0x80); out.write(0); out.write(0); out.write(34)
        val info = ByteArray(34)
        info[1] = 16; info[3] = 16 // min / max block size = 16
        val total = 16L
        val packed = (44100L shl 44) or ((1L - 1) shl 41) or ((16L - 1) shl 36) or total
        ByteBuffer.wrap(info, 10, 8).putLong(packed)
        out.write(info)
        if (withFrame) {
            val frame = ByteArrayOutputStream()
            val header = byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x69, 0x08, 0x00, 0x0F)
            frame.write(header)
            frame.write(crc8(header))
            frame.write(0x00) // padding + CONSTANT subframe + no wasted bits
            frame.write(0x00); frame.write(0x00) // sample = 0
            val body = frame.toByteArray()
            val c16 = crc16(body)
            out.write(body)
            out.write((c16 ushr 8) and 255)
            out.write(c16 and 255)
        }
        return out.toByteArray()
    }

    // ---------------------------------------------------------------- Local music metadata / LRC / isolation

    private fun flacVorbisCommentBlock(entries: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(u32le(4)); out.write("test".toByteArray(StandardCharsets.UTF_8))
        out.write(u32le(entries.size))
        for ((k, v) in entries) {
            val bytes = "$k=$v".toByteArray(StandardCharsets.UTF_8)
            out.write(u32le(bytes.size)); out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun flacWithComments(title: String, artist: String, totalSamples: Long = 44100L): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
        val info = ByteArray(34)
        info[1] = 16; info[3] = 16
        val packed = (44100L shl 44) or ((1L - 1) shl 41) or ((16L - 1) shl 36) or totalSamples
        ByteBuffer.wrap(info, 10, 8).putLong(packed)
        out.write(0x00); out.write(0); out.write(0); out.write(34)
        out.write(info)
        val comments = flacVorbisCommentBlock(listOf("TITLE" to title, "ARTIST" to artist, "ALBUM" to "FLAC Album"))
        out.write(0x84); writeU24(out, comments.size); out.write(comments)
        return out.toByteArray()
    }

    private fun oggPage(headerType: Int, granule: Long, serial: Int, sequence: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray(StandardCharsets.US_ASCII))
        out.write(headerType); out.write(0) // header type, version 0
        out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(granule).array())
        out.write(u32le(serial)); out.write(u32le(sequence)); out.write(u32le(0)) // checksum ignored
        val segs = ArrayList<Int>()
        var left = body.size
        if (left == 0) {
            // no segments
        } else {
            while (left >= 255) { segs += 255; left -= 255 }
            segs += left
        }
        out.write(segs.size)
        for (s in segs) out.write(s)
        out.write(body)
        return out.toByteArray()
    }

    private fun oggVorbisFile(): ByteArray {
        val ident = ByteArrayOutputStream().apply {
            write(1); write("vorbis".toByteArray(StandardCharsets.US_ASCII))
            write(u32le(0)); write(2); write(u32le(44100)); write(u32le(0)); write(u32le(128000)); write(u32le(0))
            write(0xB8); write(1)
        }.toByteArray()
        val comments = ByteArrayOutputStream().apply {
            write(3); write("vorbis".toByteArray(StandardCharsets.US_ASCII))
            write(oggVorbisCommentData(listOf("TITLE" to "Ogg Song", "ARTIST" to "Ogg Artist")))
        }.toByteArray()
        val out = ByteArrayOutputStream()
        val serial = 12345
        out.write(oggPage(0x02, 0, serial, 0, ident))
        out.write(oggPage(0x00, 0, serial, 1, comments))
        out.write(oggPage(0x04, 44100L, serial, 2, ByteArray(0)))
        return out.toByteArray()
    }

    private fun oggVorbisCommentData(entries: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test".toByteArray(StandardCharsets.UTF_8)
        out.write(u32le(vendor.size)); out.write(vendor)
        out.write(u32le(entries.size))
        for ((k, v) in entries) {
            val bytes = "$k=$v".toByteArray(StandardCharsets.UTF_8)
            out.write(u32le(bytes.size)); out.write(bytes)
        }
        out.write(1) // framing bit
        return out.toByteArray()
    }

    private fun id3v2Mp3(title: String, artist: String): ByteArray {
        fun frame(id: String, value: String): ByteArray {
            val payload = byteArrayOf(3) + value.toByteArray(StandardCharsets.UTF_8)
            val out = ByteArrayOutputStream()
            out.write(id.toByteArray(StandardCharsets.US_ASCII))
            out.write(byteArrayOf((payload.size ushr 24).toByte(), (payload.size ushr 16).toByte(), (payload.size ushr 8).toByte(), payload.size.toByte()))
            out.write(0); out.write(0)
            out.write(payload)
            return out.toByteArray()
        }
        val body = frame("TIT2", title) + frame("TPE1", artist)
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(StandardCharsets.US_ASCII))
        out.write(3); out.write(0); out.write(0)
        out.write(synchsafe(body.size))
        out.write(body)
        // 补一段 320K MP3 帧供时长估算
        val mp3 = fakeMp3(320, 10_000)
        out.write(mp3)
        return out.toByteArray()
    }

    @Test
    fun localMusicMetadataLrcAndRoomIsolation() {
        val dir = Files.createTempDirectory("dango-local-test")
        try {
            val flacPath = dir.resolve("tagged.flac")
            Files.write(flacPath, flacWithComments("FLAC Song", "FLAC Artist", 88_200L))
            val mp3Path = dir.resolve("tagged.mp3")
            Files.write(mp3Path, id3v2Mp3("MP3 Song", "MP3 Artist"))
            val fallbackPath = dir.resolve("fallback-name.mp3")
            Files.write(fallbackPath, ByteArray(256) { 0x55 })
            val oggPath = dir.resolve("track.ogg")
            Files.write(oggPath, oggVorbisFile())
            val lrcPath = dir.resolve("tagged.lrc")
            Files.write(lrcPath, "[00:00.50]Hello local\n[00:02.00]Second line\n".toByteArray(StandardCharsets.UTF_8))

            // 不支持的格式必须跳过：WAV 没有解码器支持，Opus 也不支持
            Files.write(dir.resolve("unsupported.wav"), byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 0, 0, 0, 0))
            Files.write(dir.resolve("fake.flac"), "not flac at all".toByteArray(StandardCharsets.UTF_8))
            val opus = oggPage(0x02, 0, 99, 0, ("OpusHead" + "x".repeat(11)).toByteArray(StandardCharsets.US_ASCII))
            Files.write(dir.resolve("unsupported.opus"), opus)

            val flacInfo = LocalAudioMetadata.read(flacPath)!!
            assertEquals("FLAC Song", flacInfo.title)
            assertEquals(listOf("FLAC Artist"), flacInfo.artists)
            assertEquals("FLAC Album", flacInfo.album)
            assertEquals(2000L, flacInfo.durationMs)
            assertEquals("flac", flacInfo.format)

            val mp3Info = LocalAudioMetadata.read(mp3Path)!!
            assertEquals("MP3 Song", mp3Info.title)
            assertEquals(listOf("MP3 Artist"), mp3Info.artists)
            assertEquals("mp3", mp3Info.format)
            assertTrue("MP3 duration should be estimated", mp3Info.durationMs > 5000L)

            val fallbackInfo = LocalAudioMetadata.read(fallbackPath)!!
            assertEquals("fallback-name", fallbackInfo.title)
            assertTrue(fallbackInfo.artists.isEmpty())
            assertEquals("mp3", fallbackInfo.format)

            val oggInfo = LocalAudioMetadata.read(oggPath)!!
            assertEquals("Ogg Song", oggInfo.title)
            assertEquals(listOf("Ogg Artist"), oggInfo.artists)
            assertEquals(1000L, oggInfo.durationMs)
            assertEquals("ogg", oggInfo.format)
            assertNull(LocalAudioMetadata.read(dir.resolve("unsupported.wav")))
            assertNull(LocalAudioMetadata.read(dir.resolve("fake.flac")))
            assertNull(LocalAudioMetadata.read(dir.resolve("unsupported.opus")))

            val lyrics = LocalLyrics.lyrics(mp3Path)
            assertNotNull(lyrics)
            assertEquals(listOf("Hello local", "Second line"), lyrics!!.lines.map { it.text })

            val scanned = LocalMusicScanner.scan(listOf(dir))
            assertEquals(4, scanned.size)
            assertTrue(scanned.any { it.track.name == "FLAC Song" && it.track.source == MusicSource.LOCAL })
            assertTrue(scanned.any { it.track.name == "fallback-name" })
            assertTrue(scanned.none { it.track.name.contains("unsupported") })
            for (entry in scanned) {
                assertFalse(entry.track.nativeId.contains(dir.toString()))
                assertFalse(entry.track.nativeId.contains("/"))
                assertFalse(entry.track.key.contains(File.separator))
            }

            // 本地音乐源：通过 LocalMusic 对象异步扫描 / 缓存 / 搜索 / 歌词 / 读取
            val configDir = Files.createTempDirectory("dango-local-config")
            try {
                LocalMusic.useDataDir(configDir)
                assertEquals(LocalMusic.AddResult.ADDED, LocalMusic.addFolder(dir.toString()))
                assertEquals(LocalMusic.AddResult.DUPLICATE, LocalMusic.addFolder(dir.toString()))
                val deadline = System.currentTimeMillis() + 8_000L
                while (System.currentTimeMillis() < deadline && (LocalMusic.scanning || LocalMusic.tracks.size < 4)) Thread.sleep(25)
                assertEquals(4, LocalMusic.tracks.size)
                assertEquals(4, LocalMusic.playlist()!!.trackCount)
                assertEquals(1, LocalMusic.search("Ogg Artist").size)
                assertEquals(1, LocalMusic.search("fallback-name").size)
                val mp3Track = LocalMusic.tracks.first { it.name == "MP3 Song" }
                assertNotNull(LocalMusic.lyrics(mp3Track))
                assertNotNull(LocalMusic.readBytes(mp3Track))
                // 索引在磁盘上，并能重新加载
                assertTrue(Files.isRegularFile(configDir.resolve("local_music.json")))
                LocalMusic.removeFolder(dir.toString())
                val end = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < end && (LocalMusic.scanning || LocalMusic.tracks.isNotEmpty())) Thread.sleep(25)
                assertTrue(LocalMusic.tracks.isEmpty())
                assertNull(LocalMusic.playlist())
            } finally {
                LocalMusic.useDataDir(null)
                configDir.toFile().deleteRecursively()
            }

            // 一起听歌拦截与隐私：拒绝 LOCAL 源，编码器不写出本地曲目，房间内明确提示
            assertFalse(ListenParty.supportsSource(MusicSource.LOCAL))
            val localTrack = scanned.first { it.track.source == MusicSource.LOCAL }.track
            val encoded = JsonObject().apply {
                addProperty("source", "local"); addProperty("nativeId", localTrack.nativeId)
                addProperty("name", localTrack.name)
            }
            assertNull(PartyTrackCodec.read(encoded))
            try {
                PartyTrackCodec.write(localTrack)
                fail("Local tracks must not be serialized into party rooms")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            assertEquals(PlaybackPolicy.LOCAL_IN_PARTY,
                PlaybackPolicy.blockMessage(MusicSource.LOCAL, false, inRoom = true, sourceSupported = false))
            assertNull(PlaybackPolicy.blockMessage(MusicSource.LOCAL, false, inRoom = false, sourceSupported = true))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- QQ search parsing regression

    @Test
    fun qqSearchParsesDesktopMusicuAndLegacyShapes() {
        val desktop = JsonParser().parse("""
            {"body":{"song":{"list":[{
              "name":"Desktop Song","mid":"003vFve31uYrGp","interval":228,"id":760535113,
              "singer":[{"name":"周杰伦"},{"name":"Hosea"}],
              "file":{"media_mid":"003vFve31uYrGp"},
              "album":{"mid":"004TbYbW1uyTmq","name":"Album Name"}
            }]}}}
        """.trimIndent()).asJsonObject
        val parsed = QqMusicSource.parseSearch(desktop)
        assertEquals(1, parsed.size)
        val t = parsed[0]
        assertEquals("Desktop Song", t.name)
        assertEquals(listOf("周杰伦", "Hosea"), t.artists)
        assertEquals(228_000L, t.durationMs)
        assertEquals("003vFve31uYrGp", t.nativeId)
        assertEquals("003vFve31uYrGp", t.mediaId)
        assertEquals("004TbYbW1uyTmq", t.albumId)
        assertEquals("Album Name", t.albumName)
        assertEquals(760535113L, t.sourceSongId)
        assertEquals(MusicSource.QQ, t.source)

        val legacy = JsonParser().parse("""
            {"code":0,"data":{"song":{"list":[{
              "songmid":"legacyMid1","songname":"Legacy Song","singer":[{"name":"Legacy Artist"}],
              "interval":100,"albummid":"legacyAlbum","strMediaMid":"legacyMedia","songid":42
            }]}}}
        """.trimIndent()).asJsonObject
        val old = QqMusicSource.parseSearch(legacy)
        assertEquals(1, old.size)
        assertEquals("Legacy Song", old[0].name)
        assertEquals("legacyMid1", old[0].nativeId)
        assertEquals("legacyMedia", old[0].mediaId)
        assertEquals(100_000L, old[0].durationMs)
    }

    // ---------------------------------------------------------------- media key mapping

    @Test
    fun mediaKeyMappingsCoverRequestedActions() {
        assertEquals(MediaKeys.Action.TOGGLE_PLAY, MediaKeys.actionForSdlKey(1073742095))
        assertEquals(MediaKeys.Action.TOGGLE_PLAY, MediaKeys.actionForSdlKey(1073742086))
        assertEquals(MediaKeys.Action.TOGGLE_PLAY, MediaKeys.actionForSdlKey(1073742087))
        assertEquals(MediaKeys.Action.NEXT, MediaKeys.actionForSdlKey(1073742091))
        assertEquals(MediaKeys.Action.PREVIOUS, MediaKeys.actionForSdlKey(1073742092))
        assertNull(MediaKeys.actionForSdlKey(32))
        assertEquals(MediaKeys.Action.TOGGLE_PLAY, MediaKeys.actionForName("toggle"))
        assertEquals(MediaKeys.Action.NEXT, MediaKeys.actionForName("next"))
        assertEquals(MediaKeys.Action.NEXT, MediaKeys.actionForName("next"))
        assertEquals(MediaKeys.Action.PREVIOUS, MediaKeys.actionForName("prev"))
    }
}
