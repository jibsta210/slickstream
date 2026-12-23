package com.slickstream.tv.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Scale
import com.slickstream.core.model.MediaItem
import com.slickstream.ui.components.RatingBadge
import com.slickstream.ui.theme.Brand

/**
 * What the TV details screen shows while the full details load: the tapped card's artwork, title and
 * synopsis, laid out like [TvDetailsScreen]'s hero so the page doesn't jump when the rest arrives.
 * Nothing here takes focus; Play claims it as soon as the real hero is composed.
 */
@Composable
internal fun TvDetailsPreview(item: MediaItem, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val compact = maxHeight < 620.dp
        val backdropHeight = (maxHeight * 0.78f).coerceIn(240.dp, 560.dp)
        val topInset = if (compact) 48.dp else (maxHeight * 0.28f).coerceIn(56.dp, 220.dp)

        // The same request the hero makes, so the hero then finds this image already in memory.
        val context = LocalContext.current
        val backdropRequest = remember(item.backdropUrl, item.posterUrl) {
            ImageRequest.Builder(context)
                .data(item.backdropUrl ?: item.posterUrl)
                .size(1280, 720)
                .scale(Scale.FILL)
                .build()
        }
        AsyncImage(
            model = backdropRequest,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().height(backdropHeight),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(backdropHeight)
                .drawWithCache {
                    val vertical = Brush.verticalGradient(
                        0.3f to Color.Transparent,
                        1f to Brand.Background,
                        endY = size.height,
                    )
                    val horizontal = Brush.horizontalGradient(
                        0f to Color(0xCC0B0B0F),
                        0.6f to Color.Transparent,
                        endX = size.width,
                    )
                    onDrawBehind {
                        drawRect(horizontal)
                        drawRect(vertical)
                    }
                },
        )

        Column(
            modifier = Modifier
                .padding(top = topInset)
                .fillMaxWidth(0.62f)
                .padding(start = 48.dp, end = 24.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp),
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.displaySmall,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (item.voteAverage > 0.0) {
                    RatingBadge(vote = item.voteAverage)
                    Spacer(Modifier.width(12.dp))
                }
                item.year?.let {
                    Text(it, style = MaterialTheme.typography.bodyLarge, color = Brand.OnSurfaceDim)
                }
            }
            Text(
                text = item.overview,
                style = MaterialTheme.typography.bodyLarge,
                color = Brand.OnSurface.copy(alpha = 0.92f),
                maxLines = if (compact) 2 else 4,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            CircularProgressIndicator(
                color = Brand.Violet,
                strokeWidth = 3.dp,
                modifier = Modifier.size(30.dp),
            )
        }
    }
}
