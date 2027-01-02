package me.sorihiko.dango.music

import java.nio.ByteBuffer

internal class AudioInspection(
    val level: AudioQuality,
    val label: String,
    val format: String,
    val bitrateKbps: Int,
)

/**
 * 每首歌 + 每个目标档位最多自动重取一次；全局有界，避免切歌 / 换音质后无限累积。
 * 只由自动重试逻辑消费，手动点击音质不会重置预算。
 */
internal class QualityRetryBudget(private val maxEntries: Int = 512) {
    private val claimed = LinkedHashSet<String>()

    private fun key(trackKey: String, quality: AudioQuality) = "$trackKey|${quality.name}"

    @Synchronized
    fun canRetry(trackKey: String, quality: AudioQuality): Boolean = key(trackKey, quality) !in claimed

    /** true = 这次自动重试是允许的（并记下已使用）；false = 已重试过，直接接受当前结果。 */
    @Synchronized
    fun claim(trackKey: String, quality: AudioQuality): Boolean {
        val k = key(trackKey, quality)
        if (!claimed.add(k)) return false
        while (claimed.size > maxEntries) {
            val first = claimed.iterator()
            if (!first.hasNext()) break
            first.next()
            first.remove()
        }
        return true
    }
}

/** 轻量 MPEG 帧头解析：供音质探测与本地音乐时长估算共用，不解码 PCM。 */
internal object MpegAudio {
    class FrameInfo(
        val offset: Int,
        val version: Int,
        val layer: Int,
        val bitrateKbps: Int,
        val sampleRate: Int,
        val channels: Int,
        val frameLength: Int,
        val samplesPerFrame: Int,
        val xingFrames: Long?,
        val xingBytes: Long?,
    )

    private val V1_L1 = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448, 0)
    private val V1_L2 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 0)
    private val V1_L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val V2_L1 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256, 0)
    private val V2_L23 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
    private val RATE_V1 = intArrayOf(44100, 48000, 32000)
    private val RATE_V2 = intArrayOf(22050, 24000, 16000)
    private val RATE_V25 = intArrayOf(11025, 12000, 8000)

    /** ID3v2 头部总长度（含 10 字节头和可选 footer）；不是 ID3 返回 0。 */
    fun id3v2Size(bytes: ByteArray, offset: Int = 0): Int {
        if (offset + 10 > bytes.size) return 0
        if (bytes[offset] != 'I'.code.toByte() || bytes[offset + 1] != 'D'.code.toByte() || bytes[offset + 2] != '3'.code.toByte()) return 0
        val major = bytes[offset + 3].toInt() and 255
        if (major !in 2..4) return 0
        if ((bytes[offset + 6].toInt() and 0x80) != 0 || (bytes[offset + 7].toInt() and 0x80) != 0 ||
            (bytes[offset + 8].toInt() and 0x80) != 0 || (bytes[offset + 9].toInt() and 0x80) != 0) return 0
        val size = ((bytes[offset + 6].toInt() and 127) shl 21) or ((bytes[offset + 7].toInt() and 127) shl 14) or
            ((bytes[offset + 8].toInt() and 127) shl 7) or (bytes[offset + 9].toInt() and 127)
        val footer = if (major == 4 && (bytes[offset + 5].toInt() and 0x10) != 0) 10 else 0
        return (10 + size + footer).coerceAtLeast(10)
    }

    fun parseHeader(bytes: ByteArray, offset: Int, limit: Int = bytes.size): FrameInfo? {
        if (offset < 0 || offset + 4 > limit || offset + 4 > bytes.size) return null
        val b0 = bytes[offset].toInt() and 255
        val b1 = bytes[offset + 1].toInt() and 255
        val b2 = bytes[offset + 2].toInt() and 255
        val b3 = bytes[offset + 3].toInt() and 255
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val versionBits = (b1 ushr 3) and 3
        val layerBits = (b1 ushr 1) and 3
        if (versionBits == 1 || layerBits == 0) return null
        val version = when (versionBits) { 3 -> 1; 2 -> 2; else -> 25 }
        val layer = 4 - layerBits
        val bitrateIdx = (b2 ushr 4) and 15
        val rateIdx = (b2 ushr 2) and 3
        if (bitrateIdx == 0 || bitrateIdx == 15 || rateIdx == 3) return null
        val table = when {
            version == 1 && layer == 1 -> V1_L1
            version == 1 && layer == 2 -> V1_L2
            version == 1 -> V1_L3
            layer == 1 -> V2_L1
            else -> V2_L23
        }
        val bitrate = table[bitrateIdx]
        if (bitrate <= 0) return null
        val rate = when (version) { 1 -> RATE_V1[rateIdx]; 2 -> RATE_V2[rateIdx]; else -> RATE_V25[rateIdx] }
        val padding = (b2 ushr 1) and 1
        val channels = if (((b3 ushr 6) and 3) == 3) 1 else 2
        val frameLength = when (layer) {
            1 -> (12 * bitrate * 1000 / rate + padding) * 4
            2 -> 144 * bitrate * 1000 / rate + padding
            else -> (if (version == 1) 144 else 72) * bitrate * 1000 / rate + padding
        }
        if (frameLength < 24) return null
        val samplesPerFrame = when (layer) {
            1 -> 384
            2 -> 1152
            else -> if (version == 1) 1152 else 576
        }
        var xingFrames: Long? = null
        var xingBytes: Long? = null
        if (layer == 3) {
            val side = when {
                version == 1 -> if (channels == 1) 17 else 32
                else -> if (channels == 1) 9 else 17
            }
            val tag = offset + 4 + side
            if (tag + 8 <= limit && tag + 8 <= bytes.size) {
                val n = String(bytes, tag, 4, Charsets.ISO_8859_1)
                if (n == "Xing" || n == "Info") {
                    val flags = ((bytes[tag + 4].toInt() and 255) shl 24) or ((bytes[tag + 5].toInt() and 255) shl 16) or
                        ((bytes[tag + 6].toInt() and 255) shl 8) or (bytes[tag + 7].toInt() and 255)
                    var p = tag + 8
                    if ((flags and 1) != 0 && p + 4 <= limit && p + 4 <= bytes.size) {
                        xingFrames = readU32(bytes, p)
                        p += 4
                    }
                    if ((flags and 2) != 0 && p + 4 <= limit && p + 4 <= bytes.size) {
                        xingBytes = readU32(bytes, p)
                    }
                }
            }
        }
        return FrameInfo(offset, version, layer, bitrate, rate, channels, frameLength, samplesPerFrame, xingFrames, xingBytes)
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 255) shl 24) or ((bytes[offset + 1].toLong() and 255) shl 16) or
            ((bytes[offset + 2].toLong() and 255) shl 8) or (bytes[offset + 3].toLong() and 255)

    /**
     * 在 [start, end) 里找第一个 MPEG 帧头。优先验证下一帧同步，找不到再接受孤立帧头
     * （极短 / 截断的文件仍能识别）。
     */
    fun findFirstFrame(bytes: ByteArray, start: Int, end: Int, requireNext: Boolean = false): FrameInfo? {
        val limit = minOf(end, bytes.size)
        var fallback: FrameInfo? = null
        var i = start.coerceAtLeast(0)
        while (i + 4 <= limit) {
            val frame = parseHeader(bytes, i, limit)
            if (frame != null) {
                if (!requireNext) return frame
                val next = i + frame.frameLength
                if (next + 4 <= limit) {
                    val nextFrame = parseHeader(bytes, next, limit)
                    if (nextFrame != null) return frame
                } else {
                    if (fallback == null) fallback = frame
                }
            }
            i++
        }
        return fallback
    }

    fun firstFrame(bytes: ByteArray): FrameInfo? {
        val id3 = id3v2Size(bytes)
        val start = id3.coerceAtMost(bytes.size)
        val end = minOf(bytes.size, start + 512 * 1024)
        return findFirstFrame(bytes, start, end, true) ?: findFirstFrame(bytes, start, end, false)
    }

    fun durationMs(bytes: ByteArray, fileSize: Long, frame: FrameInfo?, id3Bytes: Int): Long {
        if (frame == null) return 0L
        frame.xingFrames?.let { frames ->
            if (frames > 0 && frame.sampleRate > 0) return frames * frame.samplesPerFrame * 1000L / frame.sampleRate
        }
        if (frame.bitrateKbps <= 0) return 0L
        var audioBytes = fileSize - id3Bytes
        if (bytes.size >= 128 && bytes[bytes.size - 128] == 'T'.code.toByte() && bytes[bytes.size - 127] == 'A'.code.toByte() && bytes[bytes.size - 126] == 'G'.code.toByte()) {
            audioBytes -= 128
        }
        if (audioBytes <= 0) return 0L
        return audioBytes * 8L / frame.bitrateKbps
    }
}

/** 质量重取决策（纯逻辑）：本地文件与服务端都不重复轰炸；每首歌每目标档位最多自动重取一次。 */
internal object QualityPolicy {
    fun shouldRetry(
        local: Boolean,
        wanted: AudioQuality,
        actual: AudioQuality,
        alreadyRetried: Boolean,
        budget: QualityRetryBudget,
        trackKey: String,
    ): Boolean = !local && !alreadyRetried && !PlaybackQuality.satisfies(actual, wanted) && budget.claim(trackKey, wanted)
}

internal object AudioQualityProbe {
    fun inspect(bytes: ByteArray, durationMs: Long): AudioInspection {
        val kind = Mp3Probe.kind(bytes)
        if (kind == "flac" && validFlac(bytes)) {
            val kbps = bitrate(bytes.size.toLong(), durationMs)
            return AudioInspection(AudioQuality.LOSSLESS, "FLAC", "flac", kbps)
        }
        val frame = MpegAudio.firstFrame(bytes)
        val kbps = if (durationMs > 0L) bitrate(bytes.size.toLong(), durationMs) else frame?.bitrateKbps ?: 0
        val label = when {
            kbps <= 0 -> if (frame != null) "${frame.bitrateKbps}K" else ""
            kbps >= 280 -> "320K"
            kbps >= 170 -> "192K"
            kbps >= 100 -> "128K"
            else -> "${kbps}K"
        }
        val level = when {
            kbps >= 170 -> AudioQuality.HIGH
            else -> AudioQuality.STANDARD
        }
        val format = when {
            kind == "ogg-vorbis" -> "ogg"
            frame != null -> "mp3"
            kind == "flac" -> "flac-invalid"
            else -> kind
        }
        return AudioInspection(level, label, format, kbps)
    }

    fun validFlac(bytes: ByteArray): Boolean {
        if (bytes.size < 42) return false
        if (bytes[0] != 'f'.code.toByte() || bytes[1] != 'L'.code.toByte() || bytes[2] != 'a'.code.toByte() || bytes[3] != 'C'.code.toByte()) return false
        if ((bytes[4].toInt() and 0x7f) != 0) return false
        val length = ((bytes[5].toInt() and 255) shl 16) or ((bytes[6].toInt() and 255) shl 8) or (bytes[7].toInt() and 255)
        if (length != 34) return false
        val packed = ByteBuffer.wrap(bytes, 18, 8).long
        val rate = (packed ushr 44).toInt()
        val channels = ((packed ushr 41) and 7).toInt() + 1
        val depth = ((packed ushr 36) and 31).toInt() + 1
        return rate in 8000..192000 && channels in 1..2 && depth in 4..32
    }

    private fun bitrate(size: Long, durationMs: Long): Int {
        if (size <= 0 || durationMs <= 0) return 0
        val raw = size * 8.0 / durationMs
        return if (raw.isFinite() && raw > 0) Math.round(raw).toInt() else 0
    }
}
