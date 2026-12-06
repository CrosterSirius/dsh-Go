// The soft cue that says "DSH is listening now". YOYO's exit and the panel's arrival
// are not on a fixed clock, so without a sound the person has to watch the screen.
// Media volume (not the ringer) so silent mode does not hide it; SoundPool does not
// take audio focus, so it never stops the music or the call already playing.
package io.github.ccch1mneyyy.dsh_app.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoLog

internal class VoiceReadySound(context: Context) {
    private val pool: SoundPool
    private var sampleId = 0
    private var lastAt = 0L

    @Volatile
    private var loaded = false
    /** 第一次要响的时候样本可能还在加载：记下来，加载完再响。 */
    @Volatile
    private var pending = false

    init {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        pool = SoundPool.Builder()
            .setMaxStreams(2)
            .setAudioAttributes(attributes)
            .build()
        pool.setOnLoadCompleteListener { _, id, status ->
            if (id != sampleId) return@setOnLoadCompleteListener
            if (status == 0) {
                loaded = true
                YoyoLog.write("S2", "ready cue loaded sample=$id")
                if (pending) {
                    pending = false
                    play()
                }
            } else {
                YoyoLog.write("S2", "ready cue load failed status=$status sample=$id")
            }
        }
        sampleId = pool.load(context.applicationContext, R.raw.dsh_voice_ready, 1)
        YoyoLog.write("S2", "ready cue loading sample=$sampleId")
    }

    /** At most once a second; silent until the sample really loaded. */
    fun play() {
        if (!loaded) {
            pending = true
            YoyoLog.write("S2", "ready cue not loaded yet (queued)")
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastAt < 1_000L) return
        lastAt = now
        runCatching { pool.play(sampleId, VOLUME, VOLUME, 1, 0, 1f) }
        YoyoLog.write("S2", "ready cue played")
    }

    fun release() {
        runCatching { pool.release() }
    }

    private companion object {
        /** The two knocks peak at 0.75; 0.70 makes them clearly audible over room noise. */
        const val VOLUME = 0.70f
    }
}
