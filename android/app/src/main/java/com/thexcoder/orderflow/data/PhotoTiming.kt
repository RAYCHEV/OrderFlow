package com.thexcoder.orderflow.data

import android.os.SystemClock
import android.util.Log
import com.thexcoder.orderflow.BuildConfig

internal object PhotoTiming {
    fun now(): Long = SystemClock.elapsedRealtimeNanos()
    fun cameraInfo(zsl: Boolean, resolution: android.util.Size?) {
        if (BuildConfig.DEBUG) Log.d("OrderFlowPhotoTiming", "Camera ZSL supported=$zsl JPEG resolution=$resolution")
    }

    fun log(stage: String, start: Long) {
        if (BuildConfig.DEBUG) Log.d("OrderFlowPhotoTiming", "$stage ms=${(now() - start) / 1_000_000.0}")
    }
}
