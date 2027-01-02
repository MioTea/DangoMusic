package me.sorihiko.dango

import me.sorihiko.dango.music.EqPresets
import me.sorihiko.dango.music.EnvironmentAudio
import me.sorihiko.dango.music.Equalizer
import me.sorihiko.dango.music.RoomAcoustics
import me.sorihiko.dango.platform.ListenerEnvironment
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

class EnvironmentAudioTest {

    private val sampleRate = 48_000
    private val channels = 2
    private val frameSamples = 960 // 20 ms per channel
    private val frameMs = frameSamples * 1000f / sampleRate

    private val dryEnv = ListenerEnvironment(underwater = false, skyVisible = false, enclosure = 1f, rain = 0f)
    private val maxCave = RoomAcoustics.Room(
        enclosure = 1f,
        decaySeconds = 3.5f,
        earlyDelayMs = 60f,
        absorption = 0.05f,
        pan = 0.2f,
    )

    @After
    fun tearDown() {
        EnvironmentAudio.enabled = false
        EnvironmentAudio.rain = true
        EnvironmentAudio.strength = 1f
        EnvironmentAudio.update(null, null)
        EnvironmentAudio.reset()
    }

    private fun activateRoom(room: RoomAcoustics.Room, env: ListenerEnvironment = dryEnv, strength: Float = 1f) {
        EnvironmentAudio.enabled = true
        EnvironmentAudio.rain = false
        EnvironmentAudio.strength = strength
        EnvironmentAudio.update(env, room)
        EnvironmentAudio.reset()
    }

    private fun fillSine(buf: ShortArray, freqHz: Double, amp: Double, startFrame: Int) {
        val omega = 2.0 * PI * freqHz / sampleRate
        for (f in 0 until frameSamples) {
            val v = (sin(omega * (startFrame + f)) * amp).toInt().coerceIn(-32767, 32767).toShort()
            buf[f * 2] = v
            buf[f * 2 + 1] = v
        }
    }

    private fun fillMultiTone(buf: ShortArray, startFrame: Int, amp: Double = 32767.0) {
        val freqs = doubleArrayOf(65.0, 185.0, 440.0, 1320.0)
        val raw = DoubleArray(frameSamples)
        var peak = 1e-9
        for (f in 0 until frameSamples) {
            val t = (startFrame + f).toDouble() / sampleRate
            var s = 0.0
            for (hz in freqs) s += sin(2.0 * PI * hz * t)
            raw[f] = s
            peak = max(peak, abs(s))
        }
        val scale = amp / peak
        for (f in 0 until frameSamples) {
            val v = (raw[f] * scale).toInt().coerceIn(-32767, 32767).toShort()
            buf[f * 2] = v
            buf[f * 2 + 1] = v
        }
    }

    private fun rms(buf: ShortArray): Double {
        var sum = 0.0
        for (s in buf) {
            val v = s.toDouble()
            sum += v * v
        }
        return sqrt(sum / buf.size)
    }

    @Test
    fun fullScaleSineAndMultiToneInMaxCaveNeverClipAndKeepReverbTail() {
        activateRoom(maxCave)
        val buf = ShortArray(frameSamples * channels)
        var maxAbs = 0
        var frameIdx = 0

        // 1.5s of 0 dBFS sine
        repeat(75) {
            fillSine(buf, 120.0, 32767.0, frameIdx)
            EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
            for (s in buf) maxAbs = max(maxAbs, abs(s.toInt()))
            frameIdx += frameSamples
        }
        // 1.5s of 0 dBFS multi-tone
        repeat(75) {
            fillMultiTone(buf, frameIdx, 32767.0)
            EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
            for (s in buf) maxAbs = max(maxAbs, abs(s.toInt()))
            frameIdx += frameSamples
        }
        assertTrue("Expected no 16-bit clipping in max cave, got peak=$maxAbs", maxAbs < 32767)
        assertTrue("Expected steady-state headroom below 31500 in max cave, got peak=$maxAbs", maxAbs < 31500)

        // Feed silence and verify unmistakable cave reverb tail still exists
        buf.fill(0)
        EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
        val tailRms = rms(buf)
        assertTrue("Expected audible cave reverb tail, got rms=$tailRms", tailRms > 400.0)
    }

    @Test
    fun suddenDrumTransientsInMaxCaveDoNotSpikeOrClip() {
        activateRoom(maxCave)
        val buf = ShortArray(frameSamples * channels)

        // Start from silence so wetEnv = 0
        repeat(10) {
            buf.fill(0)
            EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
        }

        var maxAbs = 0
        // Repeated sudden 0 dBFS kick drums + full-scale impulse bursts after silence
        for (hit in 0 until 8) {
            for (sub in 0 until 15) {
                val base = sub * frameSamples
                for (f in 0 until frameSamples) {
                    val t = (base + f).toDouble() / sampleRate
                    val sample = when {
                        hit % 2 == 0 && t < 0.08 -> {
                            // Punchy 0 dBFS kick transient with fast pitch sweep + click
                            val env = exp(-t * 28.0)
                            val click = if (base + f < 16) 1.0 else 0.0
                            val body = sin(2.0 * PI * (55.0 + 110.0 * exp(-t * 45.0)) * t)
                            ((0.85 * body * env + 0.15 * click) * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
                        }
                        hit % 2 == 1 && base + f < 64 -> {
                            // Sudden full-scale square/impulse burst from silence
                            if ((base + f) % 2 == 0) 32767.toShort() else (-32767).toShort()
                        }
                        else -> 0
                    }
                    buf[f * 2] = sample
                    buf[f * 2 + 1] = sample
                }
                EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
                for (s in buf) maxAbs = max(maxAbs, abs(s.toInt()))
            }
        }
        assertTrue("Sudden drum/impulse transient clipped in max cave: peak=$maxAbs", maxAbs < 32767)
        assertTrue("Expected wet transient limiter to hold peak under 32000, got peak=$maxAbs", maxAbs < 32000)
    }

    @Test
    fun nanInputAndInvalidRoomRecoverCleanlyWithoutStickingMuted() {
        activateRoom(maxCave)
        // NaN room update must be ignored
        val badRoom = RoomAcoustics.Room(Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, Float.NaN, Float.NaN)
        EnvironmentAudio.update(dryEnv, badRoom)

        // Inject NaN / Inf into float processing path
        val badFloat = FloatArray(frameSamples * channels) { idx ->
            when {
                idx == 100 -> Float.NaN
                idx == 200 -> Float.POSITIVE_INFINITY
                idx == 300 -> Float.NEGATIVE_INFINITY
                else -> 12000f * sin(2.0 * PI * 440.0 * (idx / 2) / sampleRate).toFloat()
            }
        }
        val out = ShortArray(frameSamples * channels)
        EnvironmentAudio.process(badFloat, out, out.size, channels, sampleRate, frameMs)
        assertEquals(0, out[100].toInt())
        assertEquals(0, out[200].toInt())
        assertEquals(0, out[300].toInt())

        // Subsequent clean frames must immediately produce normal non-zero audio without clipping
        var recoveredRms = 0.0
        var maxAbs = 0
        for (i in 0 until 10) {
            fillSine(out, 440.0, 20000.0, i * frameSamples)
            EnvironmentAudio.process(out, out.size, channels, sampleRate, frameMs)
            recoveredRms = max(recoveredRms, rms(out))
            for (s in out) maxAbs = max(maxAbs, abs(s.toInt()))
        }
        assertTrue("Audio stayed muted after NaN recovery: rms=$recoveredRms", recoveredRms > 5000.0)
        assertTrue("Recovered audio clipped: peak=$maxAbs", maxAbs < 32767)
    }

    @Test
    fun smoothEarlyDelaySweepProducesNoStepClicks() {
        val startRoom = RoomAcoustics.Room(1f, 2.8f, 15f, 0.05f, 0f)
        activateRoom(startRoom)
        val buf = ShortArray(frameSamples * channels)
        var frameIdx = 0

        // Warm up delay line and combs with clean 220 Hz sine
        repeat(25) {
            fillSine(buf, 220.0, 16000.0, frameIdx)
            EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
            frameIdx += frameSamples
        }

        // Sweep earlyDelayMs continuously across integer and fractional sample boundaries (15ms -> 75ms)
        var prevL = buf[buf.size - 2].toInt()
        var prevR = buf[buf.size - 1].toInt()
        var maxDelta = 0
        val steps = 60
        for (step in 1..steps) {
            val earlyMs = 15f + 60f * (step.toFloat() / steps)
            EnvironmentAudio.update(dryEnv, RoomAcoustics.Room(1f, 2.8f, earlyMs, 0.05f, 0f))
            fillSine(buf, 220.0, 16000.0, frameIdx)
            EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
            for (f in 0 until frameSamples) {
                val l = buf[f * 2].toInt()
                val r = buf[f * 2 + 1].toInt()
                maxDelta = max(maxDelta, abs(l - prevL))
                maxDelta = max(maxDelta, abs(r - prevR))
                prevL = l
                prevR = r
            }
            frameIdx += frameSamples
        }
        assertTrue("Detected click/step discontinuity during earlyDelayMs sweep: maxDelta=$maxDelta", maxDelta < 2500)
    }

    @Test
    fun equalizerPresetsWithMaxCaveAvoidSevereClippingAndBypassWritesOutput() {
        val presetsToTest = listOf("Bass Destroyer", "Bass Boost", "Electronic", "V-Shape")
        for (name in presetsToTest) {
            val preset = EqPresets.ALL.first { it.name == name }
            activateRoom(maxCave)
            val eq = Equalizer(channels, sampleRate)
            val pcm = ShortArray(frameSamples * channels)
            val eqFloat = FloatArray(frameSamples * channels)
            var maxAbs = 0
            var nearFullScaleCount = 0
            var totalSamples = 0
            var frameIdx = 0

            // Mix of 0 dBFS multi-tone and sudden 0 dBFS low-end kick bursts
            repeat(60) { idx ->
                if (idx % 10 == 0) {
                    for (f in 0 until frameSamples) {
                        val t = f.toDouble() / sampleRate
                        val v = (sin(2.0 * PI * 60.0 * t) * exp(-t * 18.0) * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
                        pcm[f * 2] = v
                        pcm[f * 2 + 1] = v
                    }
                } else {
                    fillMultiTone(pcm, frameIdx, 32767.0)
                }
                eq.processToFloat(pcm, pcm.size, preset.gains, eqFloat)
                EnvironmentAudio.process(eqFloat, pcm, pcm.size, channels, sampleRate, frameMs)
                for (s in pcm) {
                    val a = abs(s.toInt())
                    maxAbs = max(maxAbs, a)
                    if (a >= 32500) nearFullScaleCount++
                    totalSamples++
                }
                frameIdx += frameSamples
            }
            assertTrue("Preset $name + max cave clipped: peak=$maxAbs", maxAbs < 32767)
            val highRatio = nearFullScaleCount.toDouble() / totalSamples
            assertTrue("Preset $name + max cave had excessive near-clipping samples: ratio=$highRatio", highRatio < 0.01)
        }

        // Verify EQ-only path (EnvironmentAudio disabled) still writes EQ output via single final limiter
        EnvironmentAudio.enabled = false
        EnvironmentAudio.update(null, null)
        EnvironmentAudio.reset()
        val bassDestroyer = EqPresets.ALL.first { it.name == "Bass Destroyer" }.gains
        val eq = Equalizer(channels, sampleRate)
        val pcm = ShortArray(frameSamples * channels)
        val eqFloat = FloatArray(frameSamples * channels)
        fillSine(pcm, 64.0, 20000.0, 0)
        val rawBefore = pcm.copyOf()
        eq.processToFloat(pcm, pcm.size, bassDestroyer, eqFloat)
        EnvironmentAudio.process(eqFloat, pcm, pcm.size, channels, sampleRate, frameMs)
        assertFalse("Bypassed EnvironmentAudio must still write float EQ output to ShortArray", pcm.contentEquals(rawBefore))
        assertTrue("EQ-only output should be audible", rms(pcm) > 1000.0)
        assertTrue("EQ-only output should not clip", pcm.all { abs(it.toInt()) < 32767 })
    }

    @Test
    fun distinctRoomProfilesKeepSpatialDifferences() {
        val buf = ShortArray(frameSamples * channels)

        // Stone cave vs Wool room on 6 kHz tone
        activateRoom(maxCave)
        var caveRms = 0.0
        repeat(10) {
            fillSine(buf, 6000.0, 16000.0, it * frameSamples)
            EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
            caveRms = rms(buf)
        }

        val woolRoom = RoomAcoustics.Room(1f, 0.25f, 12f, 0.65f, 0f)
        activateRoom(woolRoom)
        var woolRms = 0.0
        repeat(10) {
            fillSine(buf, 6000.0, 16000.0, it * frameSamples)
            EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
            woolRms = rms(buf)
        }

        val underwaterEnv = ListenerEnvironment(underwater = true, skyVisible = false, enclosure = 0f, rain = 0f)
        activateRoom(RoomAcoustics.Room(0f, 0.2f, 10f, 0.1f, 0f), env = underwaterEnv)
        var waterRms = 0.0
        repeat(10) {
            fillSine(buf, 4000.0, 16000.0, it * frameSamples)
            EnvironmentAudio.process(buf, buf.size, channels, sampleRate, frameMs)
            waterRms = rms(buf)
        }

        assertTrue("Wool room should attenuate 6kHz more than stone cave (cave=$caveRms, wool=$woolRms)", woolRms < caveRms * 0.5)
        assertTrue("Underwater should heavily attenuate 4kHz (water=$waterRms)", waterRms < 600.0)
    }
}
