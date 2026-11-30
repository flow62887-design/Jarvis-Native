package com.jarvisvoice.app.device

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin Kaldi-style fbank (80 mel, 25ms/10ms, povey window,
 * per-utterance mean norm) for the speaker model.
 *
 * Straight port of 4.21.7 `SpeakerDsp.java`, behaviour unchanged — including
 * the original's pre-emphasis quirk where the first sample is scaled by
 * `(1 - 0.97)` instead of being left untouched. No Android imports: this
 * object is JVM-testable.
 */
object SpeakerDsp {

    const val SR = 16000
    const val NMEL = 80
    private const val FL = 400
    private const val FS = 160
    private const val NFFT = 512

    private val WIN: DoubleArray = DoubleArray(FL) { i ->
        Math.pow(0.5 - 0.5 * cos(2.0 * PI * i / (FL - 1)), 0.85)
    }

    private val MEL: Array<FloatArray> = run {
        val lo = mel(20.0)
        val hi = mel(8000.0)
        val pts = DoubleArray(NMEL + 2) { i -> lo + (hi - lo) * i / (NMEL + 1) }
        Array(NMEL) { m ->
            FloatArray(NFFT / 2 + 1) { k ->
                val b = mel(k.toDouble() * SR / NFFT)
                val l = pts[m]
                val c = pts[m + 1]
                val r = pts[m + 2]
                val v = min((b - l) / (c - l), (r - b) / (r - c))
                max(0.0, v).toFloat()
            }
        }
    }

    private fun mel(hz: Double): Double = 1127.0 * ln(1.0 + hz / 700.0)

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wr = cos(ang)
            val wi = kotlin.math.sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k
                    val b = a + len / 2
                    val xr = re[b] * cr - im[b] * ci
                    val xi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    val nr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** pcm in [-1,1]. Returns frames x 80, or null if shorter than one frame. */
    fun fbank(pcm: FloatArray?): Array<FloatArray>? {
        val n = if (pcm == null) 0 else 1 + (pcm.size - FL) / FS
        if (n < 1 || pcm == null) return null
        val out = Array(n) { FloatArray(NMEL) }
        val re = DoubleArray(NFFT)
        val im = DoubleArray(NFFT)
        val fr = DoubleArray(FL)
        for (t in 0 until n) {
            var mean = 0.0
            for (i in 0 until FL) {
                fr[i] = pcm[t * FS + i] * 32768.0
                mean += fr[i]
            }
            mean /= FL
            for (i in 0 until FL) {
                fr[i] -= mean
            }
            for (i in FL - 1 downTo 1) {
                fr[i] -= 0.97 * fr[i - 1]
            }
            fr[0] -= 0.97 * fr[0]
            for (i in 0 until NFFT) {
                re[i] = if (i < FL) fr[i] * WIN[i] else 0.0
                im[i] = 0.0
            }
            fft(re, im)
            for (m in 0 until NMEL) {
                var s = 0.0
                for (k in 0..NFFT / 2) {
                    val w = MEL[m][k]
                    if (w > 0f) {
                        s += w * (re[k] * re[k] + im[k] * im[k])
                    }
                }
                out[t][m] = ln(max(s, 1.19e-7)).toFloat()
            }
        }
        for (m in 0 until NMEL) {
            var mu = 0.0
            for (t in 0 until n) {
                mu += out[t][m]
            }
            mu /= n
            for (t in 0 until n) {
                out[t][m] -= mu.toFloat()
            }
        }
        return out
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        var d = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            d += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        return (d / (sqrt(na) * sqrt(nb) + 1e-9)).toFloat()
    }

    /** Trim leading/trailing silence by frame energy. Returns the speech part (with 150ms padding). */
    fun trimSilence(x: FloatArray): FloatArray {
        val f = 320
        val nf = x.size / f
        if (nf < 3) return x
        val e = DoubleArray(nf)
        var mx = 0.0
        for (i in 0 until nf) {
            var s = 0.0
            for (j in 0 until f) {
                s += x[i * f + j] * x[i * f + j]
            }
            e[i] = sqrt(s / f)
            mx = max(mx, e[i])
        }
        val th = max(0.008, 0.12 * mx)
        var a = 0
        while (a < nf && e[a] < th) a++
        var b = nf - 1
        while (b > a && e[b] < th) b--
        if (a >= nf) return FloatArray(0)
        val s0 = max(0, (a - 8) * f)
        val s1 = min(x.size, (b + 9) * f)
        return x.copyOfRange(s0, s1)
    }
}
