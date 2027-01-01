package me.sorihiko.dango.music

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 一起听歌的 PCM 级无感微调速（线性插值重采样）。
 *
 * 输入 / 输出都是解码后的 16-bit 交错 PCM（[ShortArray]，对应 16-bit signed little-endian mono / stereo）。
 * driftMs = localPosMs - expectedPosMs：
 *   - 正数 = 本地超前（要放慢：ratio > 1，多输出样本）
 *   - 负数 = 本地落后（要加快：ratio < 1，少输出样本）
 * ratio = 输出帧数 / 输入帧数，钳制在 0.98..1.02（±2% 以内，人耳几乎听不出音高变化）。
 *
 * 策略：
 *   - |driftMs| <= [DEADBAND_MS]：完全旁路（ratio 1.0，原样返回输入，不复制、不插值）
 *   - [DEADBAND_MS] < |driftMs| <= [HARD_SYNC_MS]：比例控制 + 限幅（±0.5%..±2%），平滑收敛回死区
 *   - |driftMs| > [HARD_SYNC_MS]：置 [hardSyncRequested] 并旁路，由外层 ListenParty 做一次硬 seek
 *
 * 重采样跨 chunk 保留小数相位 [pos] 和上一帧 [prev]，分块边界连续、无爆音咔哒。
 * 本类不依赖 Minecraft / 声卡，独立可单测。
 */
class PcmDriftCorrector(val channels: Int, val sampleRate: Int) {

    init {
        require(channels in 1..2) { "unsupported channels: $channels" }
        require(sampleRate > 0) { "unsupported sample rate: $sampleRate" }
    }

    companion object {
        /** 死区：|driftMs| <= 20ms 原样透传 */
        const val DEADBAND_MS = 20.0
        /** 超过 350ms 交给外层硬 seek，避免重采样大幅变调 */
        const val HARD_SYNC_MS = 350.0
        /** 超出死区后的最小修正幅度 0.5% */
        const val MIN_RATIO_DELTA = 0.005
        /** 最大修正幅度 2% */
        const val MAX_RATIO_DELTA = 0.02
        const val MIN_RATIO = 1.0 - MAX_RATIO_DELTA
        const val MAX_RATIO = 1.0 + MAX_RATIO_DELTA
        /** 比例控制：100ms 误差 -> 2% 修正；50ms -> 1%；25ms 以下取 0.5% 下限 */
        const val RATIO_GAIN_PER_MS = 0.0002
    }

    /** 本次 [process] 是否要求外层硬 seek（|driftMs| > 350ms） */
    var hardSyncRequested: Boolean = false
        private set

    /** 本次实际使用的输出/输入帧数比例（旁路时是 1.0） */
    var lastRatio: Double = 1.0
        private set

    /** 本次每输出一帧消耗的输入帧数 = 1 / [lastRatio] */
    var lastStep: Double = 1.0
        private set

    /** 本次输出样本数（[process] 返回数组里的有效长度） */
    var lastLength: Int = 0
        private set

    /** 当前是否处在完全旁路状态（上一块 ratio == 1.0） */
    val bypassed: Boolean get() = lastRatio == 1.0

    /** 重采样小数相位：相对当前输入块第一帧的源帧位置 */
    private var pos = 0.0
    /** 上一块最后一帧（插值跨块边界用） */
    private val prev = FloatArray(channels)
    private var hasPrev = false
    private var result = ShortArray(0)

    /** 清空相位 / 上一帧（换歌 / 硬 seek / 离开房间时调用） */
    fun reset() {
        pos = 0.0
        hasPrev = false
        hardSyncRequested = false
        lastRatio = 1.0
        lastStep = 1.0
        lastLength = 0
    }

    /**
     * 处理一块 16-bit 交错 PCM。返回的数组只在下次调用 [process] 前有效；
     * 有效长度看 [lastLength]。旁路时直接返回传入的 [pcm]。
     */
    fun process(pcm: ShortArray, length: Int, driftMs: Double): ShortArray {
        hardSyncRequested = false
        val frames = length / channels
        if (frames <= 0) {
            lastRatio = 1.0
            lastStep = 1.0
            lastLength = 0
            return pcm
        }

        val targetRatio = when {
            !driftMs.isFinite() -> 1.0
            abs(driftMs) <= DEADBAND_MS -> 1.0
            abs(driftMs) > HARD_SYNC_MS -> {
                hardSyncRequested = true
                1.0
            }
            else -> {
                val mag = (abs(driftMs) * RATIO_GAIN_PER_MS).coerceIn(MIN_RATIO_DELTA, MAX_RATIO_DELTA)
                1.0 + if (driftMs > 0) mag else -mag
            }
        }

        if (targetRatio == 1.0) {
            // 死区 / 硬 seek：原样透传，零计算、零分配、零失真；同时回到相位对齐状态
            pos = 0.0
            hasPrev = false
            lastRatio = 1.0
            lastStep = 1.0
            lastLength = length
            return pcm
        }

        val ratio = targetRatio
        val step = 1.0 / ratio
        val maxOut = ceil(frames * ratio).toInt() + 4
        ensureResult(maxOut * channels)

        var outFrames = 0
        var p = pos
        val limit = frames - 1.0
        while (p < limit) {
            val i = floor(p).toInt()
            val frac = (p - i).toFloat()
            val base = outFrames * channels
            for (c in 0 until channels) {
                val a = if (i < 0) prev[c] else pcm[i * channels + c].toFloat()
                val b = pcm[(i + 1) * channels + c].toFloat()
                val v = a + (b - a) * frac
                result[base + c] = v.roundToInt().coerceIn(-32768, 32767).toShort()
            }
            outFrames++
            p += step
        }

        val lastBase = (frames - 1) * channels
        for (c in 0 until channels) prev[c] = pcm[lastBase + c].toFloat()
        hasPrev = true
        pos = p - frames

        lastRatio = ratio
        lastStep = step
        lastLength = outFrames * channels
        return result
    }

    private fun ensureResult(samples: Int) {
        if (result.size < samples) result = ShortArray(maxOf(samples, result.size * 2))
    }
}
