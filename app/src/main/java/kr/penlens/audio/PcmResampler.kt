package kr.penlens.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal class PcmResampler(private val inputRate: Int, private val outputRate: Int) {
    private val taps = 129
    private val history = ShortArray(taps)
    private var inputs = 0L
    private var outputs = 0L
    private val phases: Int
    private val filters: Array<DoubleArray>

    init {
        require(inputRate > 0 && outputRate > 0)
        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        phases = outputRate / gcd(inputRate, outputRate)
        require(phases <= 1024)
        val cutoff = 0.45 * minOf(1.0, outputRate.toDouble() / inputRate)
        filters = Array(phases) { phase ->
            val fraction = phase.toDouble() / phases
            val weights = DoubleArray(taps) { k ->
                val x = k + fraction - (taps - 1) / 2.0
                val sinc = if (x == 0.0) 2 * cutoff else sin(2 * PI * cutoff * x) / (PI * x)
                val window = 0.42 - 0.5 * cos(2 * PI * k / (taps - 1)) + 0.08 * cos(4 * PI * k / (taps - 1))
                sinc * window
            }
            val sum = weights.sum()
            DoubleArray(taps) { weights[it] / sum }
        }
    }

    fun process(samples: ShortArray, count: Int = samples.size): ShortArray {
        require(count in 0..samples.size)
        val result = ShortArray((count.toLong() * outputRate / inputRate + 2).toInt())
        var size = 0
        for (i in 0 until count) {
            history[(inputs % taps).toInt()] = samples[i]
            while (outputs * inputRate / outputRate == inputs) {
                val phase = ((outputs * inputRate % outputRate) * phases / outputRate).toInt()
                var value = 0.0
                for (k in 0 until taps) {
                    if (inputs < k) break
                    value += history[((inputs - k) % taps).toInt()] * filters[phase][k]
                }
                result[size++] = value.roundToInt().coerceIn(-32768, 32767).toShort()
                outputs++
            }
            inputs++
        }
        return result.copyOf(size)
    }
}
