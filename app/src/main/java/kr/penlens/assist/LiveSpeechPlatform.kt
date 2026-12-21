package kr.penlens.assist

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

internal fun speechMain(action: () -> Unit) {
    Handler(Looper.getMainLooper()).post(action)
}

internal fun speechNow(): Long = SystemClock.elapsedRealtime()
