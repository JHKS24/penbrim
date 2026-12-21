package kr.penlens.render

import android.content.Context
import android.view.MotionEvent
import android.view.MotionPredictor

@android.annotation.TargetApi(34)
internal class InkPrediction private constructor(private val predictor: MotionPredictor) {
    fun record(event: MotionEvent) = predictor.record(event)

    fun predict(aheadNanos: Long): MotionEvent? = predictor.predict((if (android.os.Build.VERSION.SDK_INT >= 35) android.os.SystemClock.uptimeNanos() else System.nanoTime()) + aheadNanos)

    companion object {
        fun create(context: Context): InkPrediction? =
            if (android.os.Build.VERSION.SDK_INT >= 34) InkPrediction(MotionPredictor(context)) else null
    }
}
