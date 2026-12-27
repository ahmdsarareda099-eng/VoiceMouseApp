package com.voicemouse

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Base64
import java.util.concurrent.Executors

/** Spoken replies: "gemini" plays the model's 24 kHz PCM, "system" reads the transcript. */
class SndVoice(context: Context, private val mode: String, private val echoCancel: Boolean) {
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0
    @Volatile private var playingUntil = 0L
    @Volatile private var closed = false
    private var track: AudioTrack? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var waiting: String? = null

    init {
        if (mode == "system") {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                waiting?.let { say(it) }
                waiting = null
            }
        }
    }

    /** True while the microphone would only hear our own voice. */
    val blocksMic: Boolean
        get() = if (mode == "system") tts?.isSpeaking == true
        else !echoCancel && SystemClock.elapsedRealtime() < playingUntil

    fun play(data: String) {
        if (mode != "gemini" || closed) return
        val mine = generation
        val pcm = Base64.decode(data, Base64.DEFAULT)
        playingUntil = maxOf(playingUntil, SystemClock.elapsedRealtime()) + pcm.size / 48
        io.execute {
            if (mine != generation || closed) return@execute
            try {
                val t = track ?: AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setSampleRate(24000)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(48000)
                    .build().also { it.play(); track = it }
                var offset = 0
                while (offset < pcm.size && mine == generation && !closed) {
                    val n = t.write(pcm, offset, minOf(4800, pcm.size - offset))
                    if (n <= 0) break
                    offset += n
                }
            } catch (_: Exception) {
            }
        }
    }

    fun say(text: String) {
        if (mode != "system" || closed || text.isBlank()) return
        if (!ttsReady) {
            waiting = text
            return
        }
        val arabic = text.any { it.code in 0x0600..0x06FF }
        tts?.language = java.util.Locale.forLanguageTag(if (arabic) "ar" else "en")
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "snd")
    }

    fun interrupt() {
        if (closed) return
        generation++
        playingUntil = 0L
        waiting = null
        tts?.stop()
        io.execute {
            try {
                track?.pause()
                track?.flush()
                track?.play()
            } catch (_: Exception) {
            }
        }
    }

    fun release() {
        if (closed) return
        closed = true
        generation++
        tts?.stop()
        tts?.shutdown()
        io.execute {
            try {
                track?.release()
            } catch (_: Exception) {
            }
        }
        io.shutdown()
    }
}
