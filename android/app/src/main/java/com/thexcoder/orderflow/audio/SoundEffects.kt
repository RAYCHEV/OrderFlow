package com.thexcoder.orderflow.audio

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import androidx.annotation.RawRes
import com.thexcoder.orderflow.R
import java.util.concurrent.ConcurrentHashMap

internal enum class SoundCue(@RawRes val resource: Int) {
    BARCODE(R.raw.cue_barcode),
    PHOTO(R.raw.cue_photo),
    ORDER_READY(R.raw.cue_order_ready),
    ORDER_ENDED(R.raw.cue_order_ended),
    FAILURE(R.raw.cue_failure)
}

/** Short, preloaded media cues. A new cue replaces any one still playing. */
internal class SoundEffects(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val loaded = ConcurrentHashMap.newKeySet<Int>()
    private var pool: SoundPool? = null
    private var samples = emptyMap<SoundCue, Int>()
    private var stream = 0
    private var closed = false

    @Synchronized
    fun preload() {
        if (closed || pool != null) return
        val player = SoundPool.Builder()
            .setMaxStreams(1)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build())
            .build()
        pool = player
        player.setOnLoadCompleteListener { _, sample, status ->
            if (status == 0) loaded.add(sample)
        }
        samples = SoundCue.entries.associateWith { player.load(app, it.resource, 1) }
    }

    @Synchronized
    fun isReady(cue: SoundCue): Boolean = samples[cue]?.let(loaded::contains) == true

    @Synchronized
    fun play(cue: SoundCue, enabled: () -> Boolean = { true }): Boolean {
        if (!enabled()) return false
        val player = pool ?: return false
        val sample = samples[cue]?.takeIf { it in loaded } ?: return false
        if (audio?.ringerMode != AudioManager.RINGER_MODE_NORMAL) return false
        when (notifications?.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> return false
        }
        stream = player.play(sample, 1f, 1f, 1, 0, 1f)
        return stream != 0
    }

    @Synchronized
    fun stop() {
        if (stream != 0) pool?.stop(stream)
        stream = 0
    }

    @Synchronized
    override fun close() {
        closed = true
        pool?.release()
        pool = null
        samples = emptyMap()
        loaded.clear()
        stream = 0
    }
}
