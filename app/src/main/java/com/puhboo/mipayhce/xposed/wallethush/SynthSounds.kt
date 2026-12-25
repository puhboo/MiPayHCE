package com.puhboo.mipayhce.xposed.wallethush

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.ceil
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

    private data class HapticPulse(
        val atMs: Long,
        val durationMs: Long,
        val amplitude: Int
    )

    private data class PulseTuning(
        val baseHz: Double,
        val accentHz: Double,
        val tickHz: Double,
        val accentTickHz: Double
    )

    private data class DeclineSpec(
        val fromHz: Double,
        val glideTo: Double,
        val midHz: Double,
        val endHz: Double
    )

    /**
     * One complete, self-consistent sound set. All patches live in the same key and share
     * the same rhythm, so whichever preset is picked for a payment, every state builds
     * cleanly into the next one. Kept below ~784 Hz so it stays warm at full volume.
     */
    private class Preset(
        val name: String,
        val ladder: DoubleArray,
        val decline: DeclineSpec,
        val pulseTunings: Array<PulseTuning>
    ) {
        val patches: Map<String, Array<Note>> = buildPatches()

        fun notesFor(canonical: String): Array<Note>? = patches[canonical]

        private fun buildPatches(): Map<String, Array<Note>> {
            val l0 = ladder[0]
            val l1 = ladder[1]
            val l2 = ladder[2]
            val l3 = ladder[3]
            val l4 = ladder[4]
            return mapOf(
                "paid" to arrayOf(
                    Note(hz = l0, to = l1, ms = 160, gain = 0.024, wave = "triangle", cut = 1400.0, atk = 18.0),
                    Note(hz = l1, ms = 190, gain = 0.028, wave = "sine", cut = 1800.0, atk = 10.0, at = 95),
                    Note(hz = l0, ms = 170, gain = 0.008, wave = "sine", cut = 1200.0, atk = 14.0, at = 95)
                ),
                "stage_reading" to arrayOf(
                    Note(hz = l1, to = l2, ms = 140, gain = 0.024, wave = "triangle", cut = 1500.0, atk = 16.0),
                    Note(hz = l2, ms = 150, gain = 0.028, wave = "sine", cut = 1900.0, atk = 8.0, at = 55),
                    Note(hz = l1, ms = 140, gain = 0.008, wave = "sine", cut = 1300.0, atk = 12.0, at = 60)
                ),
                "stage_processing" to arrayOf(
                    Note(hz = l2, to = l3, ms = 140, gain = 0.026, wave = "triangle", cut = 1600.0, atk = 16.0),
                    Note(hz = l3, ms = 150, gain = 0.030, wave = "sine", cut = 2000.0, atk = 8.0, at = 55),
                    Note(hz = l2, ms = 140, gain = 0.009, wave = "sine", cut = 1400.0, atk = 12.0, at = 60)
                ),
                "stage_authorizing" to arrayOf(
                    Note(hz = l3, to = l4, ms = 140, gain = 0.027, wave = "triangle", cut = 1800.0, atk = 14.0),
                    Note(hz = l4, ms = 170, gain = 0.028, wave = "sine", cut = 2000.0, atk = 8.0, at = 55),
                    Note(hz = l3, ms = 180, gain = 0.014, wave = "sine", cut = 1700.0, atk = 12.0, at = 70),
                    Note(hz = l2, ms = 150, gain = 0.007, wave = "sine", cut = 1400.0, atk = 14.0, at = 75)
                ),
                "landed" to arrayOf(
                    Note(hz = l1, to = l2, ms = 140, gain = 0.015, wave = "triangle", cut = 1300.0, atk = 28.0),
                    Note(hz = l3, ms = 140, gain = 0.020, wave = "sine", cut = 1800.0, atk = 12.0, at = 70),
                    Note(hz = l4, ms = 150, gain = 0.016, wave = "sine", cut = 1800.0, atk = 14.0, at = 140),
                    Note(hz = l2, ms = 520, gain = 0.030, wave = "sine", cut = 1600.0, atk = 22.0, at = 210),
                    Note(hz = l3, ms = 480, gain = 0.016, wave = "sine", cut = 1600.0, atk = 24.0, at = 210),
                    Note(hz = l1, ms = 420, gain = 0.010, wave = "sine", cut = 1300.0, atk = 26.0, at = 210)
                ),
                "declined" to arrayOf(
                    Note(hz = decline.fromHz, to = decline.glideTo, ms = 130, gain = 0.036, wave = "triangle", cut = 1600.0, atk = 8.0),
                    Note(hz = decline.midHz, ms = 260, gain = 0.038, wave = "sine", cut = 1400.0, atk = 6.0, at = 85),
                    Note(hz = decline.endHz, ms = 360, gain = 0.032, wave = "sine", cut = 1100.0, atk = 8.0, at = 185)
                ),
                "not_completed" to arrayOf(
                    Note(hz = l2, to = l1, ms = 160, gain = 0.024, wave = "triangle", cut = 1500.0, atk = 16.0),
                    Note(hz = l1, ms = 190, gain = 0.028, wave = "sine", cut = 1800.0, atk = 10.0, at = 110),
                    Note(hz = l0, ms = 170, gain = 0.008, wave = "sine", cut = 1300.0, at = 110, atk = 14.0)
                )
            )
        }
    }

    private val presets: List<Preset> = listOf(
        Preset(
            name = "C major",
            ladder = doubleArrayOf(293.66, 392.00, 523.25, 659.25, 783.99),
            decline = DeclineSpec(440.00, 392.00, 329.63, 261.63),
            pulseTunings = arrayOf(
                PulseTuning(196.00, 293.66, 392.00, 587.33),
                PulseTuning(261.63, 392.00, 523.25, 659.25),
                PulseTuning(329.63, 493.88, 587.33, 783.99),
                PulseTuning(392.00, 523.25, 659.25, 783.99)
            )
        ),
        Preset(
            name = "F major",
            ladder = doubleArrayOf(261.63, 349.23, 440.00, 523.25, 698.46),
            decline = DeclineSpec(440.00, 392.00, 349.23, 261.63),
            pulseTunings = arrayOf(
                PulseTuning(196.00, 261.63, 349.23, 523.25),
                PulseTuning(261.63, 349.23, 440.00, 523.25),
                PulseTuning(349.23, 440.00, 523.25, 698.46),
                PulseTuning(392.00, 523.25, 587.33, 698.46)
            )
        ),
        Preset(
            name = "E/B modal",
            ladder = doubleArrayOf(246.94, 329.63, 440.00, 587.33, 739.99),
            decline = DeclineSpec(369.99, 329.63, 293.66, 246.94),
            pulseTunings = arrayOf(
                PulseTuning(220.00, 293.66, 440.00, 587.33),
                PulseTuning(293.66, 369.99, 440.00, 587.33),
                PulseTuning(369.99, 440.00, 587.33, 739.99),
                PulseTuning(440.00, 587.33, 659.25, 739.99)
            )
        )
    )

    private fun presetNotes(sound: String): Array<Note> =
        presets[0].notesFor(sound) ?: error("missing preset sound $sound")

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

    // Haptic rhythms come straight from the note onsets of the patches. Every preset
    // shares the same rhythm, so these apply to whichever preset is picked.
    // Paid / landed rise from soft to strong, declined / not-completed fall away.
    private val PAID_HAPTICS = hapticsFromNotes(
        presetNotes("paid"),
        amplitudes = intArrayOf(80, 110),
        durationScale = 0.35,
        durationMinMs = 45L,
        durationMaxMs = 70L
    )
    private val LANDED_HAPTICS = hapticsFromNotes(
        presetNotes("landed"),
        amplitudes = intArrayOf(105, 140, 170, 210),
        durationScale = 0.40,
        durationMinMs = 45L,
        durationMaxMs = 90L
    )
    private val DECLINED_HAPTICS = hapticsFromNotes(
        presetNotes("declined"),
        amplitudes = intArrayOf(165, 135, 105),
        durationScale = 0.32,
        durationMinMs = 50L,
        durationMaxMs = 100L
    )
    private val NOT_COMPLETED_HAPTICS = hapticsFromNotes(
        presetNotes("not_completed"),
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
    private val pcmCache = HashMap<String, ShortArray>()
    private val pulseBedPcms = HashMap<String, ShortArray>()
    private var pulseBedTrack: AudioTrack? = null
    private var pulseBedKey = ""
    private val random = java.util.Random()
    @Volatile
    private var activePresetIndex = -1

    private fun activePresetIndex(): Int {
        val current = activePresetIndex
        if (current in presets.indices) return current
        val chosen = random.nextInt(presets.size)
        activePresetIndex = chosen
        return chosen
    }

    private fun newPresetIndex(): Int {
        val current = activePresetIndex
        var chosen = random.nextInt(presets.size)
        if (presets.size > 1 && chosen == current) {
            chosen = (chosen + 1 + random.nextInt(presets.size - 1)) % presets.size
        }
        activePresetIndex = chosen
        android.util.Log.i("WalletHush", "Synth preset: ${presets[chosen].name}")
        return chosen
    }

    fun cyclePresetForPreview() {
        newPresetIndex()
    }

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
                val sounds = listOf(
                    "paid", "landed", "declined", "not_completed",
                    "stage_reading", "stage_processing", "stage_authorizing"
                )
                for (presetIdx in presets.indices) {
                    for (sound in sounds) {
                        pcmFor(sound, presetIdx)
                    }
                    for (stage in 0..3) {
                        pulseBedPcm(presetIdx, stage)
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun pcmFor(canonicalName: String, presetIdx: Int): ShortArray? {
        val preset = presets.getOrNull(presetIdx) ?: return null
        val notes = preset.notesFor(canonicalName) ?: return null
        val key = "$presetIdx:$canonicalName"
        synchronized(lock) {
            pcmCache[key]?.let { return it }
            val rendered = render(notes)
            pcmCache[key] = rendered
            return rendered
        }
    }

    fun play(name: String, volume: Float = 1f, onStarted: (() -> Unit)? = null): Boolean {
        return try {
            val canonicalName = canonical(name)
            val presetIdx = if (canonicalName == "paid") newPresetIndex() else activePresetIndex()
            val pcm = pcmFor(canonicalName, presetIdx) ?: return false
            playPcm(pcm, volume, onStarted)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun pulseStageFor(name: String): Int = when (name.lowercase()) {
        "reading" -> PULSE_STAGE_READING
        "processing" -> PULSE_STAGE_PROCESSING
        "authorizing" -> PULSE_STAGE_AUTHORIZING
        else -> PULSE_STAGE_CONNECTING
    }

    private fun buildPulseBedNotes(tuning: PulseTuning): Array<Note> {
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
                    gain = 0.0030,
                    wave = "sine",
                    cut = 1200.0,
                    atk = 2.0,
                    at = at
                )
            )
        }
        return notes.toTypedArray()
    }

    private fun pulseBedPcm(presetIdx: Int, stage: Int): ShortArray? {
        val preset = presets.getOrNull(presetIdx) ?: return null
        val tuning = preset.pulseTunings.getOrNull(stage) ?: return null
        val key = "$presetIdx:$stage"
        synchronized(lock) {
            pulseBedPcms[key]?.let { return it }
            val rendered = render(buildPulseBedNotes(tuning), PULSE_BED_CYCLE_MS)
            pulseBedPcms[key] = rendered
            return rendered
        }
    }

    private fun createPulseBedLocked(presetIdx: Int, stage: Int): AudioTrack? {
        return try {
            val pcm = pulseBedPcm(presetIdx, stage) ?: return null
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
        val presetIdx = activePresetIndex()
        val key = "$presetIdx:$normalized"
        var oldTrack: AudioTrack? = null
        synchronized(lock) {
            if (pulseBedTrack != null && pulseBedKey == key) return
            oldTrack = pulseBedTrack
            val created = createPulseBedLocked(presetIdx, normalized)
            pulseBedTrack = created
            pulseBedKey = if (created != null) key else ""
        }
        oldTrack?.let { fadeOutTrack(it, PULSE_BED_SWAP_FADE_MS) }
    }

    fun setPulseBedStage(stage: String) {
        val normalized = pulseStageFor(stage)
        val presetIdx = activePresetIndex()
        val key = "$presetIdx:$normalized"
        var oldTrack: AudioTrack? = null
        synchronized(lock) {
            if (pulseBedTrack == null) return
            if (pulseBedKey == key) return
            val replacement = createPulseBedLocked(presetIdx, normalized) ?: return
            oldTrack = pulseBedTrack
            pulseBedTrack = replacement
            pulseBedKey = key
        }
        oldTrack?.let { fadeOutTrack(it, PULSE_BED_SWAP_FADE_MS) }
    }

    fun stopPulseBed(fadeMs: Long = PULSE_BED_FADE_MS) {
        val track: AudioTrack?
        synchronized(lock) {
            track = pulseBedTrack
            pulseBedTrack = null
            pulseBedKey = ""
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
            pulseBedKey = ""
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
            // Iterative envelope steps (same curve as the old per-sample pow, far cheaper).
            val atkCount = ceil(atkSamples.toDouble()).toInt().coerceAtLeast(1)
            val decayCount = (count - atkSamples).coerceAtLeast(1f)
            val atkStep = (n.gain / 0.0001).pow(1.0 / atkCount).toFloat()
            val decayStep = (0.0001 / n.gain).pow(1.0 / decayCount.toDouble()).toFloat()
            val gainF = n.gain.toFloat()
            var curEnv = 0.0001f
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

                val env: Float
                if (i < atkCount) {
                    env = curEnv
                    curEnv *= atkStep
                } else {
                    if (i == atkCount) curEnv = gainF
                    env = curEnv
                    curEnv *= decayStep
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
