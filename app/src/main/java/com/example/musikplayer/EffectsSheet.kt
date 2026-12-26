package com.example.musikplayer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Symbol für den Menüeintrag: drei Schieberegler */
@Composable
fun EqualizerIcon() {
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val knobs = floatArrayOf(0.65f, 0.35f, 0.55f)
        knobs.forEachIndexed { i, k ->
            val x = size.width * (0.22f + 0.28f * i)
            drawLine(color, Offset(x, size.height * 0.15f), Offset(x, size.height * 0.85f), 2.dp.toPx(), StrokeCap.Round)
            drawCircle(color, 3.dp.toPx(), Offset(x, size.height * k))
        }
    }
}

@Composable
fun EffectsSheet(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var s by remember { mutableStateOf(Effects.state) }
    fun apply(next: EffectState, save: Boolean = true) {
        s = next
        Effects.set(ctx, next, save)
    }

    val cornerView = androidx.compose.ui.platform.LocalView.current
    val cornerDensity = androidx.compose.ui.platform.LocalDensity.current
    val deviceCorner = remember(cornerView) {
        val insets = cornerView.rootWindowInsets
        val px = listOf(
            android.view.RoundedCorner.POSITION_TOP_LEFT,
            android.view.RoundedCorner.POSITION_TOP_RIGHT,
            android.view.RoundedCorner.POSITION_BOTTOM_LEFT,
            android.view.RoundedCorner.POSITION_BOTTOM_RIGHT
        ).mapNotNull { insets?.getRoundedCorner(it)?.radius }.maxOrNull() ?: 0
        with(cornerDensity) { px.toDp() }
    }
    // Zusätzliche leere Zeile am Ende des Inhalts (scrollt mit, schneidet nichts ab)
    val bottomExtra = if (deviceCorner >= 40.dp) 56.dp else 0.dp

    BounceSheet(onDismissRequest = onDismiss, bubble = true) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp)
        ) {
            Row(Modifier.stagger(0), verticalAlignment = Alignment.CenterVertically) {
                Text(str(R.string.fx_equalizer), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Switch(checked = s.eqOn, onCheckedChange = { apply(s.copy(eqOn = it)) })
            }
            Row(Modifier.stagger(1).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EqPreset.entries.forEach { p ->
                    FilterChip(
                        selected = s.eqOn && s.gains == p.gains,
                        onClick = { apply(s.copy(eqOn = true, gains = p.gains)) },
                        label = { Text(str(p.label)) }
                    )
                }
            }
            EQ_BANDS.forEachIndexed { i, hz ->
                Row(Modifier.stagger(2 + i), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (hz < 1000) "$hz Hz" else "${(hz / 1000f).toString().removeSuffix(".0")} kHz", Modifier.width(64.dp))
                    Box(Modifier.weight(1f)) {
                        PillProgress(
                            progress = { (s.gains[i] + EQ_MAX_DB) / (2 * EQ_MAX_DB) },
                            onChange = { f ->
                                val db = (f * 2 * EQ_MAX_DB - EQ_MAX_DB).roundToInt().toFloat()
                                apply(s.copy(gains = s.gains.toMutableList().also { it[i] = db }), save = false)
                            },
                            onFinished = { apply(s) },
                            enabled = s.eqOn
                        )
                    }
                    val g = s.gains[i].toInt()
                    Text(if (g > 0) "+$g dB" else "$g dB", Modifier.width(56.dp), textAlign = TextAlign.End)
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(str(R.string.fx_room_title), Modifier.stagger(6), style = MaterialTheme.typography.titleLarge)
            Row(Modifier.stagger(6).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Room.entries.forEach { r ->
                    FilterChip(selected = s.room == r, onClick = { apply(s.copy(room = r)) }, label = { Text(str(r.label)) })
                }
            }
            // Immer sichtbar, damit beim Umschalten nichts springt; ohne Effekt ausgegraut
            val roomOn = s.room != Room.OFF
            Text(
                str(R.string.fx_amount),
                modifier = Modifier.stagger(6),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (roomOn) 1f else 0.38f)
            )
            Box(Modifier.stagger(6)) {
                PillProgress(
                    progress = { s.amount },
                    onChange = { apply(s.copy(amount = it.coerceAtLeast(0.05f)), save = false) },
                    onFinished = { apply(s) },
                    enabled = roomOn
                )
            }
            // Luft zum unteren Rand (wie in den Einstellungen)
            Spacer(Modifier.height(32.dp + bottomExtra))
        }
    }
}

/** Beim Öffnen gleiten die Zeilen nacheinander hoch und ein, wie die Titel in der Warteschlange */
@Composable
private fun Modifier.stagger(index: Int): Modifier {
    val progress = LocalSheetProgress.current
    return graphicsLayer {
        val t = ((progress() - 0.2f - 0.045f * index) / 0.5f).coerceIn(0f, 1f)
        alpha = t
        translationY = (1f - t) * 28.dp.toPx()
    }
}
