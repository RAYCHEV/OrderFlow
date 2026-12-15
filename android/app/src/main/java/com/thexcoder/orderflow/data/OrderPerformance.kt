package com.thexcoder.orderflow.data

import android.os.SystemClock
import android.os.Trace
import android.util.Log
import com.thexcoder.orderflow.BuildConfig
import java.util.concurrent.atomic.AtomicInteger

/** Fixed operation names only. No order, employee or storage identifiers. */
internal object OrderPerformance {
    private val nextCookie = AtomicInteger()

    fun start(stage: String): Span {
        if (!BuildConfig.DEBUG) return Span(stage, 0L, 0)
        val cookie = nextCookie.incrementAndGet()
        Trace.beginAsyncSection("OrderFlow:$stage", cookie)
        return Span(stage, SystemClock.elapsedRealtimeNanos(), cookie)
    }

    inline fun <T> measure(stage: String, block: () -> T): T {
        val span = start(stage)
        try { return block() } finally { span.finish() }
    }

    class Span(private val stage: String, private val started: Long, private val cookie: Int) {
        fun finish() {
            if (!BuildConfig.DEBUG || started == 0L) return
            Trace.endAsyncSection("OrderFlow:$stage", cookie)
            Log.d("OrderFlowPerf", "stage=$stage duration_us=${(SystemClock.elapsedRealtimeNanos() - started) / 1_000}")
        }
    }
}
