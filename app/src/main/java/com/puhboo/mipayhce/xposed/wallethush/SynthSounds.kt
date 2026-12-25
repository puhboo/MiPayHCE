package com.puhboo.mipayhce.xposed.wallethush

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

    // "Paid" / connecting feedback: opens the C-major build-up at D4 -> G4, so it
    // hands off naturally into reading (G4 -> C5) and the rest of the stages.
    private val PAID = arrayOf(
        Note(hz = 293.66, to = 392.0, ms = 160, gain = 0.028, wave = "triangle", cut = 1400.0, atk = 18.0),
        Note(hz = 392.0, ms = 190, gain = 0.032, wave = "sine", cut = 2000.0, atk = 10.0, at = 95),
        Note(hz = 783.99, ms = 120, gain = 0.004, wave = "sine", atk = 10.0, at = 100)
    )

    // "Landed" feedback (C-major; warmer E5-G5-C6 voicing with a soft C5 body instead of
    // the high E6/E7 sparkle, so it resolves gently over the stage notes)
    private val LANDED = arrayOf(
        Note(hz = 392.0, to = 523.25, ms = 140, gain = 0.016, wave = "triangle", cut = 1300.0, atk = 28.0),
        Note(hz = 659.25, ms = 140, gain = 0.028, wave = "sine", cut = 2000.0, atk = 12.0, at = 70),
        Note(hz = 783.99, ms = 150, gain = 0.028, wave = "sine", cut = 2200.0, atk = 12.0, at = 140),
        Note(hz = 1046.5, ms = 520, gain = 0.03, wave = "sine", cut = 2300.0, atk = 14.0, at = 210),
        Note(hz = 523.25, ms = 520, gain = 0.012, wave = "sine", cut = 1800.0, atk = 16.0, at = 210)
    )

    // "Declined" feedback (descending C-major arpeggio A-G-E-C, compatible with every stage)
    private val DECLINED = arrayOf(
        Note(hz = 440.0, to = 392.0, ms = 130, gain = 0.042, wave = "triangle", cut = 1700.0, atk = 8.0),
        Note(hz = 329.63, ms = 260, gain = 0.045, wave = "sine", cut = 1500.0, atk = 6.0, at = 85),
        Note(hz = 261.63, ms = 380, gain = 0.038, wave = "sine", cut = 1200.0, atk = 7.0, at = 185)
    )

    // "Not completed" feedback: the reading-stage gesture gently reversed (C5 glides down
    // to G4), using the same triangle + soft sine + faint octave recipe as the stage notes.
    private val NOT_COMPLETED = arrayOf(
        Note(hz = 523.25, to = 392.0, ms = 160, gain = 0.026, wave = "triangle", cut = 1500.0, atk = 16.0),
        Note(hz = 392.0, ms = 190, gain = 0.03, wave = "sine", cut = 1900.0, atk = 10.0, at = 110),
        Note(hz = 783.99, ms = 110, gain = 0.0035, wave = "sine", atk = 12.0, at = 115)
    )

    // Stage build-up notes: soft ascending C-major tones that also layer cleanly
    // when reading -> processing -> authorizing arrive within tens of milliseconds.
    private val STAGE_READING = arrayOf(
        Note(hz = 392.0, to = 523.25, ms = 140, gain = 0.028, wave = "triangle", cut = 1500.0, atk = 16.0),
        Note(hz = 523.25, ms = 150, gain = 0.032, wave = "sine", cut = 2200.0, atk = 8.0, at = 55),
        Note(hz = 1046.5, ms = 100, gain = 0.004, wave = "sine", atk = 10.0, at = 60)
    )

    private val STAGE_PROCESSING = arrayOf(
        Note(hz = 523.25, to = 659.25, ms = 140, gain = 0.03, wave = "triangle", cut = 1700.0, atk = 16.0),
        Note(hz = 659.25, ms = 150, gain = 0.034, wave = "sine", cut = 2400.0, atk = 8.0, at = 55),
        Note(hz = 1318.5, ms = 100, gain = 0.004, wave = "sine", atk = 10.0, at = 60)
    )

    private val STAGE_AUTHORIZING = arrayOf(
        Note(hz = 659.25, to = 783.99, ms = 140, gain = 0.03, wave = "triangle", cut = 1900.0, atk = 14.0),
        Note(hz = 783.99, ms = 150, gain = 0.034, wave = "sine", cut = 2600.0, atk = 7.0, at = 50),
        Note(hz = 987.77, ms = 170, gain = 0.018, wave = "sine", cut = 2800.0, atk = 12.0, at = 65),
        Note(hz = 1568.0, ms = 110, gain = 0.004, wave = "sine", atk = 10.0, at = 70)
    )

    private data class HapticPulse(
        val atMs: Long,
        val durationMs: Long,
        val amplitude: Int
    )

    /**
     * Mirrors the synth note onsets so every haptic pulse lands on an audible note.
     * Faint octave sparkles below [minGain] are skipped; [amplitudes] shapes the
     * per-onset intensity (e.g. rising for success, falling for declined/incomplete).
     */
    private fun hapticsFromNotes(
        notes: Array<Note>,
        amplitudes: IntArray,
        durationScale: Double,
        durationMinMs: Long,
        durationMaxMs: Long,
        minGain: Double = 0.008
    ): Array<HapticPulse> {
        val audible = notes.filter { it.gain >= minGain }
        if (audible.isEmpty()) return emptyArray()
        val groups = audible.groupBy { it.at.toLong() }.toSortedMap()
        val pulses = ArrayList<HapticPulse>(groups.size)
        for ((index, entry) in groups.entries.withIndex()) {
            val longestNote = entry.value.maxOf { it.ms }
            val amplitude = amplitudes.getOrElse(index) { amplitudes.lastOrNull() ?: 0 }
            val duration = (longestNote * durationScale).toLong()
                .coerceIn(durationMinMs, durationMaxMs)
            pulses.add(HapticPulse(entry.key, duration, amplitude))
        }
        return pulses.toTypedArray()
    }

    // Haptic rhythms come straight from the note onsets of each synth patch.
    // Paid / landed rise from soft to strong, declined / not-completed fall away.
    private val PAID_HAPTICS = hapticsFromNotes(
        PAID,
        amplitudes = intArrayOf(80, 110),
        durationScale = 0.35,
        durationMinMs = 45L,
        durationMaxMs = 70L
    )
    private val LANDED_HAPTICS = hapticsFromNotes(
        LANDED,
        amplitudes = intArrayOf(105, 140, 170, 210),
        durationScale = 0.40,
        durationMinMs = 45L,
        durationMaxMs = 90L
    )
    private val DECLINED_HAPTICS = hapticsFromNotes(
        DECLINED,
        amplitudes = intArrayOf(165, 135, 105),
        durationScale = 0.32,
        durationMinMs = 50L,
        durationMaxMs = 100L
    )
    private val NOT_COMPLETED_HAPTICS = hapticsFromNotes(
        NOT_COMPLETED,
        amplitudes = intArrayOf(120, 90),
        durationScale = 0.40,
        durationMinMs = 50L,
        durationMaxMs = 85L
    )

    // Slight stage ticks that build in strength/duration through the payment so the final
    // state haptic (105..210 rising for paid, 165 falling for declined, 120 for incomplete)
    // feels like the next step rather than a sudden new pattern.
    private val STAGE_READING_HAPTICS = arrayOf(
        HapticPulse(atMs = 0L, durationMs = 14L, amplitude = 42)
    )
    private val STAGE_PROCESSING_HAPTICS = arrayOf(
        HapticPulse(atMs = 0L, durationMs = 16L, amplitude = 58)
    )
    private val STAGE_AUTHORIZING_HAPTICS = arrayOf(
        HapticPulse(atMs = 0L, durationMs = 19L, amplitude = 78)
    )

    private val lock = Any()
    private val activeTracks = HashSet<AudioTrack>()
    private var paidPcm: ShortArray? = null
    private var landedPcm: ShortArray? = null
    private var declinedPcm: ShortArray? = null
    private var notCompletedPcm: ShortArray? = null
    private var stageReadingPcm: ShortArray? = null
    private var stageProcessingPcm: ShortArray? = null
    private var stageAuthorizingPcm: ShortArray? = null
    private val pulseBedPcms = HashMap<Int, ShortArray>()
    private var pulseBedTrack: AudioTrack? = null
    private var pulseBedStage = PULSE_STAGE_CONNECTING

    private fun canonical(name: String): String = when (name.lowercase()) {
        "paid" -> "paid"
        "landed" -> "landed"
        "declined" -> "declined"
        "not_completed", "incomplete", "timeout", "failed" -> "not_completed"
        "stage_reading", "reading" -> "stage_reading"
        "stage_processing", "processing" -> "stage_processing"
        "stage_authorizing", "authorizing" -> "stage_authorizing"
        else -> name.lowercase()
    }

    fun hapticWaveform(name: String): Pair<LongArray, IntArray>? {
        val pulses = when (canonical(name)) {
            "paid" -> PAID_HAPTICS
            "landed" -> LANDED_HAPTICS
            "declined" -> DECLINED_HAPTICS
            "not_completed" -> NOT_COMPLETED_HAPTICS
            "stage_reading" -> STAGE_READING_HAPTICS
            "stage_processing" -> STAGE_PROCESSING_HAPTICS
            "stage_authorizing" -> STAGE_AUTHORIZING_HAPTICS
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
                pcmFor("declined")
                pcmFor("not_completed")
                pcmFor("stage_reading")
                pcmFor("stage_processing")
                pcmFor("stage_authorizing")
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun pcmFor(name: String): ShortArray? {
        synchronized(lock) {
            return when (canonical(name)) {
                "paid" -> paidPcm ?: render(PAID).also { paidPcm = it }
                "landed" -> landedPcm ?: render(LANDED).also { landedPcm = it }
                "declined" -> declinedPcm ?: render(DECLINED).also { declinedPcm = it }
                "not_completed" -> notCompletedPcm ?: render(NOT_COMPLETED).also { notCompletedPcm = it }
                "stage_reading" -> stageReadingPcm ?: render(STAGE_READING).also { stageReadingPcm = it }
                "stage_processing" -> stageProcessingPcm ?: render(STAGE_PROCESSING).also { stageProcessingPcm = it }
                "stage_authorizing" -> stageAuthorizingPcm ?: render(STAGE_AUTHORIZING).also { stageAuthorizingPcm = it }
                else -> null
            }
        }
    }

    fun play(name: String, volume: Float = 1f, onStarted: (() -> Unit)? = null): Boolean {
        return try {
            val pcm = pcmFor(name) ?: return false
            playPcm(pcm, volume, onStarted)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private data class PulseTuning(
        val baseHz: Double,
        val accentHz: Double,
        val tickHz: Double,
        val accentTickHz: Double
    )

    private fun pulseStageFor(name: String): Int = when (name.lowercase()) {
        "reading" -> PULSE_STAGE_READING
        "processing" -> PULSE_STAGE_PROCESSING
        "authorizing" -> PULSE_STAGE_AUTHORIZING
        else -> PULSE_STAGE_CONNECTING
    }

    private fun pulseTuning(stage: Int): PulseTuning = when (stage) {
        PULSE_STAGE_READING -> PulseTuning(261.63, 392.0, 523.25, 783.99)
        PULSE_STAGE_PROCESSING -> PulseTuning(329.63, 493.88, 659.25, 987.77)
        PULSE_STAGE_AUTHORIZING -> PulseTuning(392.0, 587.33, 783.99, 1174.66)
        else -> PulseTuning(196.0, 293.66, 392.0, 587.33)
    }

    private fun buildPulseBedNotes(stage: Int): Array<Note> {
        val tuning = pulseTuning(stage)
        val notes = ArrayList<Note>(PULSE_BED_HITS * 2)
        for (i in 0 until PULSE_BED_HITS) {
            val at = i * PULSE_BED_STEP_MS
            val accent = i == 0 || i == 3
            notes.add(
                Note(
                    hz = if (accent) tuning.accentHz else tuning.baseHz,
                    ms = if (accent) 52 else 42,
                    gain = if (accent) 0.024 else 0.018,
                    wave = "triangle",
                    cut = 900.0,
                    atk = 2.5,
                    at = at
                )
            )
            notes.add(
                Note(
                    hz = if (accent) tuning.accentTickHz else tuning.tickHz,
                    ms = 18,
                    gain = 0.0035,
                    wave = "sine",
                    cut = 1400.0,
                    atk = 2.0,
                    at = at
                )
            )
        }
        return notes.toTypedArray()
    }

    private fun createPulseBedLocked(stage: Int): AudioTrack? {
        return try {
            val pcm = pulseBedPcms.getOrPut(stage) {
                render(buildPulseBedNotes(stage), PULSE_BED_CYCLE_MS)
            }
            val minBuf = AudioTrack.getMinBufferSize(
                SR,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(pulseBedAttributes())
                .setAudioFormat(pulseBedFormat())
                .setBufferSizeInBytes(max(minBuf, pcm.size * 2))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            try {
                track.setLoopPoints(0, pcm.size, -1)
            } catch (_: Throwable) {
            }
            try {
                track.setVolume(PULSE_BED_VOLUME)
            } catch (_: Throwable) {
            }
            track.play()
            track
        } catch (_: Throwable) {
            null
        }
    }

    fun startPulseBed(stage: String = "connecting") {
        val normalized = pulseStageFor(stage)
        synchronized(lock) {
            pulseBedStage = normalized
            if (pulseBedTrack != null) return
            pulseBedTrack = createPulseBedLocked(normalized)
        }
    }

    fun setPulseBedStage(stage: String) {
        val normalized = pulseStageFor(stage)
        var oldTrack: AudioTrack? = null
        synchronized(lock) {
            if (pulseBedTrack == null) {
                pulseBedStage = normalized
                return
            }
            if (pulseBedStage == normalized) return
            pulseBedStage = normalized
            val replacement = createPulseBedLocked(normalized) ?: return
            oldTrack = pulseBedTrack
            pulseBedTrack = replacement
        }
        oldTrack?.let { fadeOutTrack(it, PULSE_BED_SWAP_FADE_MS) }
    }

    fun stopPulseBed(fadeMs: Long = PULSE_BED_FADE_MS) {
        val track: AudioTrack?
        synchronized(lock) {
            track = pulseBedTrack
            pulseBedTrack = null
        }
        if (track != null) fadeOutTrack(track, fadeMs)
    }

    /** Stops the pulse bed and every in-flight one-shot sound immediately. */
    fun stopAllImmediately() {
        val bed: AudioTrack?
        val oneShots: List<AudioTrack>
        synchronized(lock) {
            bed = pulseBedTrack
            pulseBedTrack = null
            oneShots = activeTracks.toList()
            activeTracks.clear()
        }
        if (bed != null) releaseTrack(bed)
        for (track in oneShots) releaseTrack(track)
    }

    private fun fadeOutTrack(track: AudioTrack, fadeMs: Long) {
        if (fadeMs <= 0L) {
            releaseTrack(track)
            return
        }
        val steps = 5
        val stepMs = (fadeMs / steps).coerceAtLeast(10L)
        for (i in 1..steps) {
            handler.postDelayed({
                val gain = PULSE_BED_VOLUME * (1f - i.toFloat() / steps).coerceIn(0f, 1f)
                try {
                    track.setVolume(gain)
                } catch (_: Throwable) {
                }
                if (i == steps) releaseTrack(track)
            }, i * stepMs)
        }
    }

    private fun releaseTrack(track: AudioTrack) {
        synchronized(lock) { activeTracks.remove(track) }
        try {
            track.stop()
        } catch (_: Throwable) {
        }
        try {
            track.release()
        } catch (_: Throwable) {
        }
    }

    private fun pulseBedAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private fun pulseBedFormat(): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(SR)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .build()

    private fun render(notes: Array<Note>, minDurationMs: Int = 0): ShortArray {
        var totalMs = minDurationMs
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

    private fun playPcm(pcm: ShortArray, volume: Float, onStarted: (() -> Unit)? = null) {
        val minBuf = AudioTrack.getMinBufferSize(
            SR,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bytes = pcm.size * 2
        val bufSize = max(minBuf, bytes)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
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
        if (volume != 1f) {
            try {
                track.setVolume(volume.coerceIn(0f, 1f))
            } catch (_: Throwable) {
            }
        }
        synchronized(lock) { activeTracks.add(track) }
        track.play()
        try {
            onStarted?.invoke()
        } catch (_: Throwable) {
        }
        val durationMs = pcm.size * 1000L / SR + 120L
        handler.postDelayed({
            releaseTrack(track)
        }, durationMs)
    }

    private const val PULSE_BED_STEP_MS = 180
    private const val PULSE_BED_HITS = 6
    private const val PULSE_BED_CYCLE_MS = PULSE_BED_STEP_MS * PULSE_BED_HITS
    private const val PULSE_BED_VOLUME = 0.14f
    private const val PULSE_BED_FADE_MS = 90L
    private const val PULSE_BED_SWAP_FADE_MS = 70L
    private const val PULSE_STAGE_CONNECTING = 0
    private const val PULSE_STAGE_READING = 1
    private const val PULSE_STAGE_PROCESSING = 2
    private const val PULSE_STAGE_AUTHORIZING = 3
}
