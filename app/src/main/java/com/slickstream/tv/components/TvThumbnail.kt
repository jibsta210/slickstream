package com.slickstream.tv.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil.request.ImageRequest

/** Request for a small card image: decoded no larger than [widthPx] x [heightPx], and no crossfade. */
@Composable
fun rememberTvThumbnail(url: String?, widthPx: Int, heightPx: Int): ImageRequest {
    val context = LocalContext.current
    return remember(url, widthPx, heightPx) {
        ImageRequest.Builder(context)
            .data(url)
            .size(widthPx, heightPx)
            .crossfade(false)
            .build()
    }
}
