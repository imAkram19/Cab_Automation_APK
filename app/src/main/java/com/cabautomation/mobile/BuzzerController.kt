package com.cabautomation.mobile

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin

/**
 * Generates a continuous, high-pitch progressive alarm buzzer on Android's Alarm stream.
 * Escalates frequency and cadence as additional replies are sent while ringing,
 * and stops only when explicitly turned off by the user.
 */
object BuzzerController {
    private const val SAMPLE_RATE = 44100
    private const val AMPLITUDE = 0.92 * Short.MAX_VALUE

    @Volatile
    private var running = false
    private var workerThread: Thread? = null
    private val lock = Any()

    @Volatile
    private var activeTrack: AudioTrack? = null

    fun triggerOrEscalate(ctx: Context): Int {
        if (Prefs.isBuzzerMuted(ctx)) {
            Prefs.appendLog(ctx, "Buzzer muted (skipped sound)")
            return 0
        }
        val level = AutomationState.triggerOrEscalateBuzzer(ctx)
        Prefs.appendLog(ctx, "Buzzer ON (Level $level)")
        ensurePlaying()
        return level
    }

    fun toggleMuteOrStop(ctx: Context) {
        if (AutomationState.snapshot().buzzerActive) {
            stop(ctx)
            return
        }
        val nextMuted = !Prefs.isBuzzerMuted(ctx)
        Prefs.setBuzzerMuted(ctx, nextMuted)
        Prefs.appendLog(ctx, if (nextMuted) "Buzzer MUTED" else "Buzzer UNMUTED")
    }

    fun stop(ctx: Context) {
        synchronized(lock) {
            running = false
            try {
                activeTrack?.pause()
                activeTrack?.flush()
            } catch (_: IllegalStateException) {
            }
            workerThread?.interrupt()
            workerThread = null
        }
        AutomationState.stopBuzzer(ctx)
        Prefs.appendLog(ctx, "Buzzer turned OFF")
    }

    private fun ensurePlaying() {
        synchronized(lock) {
            if (running && workerThread?.isAlive == true) return
            running = true
            val thread = Thread({
                runPlaybackLoop()
            }, "ProgressiveBuzzerThread").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
            }
            workerThread = thread
            thread.start()
        }
    }

    private fun runPlaybackLoop() {
        val minBufBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE / 5 * 2)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        synchronized(lock) {
            if (!running) {
                track.release()
                return
            }
            activeTrack = track
        }

        try {
            track.play()
            while (running && !Thread.currentThread().isInterrupted) {
                val level = AutomationState.snapshot().buzzerLevel.coerceAtLeast(1)
                val sequence = patternForLevel(level)
                for (step in sequence) {
                    if (!running || Thread.currentThread().isInterrupted) break
                    val samples = generateToneSamples(step.freqHz, step.durationMs)
                    writeSamples(track, samples)
                }
            }
        } catch (_: InterruptedException) {
            // Stopped by user
        } finally {
            synchronized(lock) {
                if (activeTrack === track) {
                    activeTrack = null
                }
            }
            try {
                track.stop()
            } catch (_: IllegalStateException) {
            }
            track.release()
        }
    }

    private fun writeSamples(track: AudioTrack, samples: ShortArray) {
        var offset = 0
        val chunkSize = 1024
        while (offset < samples.size && running && !Thread.currentThread().isInterrupted) {
            val count = minOf(chunkSize, samples.size - offset)
            val written = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            offset += written
        }
    }

    private fun generateToneSamples(freqHz: Double, durationMs: Int): ShortArray {
        val totalSamples = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(totalSamples)
        if (freqHz <= 0.0 || totalSamples == 0) return out

        val fadeSamples = (SAMPLE_RATE * 5) / 1000 // 5ms smooth ramp to prevent speaker clicks
        val angularFreq = 2.0 * PI * freqHz / SAMPLE_RATE

        for (i in 0 until totalSamples) {
            val env = when {
                i < fadeSamples -> i.toDouble() / fadeSamples
                i > totalSamples - fadeSamples -> (totalSamples - 1 - i).toDouble() / fadeSamples
                else -> 1.0
            }.coerceIn(0.0, 1.0)

            // Crisp fundamental + subtle 2nd harmonic for high-clarity piercing alarm tone
            val wave = 0.85 * sin(angularFreq * i) + 0.15 * sin(2.0 * angularFreq * i)
            out[i] = (wave * AMPLITUDE * env).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    internal data class ToneStep(val freqHz: Double, val durationMs: Int)

    internal fun patternForLevel(level: Int): List<ToneStep> = when {
        level <= 1 -> listOf(
            ToneStep(2650.0, 240),
            ToneStep(0.0, 140)
        )
        level == 2 -> listOf(
            ToneStep(2850.0, 140),
            ToneStep(3350.0, 140),
            ToneStep(0.0, 60)
        )
        level == 3 -> listOf(
            ToneStep(2800.0, 90),
            ToneStep(3400.0, 90),
            ToneStep(3950.0, 90),
            ToneStep(0.0, 30)
        )
        else -> listOf(
            ToneStep(3000.0, 75),
            ToneStep(3600.0, 75),
            ToneStep(4200.0, 75),
            ToneStep(0.0, 20)
        )
    }
}
