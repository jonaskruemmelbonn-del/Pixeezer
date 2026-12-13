package com.lostf1sh.pixelplayeross.presentation.components.player

import android.os.Build
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Size

/**
 * Weich unscharfer Cover-Hintergrund fuer den Vollbild-Player (aehnlich dem Flow-Look):
 * das Cover wird stark vergroessert und verwischt, ein Verlauf aus der Themenfarbe sorgt dafuer,
 * dass Texte und Regler lesbar bleiben. Beim Songwechsel blendet das neue Cover sanft ueber.
 */
@Composable
fun AmbientCoverBackground(
    artUri: String?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val surface = MaterialTheme.colorScheme.surface
    Box(modifier = modifier.fillMaxSize().clipToBounds()) {
        Crossfade(
            targetState = artUri,
            animationSpec = tween(durationMillis = 700),
            label = "ambientCover"
        ) { uri ->
            if (!uri.isNullOrBlank()) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(uri)
                        // Kleine Bitmap reicht: spart Speicher und wirkt schon von selbst weich.
                        .size(Size(160, 160))
                        .memoryCachePolicy(CachePolicy.ENABLED)
                        .crossfade(false)
                        .build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            // Leicht vergroessern, damit die Blur-Raender nicht sichtbar werden.
                            scaleX = 1.35f
                            scaleY = 1.35f
                        }
                        .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(48.dp) else Modifier)
                )
            }
        }
        // Verlauf: oben noch Farbe vom Cover, unten ruhiger fuer Regler und Text.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            surface.copy(alpha = 0.35f),
                            surface.copy(alpha = 0.55f),
                            surface.copy(alpha = 0.85f)
                        )
                    )
                )
        )
    }
}
