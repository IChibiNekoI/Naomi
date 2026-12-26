package com.example.musikplayer

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Mittenfrequenzen der Regler in Hz. Außen sitzen Kuhschwanzfilter, dazwischen Glockenfilter. */
val EQ_BANDS = intArrayOf(60, 230, 910, 3600, 14000)
const val EQ_MAX_DB = 12f

/** Raumeffekt: feedback = Länge des Nachhalls, damp = Dämpfung der Höhen, preDelayMs = Größe des Raums */
enum class Room(val label: Int, val feedback: Float, val damp: Float, val preDelayMs: Int) {
    OFF(R.string.fx_off, 0f, 0f, 0),
    ROOM(R.string.fx_room, 0.74f, 0.50f, 5),
    HALL(R.string.fx_hall, 0.86f, 0.35f, 25)
}

enum class EqPreset(val label: Int, val gains: List<Float>) {
    FLAT(R.string.fx_flat, listOf(0f, 0f, 0f, 0f, 0f)),
    BASS(R.string.fx_bass, listOf(7f, 4f, 0f, 0f, 0f)),
    VOCAL(R.string.fx_vocal, listOf(-2f, -1f, 3f, 4f, 0f)),
    TREBLE(R.string.fx_treble, listOf(0f, 0f, 0f, 4f, 6f)),
    V_SHAPE(R.string.fx_vshape, listOf(5f, 2f, -3f, 2f, 5f))
}

data class EffectState(
    val eqOn: Boolean = false,
    val gains: List<Float> = EqPreset.FLAT.gains,
    val room: Room = Room.OFF,
    val amount: Float = 0.4f
)

/** Gemeinsame Einstellungen: Die Oberfläche schreibt, der Audio-Thread liest. */
object Effects {
    @Volatile var state = EffectState()
        private set

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("effects", Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        val p = prefs(ctx)
        state = EffectState(
            eqOn = p.getBoolean("eqOn", false),
            gains = EQ_BANDS.indices.map { p.getFloat("band$it", 0f) },
            room = Room.entries.firstOrNull { it.name == p.getString("room", null) } ?: Room.OFF,
            amount = p.getFloat("amount", 0.4f)
        )
    }

    /** Sofort hörbar machen. [save] = false, solange ein Regler noch gezogen wird. */
    fun set(ctx: Context, s: EffectState, save: Boolean = true) {
        state = s
        if (!save) return
        val e = prefs(ctx).edit()
            .putBoolean("eqOn", s.eqOn)
            .putString("room", s.room.name)
            .putFloat("amount", s.amount)
        s.gains.forEachIndexed { i, g -> e.putFloat("band$i", g) }
        e.apply()
    }
}

private class Biquad(private val b0: Float, private val b1: Float, private val b2: Float,
                     private val a1: Float, private val a2: Float, channels: Int) {
    private val z1 = FloatArray(channels)
    private val z2 = FloatArray(channels)
    fun run(x: Float, ch: Int): Float {
        val y = b0 * x + z1[ch]
        z1[ch] = b1 * x - a1 * y + z2[ch]
        z2[ch] = b2 * x - a2 * y
        return y
    }
}

/** Filterformeln nach dem "Audio EQ Cookbook" von R. Bristow-Johnson. band: 0 = Bass-Kuhschwanz, 4 = Höhen-Kuhschwanz */
private fun design(band: Int, db: Float, rate: Int, channels: Int): Biquad {
    val f = minOf(EQ_BANDS[band].toDouble(), rate * 0.45)
    val w = 2.0 * PI * f / rate
    val a = 10.0.pow(db / 40.0)
    val cw = cos(w)
    val b0: Double; val b1: Double; val b2: Double; val a0: Double; val a1: Double; val a2: Double
    if (band == 0 || band == EQ_BANDS.lastIndex) {
        val s = if (band == 0) 1.0 else -1.0   // Höhen = gespiegelter Bass
        val k = 2.0 * sqrt(a) * sin(w) / 2.0 * sqrt(2.0)
        b0 = a * ((a + 1) - s * (a - 1) * cw + k)
        b1 = s * 2 * a * ((a - 1) - s * (a + 1) * cw)
        b2 = a * ((a + 1) - s * (a - 1) * cw - k)
        a0 = (a + 1) + s * (a - 1) * cw + k
        a1 = s * -2 * ((a - 1) + s * (a + 1) * cw)
        a2 = (a + 1) + s * (a - 1) * cw - k
    } else {
        val alpha = sin(w) / 2.0
        b0 = 1 + alpha * a; b1 = -2 * cw; b2 = 1 - alpha * a
        a0 = 1 + alpha / a; a1 = -2 * cw; a2 = 1 - alpha / a
    }
    return Biquad((b0 / a0).toFloat(), (b1 / a0).toFloat(), (b2 / a0).toFloat(),
        (a1 / a0).toFloat(), (a2 / a0).toFloat(), channels)
}

/** Hoch- oder Tiefpass (12 dB je Oktave), damit der Hall vor allem den Stimmbereich bekommt */
private fun passFilter(hz: Double, highPass: Boolean, rate: Int): Biquad {
    val w = 2.0 * PI * minOf(hz, rate * 0.45) / rate
    val cw = cos(w)
    val alpha = sin(w) / sqrt(2.0)
    val k = if (highPass) 1 + cw else 1 - cw
    val a0 = 1 + alpha
    val b0 = (k / 2 / a0).toFloat()
    val b1 = ((if (highPass) -k else k) / a0).toFloat()
    return Biquad(b0, b1, b0, (-2 * cw / a0).toFloat(), ((1 - alpha) / a0).toFloat(), 1)
}

private class Comb(size: Int) {
    private val buf = FloatArray(size)
    private var i = 0
    private var store = 0f
    fun run(x: Float, feedback: Float, damp: Float): Float {
        val y = buf[i]
        store = y * (1f - damp) + store * damp
        buf[i] = x + store * feedback
        if (++i == buf.size) i = 0
        return y
    }
}

private class Allpass(size: Int) {
    private val buf = FloatArray(size)
    private var i = 0
    fun run(x: Float): Float {
        val b = buf[i]
        buf[i] = x + b * 0.5f
        if (++i == buf.size) i = 0
        return b - x
    }
}

/** Nachhall nach dem Freeverb-Prinzip, ein Kanal. [spread] verschiebt die Längen, damit links und rechts verschieden klingen. */
private class Tank(private val rate: Int, spread: Int) {
    private fun len(n: Int) = max(1, ((n + 0L) * rate / 44100).toInt())
    private val combs = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617).map { Comb(len(it + spread)) }.toTypedArray()
    private val passes = intArrayOf(556, 441, 341, 225).map { Allpass(len(it + spread)) }.toTypedArray()
    fun run(x: Float, feedback: Float, damp: Float): Float {
        var y = 0f
        for (c in combs) y += c.run(x, feedback, damp)
        for (p in passes) y = p.run(y)
        return y
    }
}

/** Equalizer und Raumklang in der Audiokette des Players (nur 16-Bit-PCM, so wie der Player es ausgibt). */
@androidx.annotation.OptIn(UnstableApi::class)
class EffectsAudioProcessor : BaseAudioProcessor() {
    private var applied: EffectState? = null
    private var filters = emptyArray<Biquad>()
    private var preamp = 1f
    private var tanks = emptyArray<Tank>()
    private var delay = FloatArray(1)
    private var delayPos = 0
    private var voiceBand = emptyArray<Biquad>()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) inputAudioFormat
        else AudioProcessor.AudioFormat.NOT_SET

    private fun rebuild(s: EffectState) {
        val rate = inputAudioFormat.sampleRate
        val channels = inputAudioFormat.channelCount
        val old = applied
        if (old == null || old.eqOn != s.eqOn || old.gains != s.gains) {
            filters = if (!s.eqOn) emptyArray() else EQ_BANDS.indices
                .filter { s.gains[it] != 0f }
                .map { design(it, s.gains[it], rate, channels) }.toTypedArray()
            // Vorab leiser drehen, wenn angehoben wird, damit weniger übersteuert
            val boost = if (s.eqOn) max(0f, s.gains.maxOrNull() ?: 0f) else 0f
            preamp = 10f.pow(-boost * 0.6f / 20f)
        }
        if (old == null || old.room != s.room) {
            tanks = if (s.room == Room.OFF) emptyArray()
            else Array(minOf(channels, 2)) { Tank(rate, it * 23) }
            delay = FloatArray(max(1, rate * s.room.preDelayMs / 1000))
            delayPos = 0
            // Bass raus (sonst zerrt und dröhnt es), ganz hohe Zischlaute etwas zurück
            voiceBand = arrayOf(passFilter(350.0, true, rate), passFilter(350.0, true, rate), passFilter(5500.0, false, rate))
        }
        applied = s
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val out = replaceOutputBuffer(size)
        val s = Effects.state
        if (s !== applied) rebuild(s)
        if (filters.isEmpty() && tanks.isEmpty()) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        val channels = inputAudioFormat.channelCount
        val frame = FloatArray(channels)
        val wet = s.amount * 0.7f
        // Etwas Reserve nach oben, weil der Hall zum Originalsignal dazukommt
        val dry = 1f - 0.25f * s.amount
        while (inputBuffer.remaining() >= channels * 2) {
            for (ch in 0 until channels) {
                var x = inputBuffer.short / 32768f * preamp
                for (f in filters) x = f.run(x, ch)
                frame[ch] = x
            }
            if (tanks.isNotEmpty()) {
                val mono = if (channels > 1) frame[0] + frame[1] else frame[0] * 2f
                var voice = mono
                for (f in voiceBand) voice = f.run(voice, 0)
                val delayed = delay[delayPos]
                delay[delayPos] = voice * 0.015f
                if (++delayPos == delay.size) delayPos = 0
                for (ch in tanks.indices) {
                    frame[ch] = frame[ch] * dry + tanks[ch].run(delayed, s.room.feedback, s.room.damp) * wet
                }
            }
            for (ch in 0 until channels) out.putShort((limit(frame[ch]) * 32767f).toInt().toShort())
        }
        out.flip()
    }

    /** Weicher Begrenzer: unterhalb von 0,9 bleibt alles unverändert */
    private fun limit(x: Float): Float {
        val a = abs(x)
        if (a <= 0.9f) return x
        val y = 0.9f + 0.1f * tanh((a - 0.9f) / 0.1f)
        return if (x < 0f) -y else y
    }

    // Nach Sprüngen keinen alten Nachhall mitnehmen
    override fun onFlush() { applied = null }
    override fun onReset() { applied = null }
}
