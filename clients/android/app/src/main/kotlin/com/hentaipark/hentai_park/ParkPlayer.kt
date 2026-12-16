package com.hentaipark.hentai_park

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CompletableDeferred

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun createParkPlayer(context: Context): ExoPlayer {
    val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
    val player = ExoPlayer.Builder(context, renderers).build()
    // 只记录播放状态变化，不记录逐帧事件。
    player.addListener(object : Player.Listener {
        private var last: RuntimeJournal.PlaybackState? = null
        private fun update(state: RuntimeJournal.PlaybackState) {
            if (state == last) return
            last = state
            RuntimeJournal.playerState(state)
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            update(
                when (playbackState) {
                    Player.STATE_IDLE -> RuntimeJournal.PlaybackState.IDLE
                    Player.STATE_BUFFERING -> RuntimeJournal.PlaybackState.BUFFERING
                    Player.STATE_READY -> RuntimeJournal.PlaybackState.READY
                    Player.STATE_ENDED -> RuntimeJournal.PlaybackState.ENDED
                    else -> return
                }
            )
        }
        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            update(RuntimeJournal.PlaybackState.FAILED)
        }
    })
    return player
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
