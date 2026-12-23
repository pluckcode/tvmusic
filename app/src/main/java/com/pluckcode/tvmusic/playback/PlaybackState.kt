package com.pluckcode.tvmusic.playback

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Builds the queue entry for one track; tags fill in title/artist/album once it loads. */
fun trackItem(
    uri: Uri,
    fileTitle: String,
    folder: String,
    title: String? = null,
    artist: String? = null,
    album: String? = null,
): MediaItem = MediaItem.Builder()
    .setMediaId(uri.toString())
    .setUri(uri)
    .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
    .setMediaMetadata(
        MediaMetadata.Builder()
            // displayTitle is only a fallback; ID3/Vorbis tags fill in title/artist/album once loaded.
            .setDisplayTitle(fileTitle)
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setSubtitle(folder)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .build()
    )
    .build()

/**
 * Saves the queue, current track, position and shuffle/repeat modes so the app picks up where it left off
 * after the TV is turned off or the app is killed. The queue goes to a file (it can hold thousands of
 * tracks); the small, frequently changing parts go to preferences.
 */
object PlaybackState {
    private const val PREFS = "playback_state"
    private const val SAVE_EVERY_MS = 10_000L

    private val writer = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    // Main thread only. Null once the saved queue has been loaded into the player.
    private var waitingForRestore: MutableList<(Boolean) -> Unit>? = mutableListOf()
    private var restoredQueue = false

    /**
     * Runs [action] on the main thread once the saved session is in the player (now, if it already is), passing
     * whether a saved queue was put in. A controller hears of that queue a moment later.
     */
    fun whenRestored(action: (restoredQueue: Boolean) -> Unit) {
        waitingForRestore?.add(action) ?: action(restoredQueue)
    }

    /** Remembers whether music was playing when the app went off screen, so it can resume on return. */
    fun setResumeOnReturn(ctx: Context, resume: Boolean) =
        prefs(ctx).edit { putBoolean("resume", resume) }

    /** Whether to start playing again now; clears the flag so it only applies once. */
    fun takeResumeOnReturn(ctx: Context): Boolean {
        val p = prefs(ctx)
        return p.getBoolean("resume", false).also { if (it) p.edit { putBoolean("resume", false) } }
    }

    /**
     * Loads the saved session into [player] (idle; prepare before playing) and keeps it saved as it changes. Main thread.
     * The queue can hold thousands of tracks, so it is read in the background: parsing it on the main thread froze the
     * screen (spinner included) on a cold start, e.g. after the TV reboots.
     */
    @OptIn(UnstableApi::class)
    fun attach(ctx: Context, player: ExoPlayer) {
        val app = ctx.applicationContext
        waitingForRestore = waitingForRestore ?: mutableListOf()
        restoredQueue = false
        writer.execute {
            val saved = runCatching { load(app) }.getOrNull()
            main.post {
                // Something may have been queued meanwhile; don't overwrite it.
                if (saved != null && player.mediaItemCount == 0) {
                    apply(saved, player)
                    restoredQueue = true
                }
                waitingForRestore?.let { waiting -> waitingForRestore = null; waiting.forEach { it(restoredQueue) } }
            }
        }

        val handler = main
        val savePosition = object : Runnable {
            override fun run() {
                handler.removeCallbacks(this)
                savePosition(app, player)
                if (player.isPlaying) handler.postDelayed(this, SAVE_EVERY_MS)
            }
        }
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) saveQueue(app, player)
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                        Player.EVENT_REPEAT_MODE_CHANGED,
                    )
                ) savePosition.run()
            }
        })
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun queueFile(ctx: Context) = File(ctx.filesDir, "queue.json")

    private fun savePosition(ctx: Context, player: Player) {
        if (player.mediaItemCount == 0) return
        prefs(ctx).edit {
            putInt("index", player.currentMediaItemIndex)
            putLong("position", player.currentPosition.coerceAtLeast(0))
            putBoolean("shuffle", player.shuffleModeEnabled)
            putInt("repeat", player.repeatMode)
        }
    }

    private fun saveQueue(ctx: Context, player: Player) {
        val items = JSONArray()
        for (i in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(i)
            val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri ?: continue
            items.put(
                JSONObject()
                    .put("uri", uri.toString())
                    .put("title", item.mediaMetadata.displayTitle?.toString().orEmpty())
                    .put("folder", item.mediaMetadata.subtitle?.toString().orEmpty())
                    // Tags read so far, so the Up Next list keeps them after a restart.
                    .putOpt("tagTitle", item.mediaMetadata.title?.toString())
                    .putOpt("tagArtist", item.mediaMetadata.artist?.toString())
                    .putOpt("tagAlbum", item.mediaMetadata.albumTitle?.toString())
            )
        }
        // The player's shuffle order, so turning shuffle on/off after a restart keeps the same sequence.
        val order = JSONArray()
        val t = player.currentTimeline
        if (!t.isEmpty) {
            var i = t.getFirstWindowIndex(true)
            while (i != C.INDEX_UNSET) {
                order.put(i)
                i = t.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, true)
            }
        }
        val json = JSONObject().put("items", items).put("shuffleOrder", order).toString()
        val file = queueFile(ctx)
        writer.execute {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(json)
            tmp.renameTo(file)
        }
    }

    private class Saved(
        val items: List<MediaItem>,
        val index: Int,
        val position: Long,
        val shuffleOrder: IntArray?,
        val shuffle: Boolean,
        val repeat: Int,
    )

    /** Reads the saved session from disk. Background thread. */
    private fun load(ctx: Context): Saved? {
        val json = runCatching { JSONObject(queueFile(ctx).readText()) }.getOrNull() ?: return null
        val arr = json.optJSONArray("items") ?: return null
        val items = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val uri = o.optString("uri").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            trackItem(
                Uri.parse(uri), o.optString("title"), o.optString("folder"),
                o.optString("tagTitle").ifEmpty { null }, o.optString("tagArtist").ifEmpty { null },
                o.optString("tagAlbum").ifEmpty { null },
            )
        }
        if (items.isEmpty()) return null

        val p = prefs(ctx)
        val order = json.optJSONArray("shuffleOrder")?.let { a -> IntArray(a.length()) { a.optInt(it, -1) } }
        return Saved(
            items = items,
            index = p.getInt("index", 0).coerceIn(0, items.lastIndex),
            position = p.getLong("position", 0L),
            shuffleOrder = order?.takeIf { it.sorted() == items.indices.toList() },
            shuffle = p.getBoolean("shuffle", false),
            repeat = p.getInt("repeat", Player.REPEAT_MODE_OFF),
        )
    }

    /** Puts a loaded session into [player]. Main thread. */
    @OptIn(UnstableApi::class)
    private fun apply(saved: Saved, player: ExoPlayer) {
        player.setMediaItems(saved.items, saved.index, saved.position)
        saved.shuffleOrder?.let { player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(it, System.nanoTime())) }
        player.shuffleModeEnabled = saved.shuffle
        player.repeatMode = saved.repeat
        // Not prepared here: loading now could fail (server offline) and the service's skip-on-error would
        // wander through the queue before anyone pressed play. Play buttons prepare an idle player.
    }
}
