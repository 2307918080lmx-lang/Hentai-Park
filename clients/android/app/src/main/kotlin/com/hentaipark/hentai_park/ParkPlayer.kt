package com.hentaipark.hentai_park

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CompletableDeferred

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun createParkPlayer(context: Context): ExoPlayer {
    val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
    return ExoPlayer.Builder(context, renderers).build()
}

// A PlayerView can be bound before its SurfaceView exists. Some hardware decoders
// cannot switch from the placeholder surface used during early preparation.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal suspend fun ExoPlayer.awaitVideoSurface() {
    while (surfaceSize.width <= 0 || surfaceSize.height <= 0) {
        val ready = CompletableDeferred<Unit>()
        val listener = object : Player.Listener {
            override fun onSurfaceSizeChanged(width: Int, height: Int) {
                if (width > 0 && height > 0) ready.complete(Unit)
            }
        }
        addListener(listener)
        try {
            ready.await()
        } finally {
            removeListener(listener)
        }
    }
}
