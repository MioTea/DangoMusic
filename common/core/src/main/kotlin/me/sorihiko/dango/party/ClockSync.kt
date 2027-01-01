package me.sorihiko.dango.party

/**
 * NTP 式对时样本（纯计算，方便单测）：
 * 一次请求前后用单调时钟量 RTT，假设上下行延迟对称，
 * 服务器时间对应本机 (before + after) / 2；offset = serverTime - (before + after) / 2。
 */
object ClockSync {

    /** 单次样本 RTT 超过这个值就当成异常网络抖动丢弃 */
    const val DEFAULT_MAX_RTT_MS = 2_000.0

    class Sample(val offsetMs: Double, val rttMs: Double) {
        /** 往返延迟一半是这次对时的最坏误差估计 */
        val errorMs: Double get() = rttMs / 2.0
    }

    /**
     * [beforeWallMs]：发请求前的本机墙上时间；[beforeNano] / [afterNano]：请求前后的单调时钟读数；
     * [serverMs]：服务器回的时间。RTT 用 nanoTime 算，避免请求期间系统时间跳变影响延迟估计；
     * 中点用 beforeWallMs + rtt / 2，不依赖可能被调整过的 after 墙上时间。
     */
    @JvmStatic
    fun sample(beforeWallMs: Long, beforeNano: Long, afterNano: Long, serverMs: Long): Sample {
        val rttNanos = (afterNano - beforeNano).coerceAtLeast(0L)
        val rttMs = rttNanos / 1_000_000.0
        val midpoint = beforeWallMs + rttMs / 2.0
        return Sample(serverMs - midpoint, rttMs)
    }

    /**
     * 丢弃超时（调用方不产生样本）和异常大 RTT / 非有限样本，选最小 RTT（最接近对称链路）的样本。
     * 没有可用样本返回 null（保留上一次的 clockOffset）。
     */
    @JvmStatic
    @JvmOverloads
    fun chooseBest(samples: List<Sample>, maxRttMs: Double = DEFAULT_MAX_RTT_MS): Sample? {
        var best: Sample? = null
        for (s in samples) {
            if (!s.rttMs.isFinite() || !s.offsetMs.isFinite()) continue
            if (s.rttMs < 0.0 || s.rttMs > maxRttMs) continue
            if (best == null || s.rttMs < best.rttMs) best = s
        }
        return best
    }
}
