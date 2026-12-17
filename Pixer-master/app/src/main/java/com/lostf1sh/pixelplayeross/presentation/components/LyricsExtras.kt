package com.lostf1sh.pixelplayeross.presentation.components

import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lostf1sh.pixelplayeross.R
import com.lostf1sh.pixelplayeross.data.model.LyricsProviders
import com.lostf1sh.pixelplayeross.data.model.ProviderPickerEntry
import com.lostf1sh.pixelplayeross.data.model.ProviderPickerState
import com.lostf1sh.pixelplayeross.data.model.ProviderResultStatus

/** Kleine Kapsel am Ende der Lyrics: oeffnet die Anbieter-Auswahl. Gleicher Stil wie die Titel-Kapsel. */
@Composable
fun LyricsProviderChip(
    onClick: () -> Unit,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium, dampingRatio = Spring.DampingRatioMediumBouncy),
        label = "providerChipScale"
    )
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = CircleShape,
        modifier = modifier
            .scale(scale)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = androidx.compose.foundation.LocalIndication.current,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = stringResource(R.string.lyrics_provider_change),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/** Erscheint, wenn der Nutzer weggescrollt hat: springt zurueck zur aktuell gesungenen Zeile. */
@Composable
fun LyricsResyncButton(
    visible: Boolean,
    pointsUp: Boolean,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(180)) + scaleIn(
            initialScale = 0.8f,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioMediumBouncy)
        ) + slideInVertically(tween(220)) { it / 2 },
        exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.9f, animationSpec = tween(140)) +
            slideOutVertically(tween(160)) { it / 2 }
    ) {
        val interaction = remember { MutableInteractionSource() }
        val pressed by interaction.collectIsPressedAsState()
        val scale by androidx.compose.animation.core.animateFloatAsState(
            targetValue = if (pressed) 0.94f else 1f,
            animationSpec = spring(stiffness = Spring.StiffnessMedium, dampingRatio = Spring.DampingRatioMediumBouncy),
            label = "resyncScale"
        )
        Surface(
            color = containerColor,
            contentColor = contentColor,
            shape = CircleShape,
            shadowElevation = 6.dp,
            modifier = Modifier
                .scale(scale)
                .clip(CircleShape)
                .clickable(
                    interactionSource = interaction,
                    indication = androidx.compose.foundation.LocalIndication.current,
                    onClick = onClick
                )
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 18.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Crossfade(targetState = pointsUp, animationSpec = tween(200), label = "resyncArrow") { up ->
                    Icon(
                        imageVector = if (up) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Text(
                    text = stringResource(R.string.lyrics_resync),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/** Auswahl, von welchem Anbieter der Songtext fuer den aktuellen Song kommen soll. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsProviderPickerSheet(
    state: ProviderPickerState,
    currentProviderId: String?,
    containerColor: Color,
    contentColor: Color,
    accentColor: Color,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.lyrics_provider_pick_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.lyrics_provider_pick_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            state.entries.forEach { entry ->
                ProviderPickerRow(
                    entry = entry,
                    isCurrent = entry.id == currentProviderId,
                    activeContainer = accentColor,
                    onClick = { onSelect(entry.id) }
                )
            }
        }
    }
}

@Composable
private fun ProviderPickerRow(
    entry: ProviderPickerEntry,
    isCurrent: Boolean,
    activeContainer: Color,
    onClick: () -> Unit
) {
    val available = entry.status == ProviderResultStatus.SYNCED || entry.status == ProviderResultStatus.PLAIN
    val container by animateColorAsState(
        targetValue = when {
            isCurrent -> MaterialTheme.colorScheme.primaryContainer
            available -> MaterialTheme.colorScheme.surfaceContainerHighest
            else -> MaterialTheme.colorScheme.surfaceContainer
        },
        animationSpec = tween(300),
        label = "providerRowColor"
    )
    val content = if (isCurrent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    val alpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (available || entry.status == ProviderResultStatus.LOADING) 1f else 0.5f,
        animationSpec = tween(300),
        label = "providerRowAlpha"
    )
    val isWordSynced = entry.lyrics?.synced?.any { !it.words.isNullOrEmpty() } == true
    val statusText = when (entry.status) {
        ProviderResultStatus.LOADING -> ""
        ProviderResultStatus.SYNCED ->
            stringResource(if (isWordSynced) R.string.lyrics_status_word else R.string.lyrics_status_line)
        ProviderResultStatus.PLAIN -> stringResource(R.string.lyrics_status_plain)
        ProviderResultStatus.NONE -> stringResource(R.string.lyrics_status_none)
    }

    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .then(if (available) Modifier.clickable(onClick = onClick) else Modifier)
            .animateContentSize()
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 18.dp, vertical = 14.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = LyricsProviders.displayName(entry.id),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = content.copy(alpha = alpha)
                )
                Crossfade(targetState = statusText, animationSpec = tween(250), label = "providerStatus") { text ->
                    if (text.isNotEmpty()) {
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodySmall,
                            color = content.copy(alpha = 0.7f * alpha)
                        )
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Crossfade(
                targetState = when {
                    entry.status == ProviderResultStatus.LOADING -> 0
                    isCurrent -> 1
                    else -> 2
                },
                animationSpec = tween(250),
                label = "providerTrailing"
            ) { mode ->
                when (mode) {
                    0 -> CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.5.dp)
                    1 -> Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(22.dp))
                    else -> Spacer(Modifier.size(22.dp))
                }
            }
        }
    }
}

private class SmoothAnchor(var positionMs: Long, var timeMs: Long)

/**
 * Glaettet die Abspielposition fuer die Lyrics. Der Player meldet die Position nur alle 250 ms
 * (bei ausgeblendeter Steuerung sogar nur jede Sekunde). Das macht Wort-Fuellung und Zeilenwechsel
 * ruckelig. Hier wird zwischen den Meldungen pro Bild weitergerechnet und bei jeder neuen
 * Meldung nachgefuehrt. Spruenge (Spulen) werden sofort uebernommen.
 */
@Composable
fun rememberSmoothPlaybackPosition(sampleMs: Long, isPlaying: Boolean): State<Long> {
    val smooth = remember { mutableLongStateOf(sampleMs) }
    val anchor = remember { SmoothAnchor(sampleMs, SystemClock.elapsedRealtime()) }
    val playingState = rememberUpdatedState(isPlaying)

    LaunchedEffect(sampleMs) {
        val now = SystemClock.elapsedRealtime()
        if (!playingState.value) {
            anchor.positionMs = sampleMs
            anchor.timeMs = now
            smooth.longValue = sampleMs
            return@LaunchedEffect
        }
        val estimate = anchor.positionMs + (now - anchor.timeMs).coerceIn(0L, 3_000L)
        val diff = sampleMs - estimate
        if (kotlin.math.abs(diff) > 400L) {
            // Echter Sprung (Seek, Songwechsel): sofort uebernehmen.
            anchor.positionMs = sampleMs
            anchor.timeMs = now
            smooth.longValue = sampleMs
        } else {
            // Kleine Abweichung: sanft zur gemeldeten Position ziehen. Der Anker wird bei jeder
            // Messung neu gesetzt, damit die Schaetzung nie einfriert.
            anchor.positionMs = estimate + diff / 2
            anchor.timeMs = now
        }
    }

    LaunchedEffect(isPlaying) {
        anchor.positionMs = smooth.longValue
        anchor.timeMs = SystemClock.elapsedRealtime()
        if (!isPlaying) return@LaunchedEffect
        while (true) {
            androidx.compose.runtime.withFrameNanos { }
            val elapsed = (SystemClock.elapsedRealtime() - anchor.timeMs).coerceIn(0L, 3_000L)
            val value = anchor.positionMs + elapsed
            // Nie rueckwaerts laufen (kleine Korrekturen werden einfach abgewartet).
            if (value > smooth.longValue) smooth.longValue = value
        }
    }
    return smooth
}
