package com.thexcoder.orderflow

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.thexcoder.orderflow.audio.SoundCue
import com.thexcoder.orderflow.audio.SoundEffects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SoundEffectsTest {
    @Test fun activityRoutesVolumeButtonsToMedia() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { assertEquals(AudioManager.STREAM_MUSIC, it.volumeControlStream) }
        }
    }

    @Test fun soundPoolPreloadsEveryBundledCue() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SoundEffects(context).use { sounds ->
            sounds.preload()
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (SoundCue.entries.any { !sounds.isReady(it) } && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(20)
            }
            for (cue in SoundCue.entries) {
                assertTrue("SoundPool could not decode $cue", sounds.isReady(cue))
                assertFalse("Disabled cue played: $cue", sounds.play(cue) { false })
            }

            val audio = context.getSystemService(AudioManager::class.java)
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (audio?.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
                notifications?.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) {
                for (cue in SoundCue.entries) {
                    assertTrue("SoundPool could not start $cue", sounds.play(cue))
                    sounds.stop()
                }
            }
        }
    }
}
