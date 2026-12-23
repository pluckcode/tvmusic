@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.pluckcode.tvmusic.playback

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.exoplayer.source.MediaSource
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Reads the tags of the current track and the next [AHEAD] in play order, and writes their title, artist and
 * album into the queue's items. The player only reads tags for the track it is playing, so without this the
 * Up Next list could show nothing but file names. Remote tracks are read through [AudioCache], where
 * [Prefetcher] is downloading them anyway.
 */
class TagReader(private val player: Player, private val mediaSourceFactory: MediaSource.Factory, private val ctx: Context) :
    Player.Listener {
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    // Main thread: media IDs already read or queued for reading.
    private val tried = HashSet<String>()

    // Media IDs worth reading right now; a queued read that is no longer wanted is skipped.
    @Volatile private var wanted: Set<String> = emptySet()

    init {
        player.addListener(this)
        update()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(
                Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
            )
        ) update()
    }

    private fun update() {
        val items = upcoming().filter { it.mediaMetadata.title == null && it.mediaId.isNotEmpty() }
        wanted = items.mapTo(HashSet()) { it.mediaId }
        for (item in items) {
            if (!tried.add(item.mediaId)) continue
            executor.execute { read(item) }
        }
    }

    /** The current track and the ones that will play after it, up to [AHEAD]. */
    private fun upcoming(): List<MediaItem> {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return emptyList()
        var i = player.currentMediaItemIndex
        val start = i
        val out = mutableListOf(player.getMediaItemAt(i))
        // Repeat-one would return the same track forever; treat it like repeat-off for lookahead.
        val repeat = if (player.repeatMode == Player.REPEAT_MODE_ONE) Player.REPEAT_MODE_OFF else player.repeatMode
        while (out.size <= AHEAD) {
            i = timeline.getNextWindowIndex(i, repeat, player.shuffleModeEnabled)
            if (i == C.INDEX_UNSET || i == start) break
            out += player.getMediaItemAt(i)
        }
        return out
    }

    /** Background thread. */
    private fun read(item: MediaItem) {
        if (item.mediaId !in wanted) {
            main.post { tried.remove(item.mediaId) }
            return
        }
        val tags = try {
            MetadataRetriever.Builder(ctx, item).setMediaSourceFactory(mediaSourceFactory).build().use { r ->
                val groups = r.retrieveTrackGroups().get(TIMEOUT_S, TimeUnit.SECONDS)
                val b = MediaMetadata.Builder()
                for (g in 0 until groups.length) {
                    val group = groups[g]
                    for (t in 0 until group.length) group.getFormat(t).metadata?.let { b.populateFromMetadata(it) }
                }
                b.build()
            }
        } catch (e: Exception) {
            Log.w("TagReader", "Could not read tags of ${item.mediaId}", e)
            return
        }
        // Blank tags count as missing, as they do on screen.
        if (tags.title?.isNotBlank() != true) return
        main.post { apply(item.mediaId, tags) }
    }

    /** Main thread. The queue may have changed meanwhile, so find the item again by its ID. */
    private fun apply(mediaId: String, tags: MediaMetadata) {
        for (i in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(i)
            if (item.mediaId != mediaId || item.mediaMetadata.title != null) continue
            val md = item.mediaMetadata.buildUpon()
                .setTitle(tags.title)
                .setArtist(tags.artist)
                .setAlbumTitle(tags.albumTitle)
                .build()
            player.replaceMediaItem(i, item.buildUpon().setMediaMetadata(md).build())
        }
    }

    fun release() {
        player.removeListener(this)
        executor.shutdownNow()
        main.removeCallbacksAndMessages(null)
    }

    private companion object {
        const val AHEAD = 20
        const val TIMEOUT_S = 30L
    }
}
