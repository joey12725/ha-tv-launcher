package org.hatvlauncher.media

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Taps the PCM ExoPlayer is about to hand to the AudioTrack and turns it into log-spaced
 * spectrum bands for the visualizer. No RECORD_AUDIO / Visualizer permission needed.
 *
 * The sink runs ahead of the speakers by its buffer (a few hundred ms), so every snapshot is
 * stamped with its stream time and the UI asks for the one matching the player's position.
 */
@OptIn(UnstableApi::class)
class SpectrumTap : TeeAudioProcessor.AudioBufferSink {
    private var sampleRate = 44_100
    private var channels = 2
    private var encoding = C.ENCODING_PCM_16BIT

    private val window = FloatArray(N)
    private var fill = 0
    private var frames = 0L
    private val hann = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / (N - 1))).toFloat() }
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val edges = IntArray(BANDS + 1)

    private val ringTime = LongArray(RING)
    private val ringBands = Array(RING) { FloatArray(BANDS) }
    private val ringLevel = FloatArray(RING)
    @Volatile private var written = 0L

    /** Set to the player position whenever the stream restarts (seek, new item). */
    @Volatile var basePositionMs = 0L
    /** Raised on flush; the UI clears it after recording [basePositionMs]. */
    @Volatile var needsBase = true

    init { computeEdges() }

    private fun computeEdges() {
        val binHz = sampleRate.toFloat() / N
        val lo = 40f
        val hi = min(16_000f, sampleRate / 2f - binHz)
        var last = 1
        for (i in 0..BANDS) {
            val f = lo * (hi / lo).pow(i.toFloat() / BANDS)
            val bin = max(last, (f / binHz).toInt())
            edges[i] = min(bin, N / 2 - 1)
            last = edges[i] + if (i == 0) 0 else 1
        }
    }

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        sampleRate = if (sampleRateHz > 0) sampleRateHz else 44_100
        channels = max(1, channelCount)
        this.encoding = encoding
        fill = 0
        frames = 0
        computeEdges()
        needsBase = true
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        val b = buffer.duplicate().order(ByteOrder.nativeOrder())
        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                val frameBytes = 2 * channels
                while (b.remaining() >= frameBytes) {
                    var s = 0f
                    repeat(channels) { s += b.short / 32768f }
                    push(s / channels)
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                val frameBytes = 4 * channels
                while (b.remaining() >= frameBytes) {
                    var s = 0f
                    repeat(channels) { s += b.float }
                    push(s / channels)
                }
            }
            else -> return
        }
    }

    private fun push(s: Float) {
        window[fill++] = s
        frames++
        if (fill == N) {
            analyze()
            System.arraycopy(window, N / 2, window, 0, N / 2)
            fill = N / 2
        }
    }

    private fun analyze() {
        var sum = 0f
        for (i in 0 until N) {
            val v = window[i]
            sum += v * v
            re[i] = v * hann[i]
            im[i] = 0f
        }
        fft(re, im)
        val slot = (written % RING).toInt()
        val out = ringBands[slot]
        val norm = 4f / N
        for (band in 0 until BANDS) {
            var peak = 0f
            for (k in edges[band]..max(edges[band], edges[band + 1] - 1)) {
                val m = sqrt(re[k] * re[k] + im[k] * im[k]) * norm
                if (m > peak) peak = m
            }
            val db = 20f * log10(peak + 1e-9f)
            // Gentle tilt so the treble isn't always flat.
            val tilt = 9f * band / BANDS
            out[band] = ((db + tilt - FLOOR_DB) / (CEIL_DB - FLOOR_DB)).coerceIn(0f, 1f)
        }
        val rms = sqrt(sum / N)
        ringLevel[slot] = (rms * 3.2f).coerceIn(0f, 1f)
        // Stream time at the centre of this window.
        ringTime[slot] = (frames - N / 2) * 1000L / sampleRate
        written++
    }

    /** Copies the bands for [positionMs] into [out]; returns the loudness (0..1). */
    fun snapshot(positionMs: Long, out: FloatArray): Float {
        val w = written
        if (w == 0L) { out.fill(0f); return 0f }
        val streamMs = positionMs - basePositionMs
        var best = -1
        val oldest = max(0L, w - RING + 1)
        var i = w - 1
        while (i >= oldest) {
            val slot = (i % RING).toInt()
            if (ringTime[slot] <= streamMs) { best = slot; break }
            i--
        }
        if (best < 0) best = (oldest % RING).toInt()
        System.arraycopy(ringBands[best], 0, out, 0, BANDS)
        return ringLevel[best]
    }

    private fun fft(xr: FloatArray, xi: FloatArray) {
        val n = xr.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = xr[i]; xr[i] = xr[j]; xr[j] = t
                t = xi[i]; xi[i] = xi[j]; xi[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f
                var ci = 0f
                for (k in 0 until len / 2) {
                    val a = i + k
                    val b = a + len / 2
                    val tr = xr[b] * cr - xi[b] * ci
                    val ti = xr[b] * ci + xi[b] * cr
                    xr[b] = xr[a] - tr; xi[b] = xi[a] - ti
                    xr[a] += tr; xi[a] += ti
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }

    companion object {
        const val N = 2048
        const val BANDS = 48
        private const val RING = 192
        private const val FLOOR_DB = -72f
        private const val CEIL_DB = -12f
    }
}
