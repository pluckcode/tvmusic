package com.pluckcode.tvmusic.ui

import com.pluckcode.tvmusic.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.pluckcode.tvmusic.browse.Entry
import com.pluckcode.tvmusic.browse.cachedTracks
import com.pluckcode.tvmusic.browse.browserFor
import com.pluckcode.tvmusic.data.PlayHistory
import com.pluckcode.tvmusic.data.Source
import com.pluckcode.tvmusic.data.TrackCache
import com.pluckcode.tvmusic.net.describe
import com.pluckcode.tvmusic.playback.trackItem
import kotlin.coroutines.cancellation.CancellationException

/** A folder in the trail; [returnIndex] is the entry to focus when it is shown again. */
class Crumb(val path: String, val name: String, var returnIndex: Int = 0)

private sealed interface Load {
    data object Loading : Load
    data class Ok(val entries: List<Entry>, val crumb: Crumb) : Load
    data class Err(val message: String) : Load
}

internal val audioPermission =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

@Composable
fun BrowseScreen(source: Source, crumbs: SnapshotStateList<Crumb>, player: Player?, onPlaying: () -> Unit) {
    val ctx = LocalContext.current
    val browser = remember(source.id) { browserFor(ctx, source) }
    var load by remember { mutableStateOf<Load>(Load.Loading) }
    var reload by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val focusTarget = remember { FocusRequester() }
    var focusIndex by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(false) }
    val searchButton = remember { FocusRequester() }

    var granted by remember {
        mutableStateOf(
            !source.usesMediaLibrary ||
                ContextCompat.checkSelfPermission(ctx, audioPermission) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }

    val crumb = crumbs.last()
    LaunchedEffect(crumb.path, reload, granted) {
        if (!granted) { permLauncher.launch(audioPermission); load = Load.Err(ctx.getString(R.string.permission_needed)); return@LaunchedEffect }
        load = Load.Loading
        load = try {
            Load.Ok(browser.list(crumb.path), crumb)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Load.Err(e.describe())
        }
        val entries = (load as? Load.Ok)?.entries ?: return@LaunchedEffect
        if (entries.isNotEmpty()) {
            focusIndex = crumb.returnIndex.coerceIn(0, entries.lastIndex) + HEADER_ITEMS
            listState.scrollToItem((focusIndex - 2).coerceAtLeast(0))
            withFrameNanos { }
            runCatching { focusTarget.requestFocus() }
        }
    }

    BackHandler(enabled = crumbs.size > 1) { crumbs.removeAt(crumbs.lastIndex) }

    fun play(files: List<Entry>, start: Int, shuffle: Boolean = false) {
        val p = player ?: return
        p.shuffleModeEnabled = shuffle
        p.setMediaItems(files.map { it.toMediaItem(crumb.name) }, if (shuffle) files.indices.random() else start, 0L)
        p.prepare()
        p.play()
        onPlaying()
    }

    if (searching) {
        SearchPanel(source, crumb, player, onPlaying, onClose = { searching = false })
        return
    }
    LaunchedEffect(Unit) {
        // Coming back from search: put focus back on its button.
        if (load is Load.Ok) { withFrameNanos { }; runCatching { searchButton.requestFocus() } }
    }

    Column {
        Text(
            crumbs.joinToString("  ›  ") { it.name },
            style = MaterialTheme.typography.headlineSmall,
            maxLines = 1, overflow = TextOverflow.StartEllipsis,
        )
        Spacer(Modifier.height(12.dp))
        when (val l = load) {
            Load.Loading -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(); Text(stringResource(R.string.loading))
            }
            is Load.Err -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(l.message, color = MaterialTheme.colorScheme.error)
                TvButton(
                    stringResource(R.string.retry),
                    { if (!granted) permLauncher.launch(audioPermission) else reload++ },
                    Modifier.focusRequester(focusTarget),
                    icon = Icons.Filled.Refresh,
                )
                LaunchedEffect(Unit) { runCatching { focusTarget.requestFocus() } }
            }
            is Load.Ok -> {
                val files = l.entries.filter { !it.isDir }
                LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (files.isNotEmpty()) {
                                TvButton(stringResource(R.string.play_all, files.size), { play(files, 0) }, icon = Icons.Filled.PlayArrow)
                                TvButton(stringResource(R.string.shuffle), { play(files, 0, shuffle = true) }, icon = Icons.Filled.Shuffle)
                            }
                            if (l.entries.any { it.isDir }) {
                                ShuffleAllButton(stringResource(R.string.shuffle_everything_here), player, onPlaying) { onFound ->
                                    cachedTracks(ctx, source, crumb.path, onFound).map { it.toMediaItem(crumb.name) }
                                }
                            }
                            if (l.entries.isNotEmpty()) {
                                TvButton(stringResource(R.string.search), { searching = true }, Modifier.focusRequester(searchButton), icon = Icons.Filled.Search)
                            }
                            TvButton(stringResource(R.string.refresh), { PlayHistory.clearAll(); TrackCache.clear(source.id); crumb.returnIndex = 0; reload++ }, icon = Icons.Filled.Refresh)
                        }
                    }
                    if (l.entries.isEmpty()) item { Text(stringResource(R.string.empty_folder)) }
                    itemsIndexed(l.entries, key = { _, e -> e.path }) { i, e ->
                        val idx = i + HEADER_ITEMS
                        TvCard(
                            onClick = {
                                if (e.isDir) {
                                    crumb.returnIndex = i
                                    crumbs.add(Crumb(e.path, e.name))
                                } else {
                                    crumb.returnIndex = i
                                    play(files, files.indexOf(e))
                                }
                            },
                            // Remember the focused entry, so coming back after the app was cleared from memory lands on it.
                            modifier = (if (idx == focusIndex) Modifier.focusRequester(focusTarget) else Modifier)
                                .onFocusChanged { if (it.isFocused) l.crumb.returnIndex = i }
                                .fillMaxWidth(),
                        ) {
                            Icon(if (e.isDir) Icons.Filled.Folder else Icons.Filled.MusicNote, null)
                            Text(e.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

private const val HEADER_ITEMS = 1

fun Entry.toMediaItem(folder: String): MediaItem = trackItem(playUri!!, name.substringBeforeLast('.'), folder)

