package com.akinachan.mipayhce.xposed.wallethush

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Tiny Web-Audio-style synth for the Wallet Hush tap sounds.
 * No assets/files needed — renders PCM and plays it via a static AudioTrack.
 */
internal object SynthSounds {

    private const val SR = 48000
    private val handler = Handler(Looper.getMainLooper())

    private data class Note(
        val hz: Double,
        val to: Double? = null,
        val ms: Int,
        val gain: Double = 0.05,
        val wave: String = "sine",
        val cut: Double? = null,
        val at: Int = 0,
        val atk: Double = 4.0
    )

    // "Paid" feedback
    private val PAID = arrayOf(
        Note(hz = 587.0, ms = 170, gain = 0.05, wave = "sine", cut = 2600.0, atk = 5.0),
        Note(hz = 880.0, ms = 460, gain = 0.046, wave = "sine", cut = 2800.0, atk = 6.0, at = 95),
        Note(hz = 1760.0, ms = 300, gain = 0.009, wave = "sine", atk = 8.0, at = 100)
    )

    // "Landed" feedback
    private val LANDED = arrayOf(
        Note(hz = 330.0, to = 620.0, ms = 120, gain = 0.018, wave = "triangle", cut = 1400.0, atk = 30.0),
        Note(hz = 784.0, ms = 120, gain = 0.04, wave = "sine", cut = 2600.0, atk = 4.0, at = 70),
        Note(hz = 1047.0, ms = 130, gain = 0.04, wave = "sine", cut = 2800.0, atk = 4.0, at = 140),
        Note(hz = 1319.0, ms = 520, gain = 0.044, wave = "sine", cut = 3000.0, atk = 5.0, at = 210),
        Note(hz = 2638.0, ms = 320, gain = 0.007, wave = "sine", atk = 8.0, at = 215)
    )

    private data class HapticPulse(
        val atMs: Long,
        val durationMs: Long,
        val amplitude: Int
    )

    // Haptic rhythms mirror the note onsets and weights of each synth patch.
    private val PAID_HAPTICS = arrayOf(
        HapticPulse(atMs = 0L, durationMs = 55L, amplitude = 120),
        HapticPulse(atMs = 95L, durationMs = 70L, amplitude = 180)
    )
    private val LANDED_HAPTICS = arrayOf(
        HapticPulse(atMs = 0L, durationMs = 60L, amplitude = 55),
        HapticPulse(atMs = 70L, durationMs = 30L, amplitude = 110),
        HapticPulse(atMs = 140L, durationMs = 30L, amplitude = 135),
        HapticPulse(atMs = 210L, durationMs = 60L, amplitude = 190)
    )

    private val lock = Any()
    private var paidPcm: ShortArray? = null
    private var landedPcm: ShortArray? = null

    fun hapticWaveform(name: String): Pair<LongArray, IntArray>? {
        val pulses = when (name.lowercase()) {
            "paid" -> PAID_HAPTICS
            "landed" -> LANDED_HAPTICS
            else -> return null
        }
        val timings = ArrayList<Long>(pulses.size * 2)
        val amplitudes = ArrayList<Int>(pulses.size * 2)
        var cursor = 0L
        for ((index, pulse) in pulses.withIndex()) {
            val gap = if (index == 0) {
                pulse.atMs
            } else {
                (pulse.atMs - cursor).coerceAtLeast(1L)
            }
            timings.add(gap)
            amplitudes.add(0)
            timings.add(pulse.durationMs)
            amplitudes.add(pulse.amplitude.coerceIn(1, 255))
            cursor = pulse.atMs + pulse.durationMs
        }
        return timings.toLongArray() to amplitudes.toIntArray()
    }

    fun warmUp() {
        Thread {
            try {
                pcmFor("paid")
                pcmFor("landed")
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun pcmFor(name: String): ShortArray? {
        synchronized(lock) {
            return when (name.lowercase()) {
                "paid" -> paidPcm ?: render(PAID).also { paidPcm = it }
                "landed" -> landedPcm ?: render(LANDED).also { landedPcm = it }
                else -> null
            }
        }
    }

    fun play(name: String, onStarted: (() -> Unit)? = null): Boolean {
        return try {
            val pcm = pcmFor(name) ?: return false
            playPcm(pcm, onStarted)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun render(notes: Array<Note>): ShortArray {
        var totalMs = 0
        for (n in notes) totalMs = max(totalMs, n.at + n.ms + 30)
        val totalSamples = totalMs * SR / 1000
        val mix = FloatArray(totalSamples)

        for (n in notes) {
            val start = n.at * SR / 1000
            val count = n.ms * SR / 1000
            if (count <= 0) continue
            val atkSamples = min((n.atk / 1000.0 * SR), count * 0.6).toFloat().coerceAtLeast(1f)
            val hz = n.hz
            val to = n.to
            val lpAlpha = n.cut?.let { cutoff ->
                val rc = 1.0 / (2.0 * PI * cutoff)
                val dt = 1.0 / SR
                (dt / (rc + dt)).toFloat()
            }
            var phase = 0.0
            var lowpass = 0f
            for (i in 0 until count) {
                val idx = start + i
                if (idx >= totalSamples) break
                val freq = if (to != null && hz > 0.0) {
                    hz * (to / hz).pow(i.toDouble() / count)
                } else {
                    hz
                }
                phase += 2.0 * PI * freq / SR
                if (phase > 2.0 * PI) phase -= 2.0 * PI
                val raw = when (n.wave) {
                    "triangle" -> ((2.0 / PI) * asin(sin(phase))).toFloat()
                    "square" -> if (sin(phase) >= 0.0) 1f else -1f
                    else -> sin(phase).toFloat()
                }
                val sample = if (lpAlpha != null) {
                    lowpass += lpAlpha * (raw - lowpass)
                    lowpass
                } else {
                    raw
                }

                val env: Float = if (i < atkSamples) {
                    val f = i / atkSamples
                    (0.0001 * (n.gain / 0.0001).pow(f.toDouble())).toFloat()
                } else {
                    val denom = (count - atkSamples).coerceAtLeast(1f)
                    val f = ((i - atkSamples) / denom).coerceIn(0f, 1f)
                    (n.gain * (0.0001 / n.gain).pow(f.toDouble())).toFloat()
                }
                mix[idx] += sample * env
            }
        }

        var peak = 0f
        for (v in mix) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        val scale = if (peak > 0f) 0.75f / peak else 1f
        val pcm = ShortArray(totalSamples)
        for (i in mix.indices) {
            val v = (mix[i] * scale).coerceIn(-1f, 1f)
            pcm[i] = (v * 32767f).toInt().toShort()
        }
        return pcm
    }

    private fun playPcm(pcm: ShortArray, onStarted: (() -> Unit)? = null) {
        val minBuf = AudioTrack.getMinBufferSize(
            SR,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bytes = pcm.size * 2
        val bufSize = max(minBuf, bytes)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SR)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(pcm, 0, pcm.size)
        track.play()
        try {
            onStarted?.invoke()
        } catch (_: Throwable) {
        }
        val durationMs = pcm.size * 1000L / SR + 120L
        handler.postDelayed({
            try {
                track.stop()
            } catch (_: Throwable) {
            }
            try {
                track.release()
            } catch (_: Throwable) {
            }
        }, durationMs)
    }
}
