package com.pluckcode.tvmusic.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import com.pluckcode.tvmusic.R
import com.pluckcode.tvmusic.browse.Entry
import com.pluckcode.tvmusic.browse.cachedTracks
import com.pluckcode.tvmusic.data.Source
import com.pluckcode.tvmusic.net.describe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** A track found under the searched folder, with its folders below that one (e.g. "Artist/Album"). */
private class Hit(val entry: Entry, val folder: String) {
    val key = "$folder/${entry.name}".lowercase()
}

/**
 * Searches every track under [crumb] of [source] by file and folder name. Every word typed must
 * appear somewhere in a track's name or its folders, so "beatles abbey" finds the tracks of that album.
 */
@Composable
fun SearchPanel(source: Source, crumb: Crumb, player: Player?, onPlaying: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<Hit>?>(null) }
    var found by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    val fieldFocus = remember { FocusRequester() }
    val firstResult = remember { FocusRequester() }

    BackHandler(onBack = onClose)
    LaunchedEffect(Unit) { runCatching { fieldFocus.requestFocus() } }
    LaunchedEffect(source.id, crumb.path) {
        hits = try {
            val tracks = cachedTracks(ctx, source, crumb.path) { found = it }
            withContext(Dispatchers.Default) {
                val root = commonFolder(tracks.map { it.path })
                tracks.map { Hit(it, it.path.removePrefix(root).substringBeforeLast('/', "").trim('/')) }
                    .sortedBy { it.key }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.describe()
            emptyList()
        }
    }

    val words = query.lowercase().split(' ').filter { it.isNotBlank() }
    val all = hits
    val results = remember(all, words) {
        if (all == null || words.isEmpty()) emptyList() else all.filter { h -> words.all { it in h.key } }
    }

    fun play(start: Int, shuffle: Boolean = false) {
        val p = player ?: return
        p.shuffleModeEnabled = shuffle
        p.setMediaItems(results.map { it.entry.toMediaItem(it.folder.substringAfterLast('/').ifEmpty { crumb.name }) },
            if (shuffle) results.indices.random() else start, 0L)
        p.prepare()
        p.play()
        onPlaying()
    }

    Column {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
            singleLine = true,
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            placeholder = { Text(stringResource(R.string.search)) },
            textStyle = MaterialTheme.typography.titleMedium,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                keyboard?.hide()
                if (results.isNotEmpty()) runCatching { firstResult.requestFocus() }
            }),
        )
        Spacer(Modifier.height(12.dp))
        when {
            all == null -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(); Text(stringResource(R.string.search_gathering, found))
            }
            error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
            words.isEmpty() -> Text(pluralStringResource(R.plurals.search_hint, all.size, all.size))
            results.isEmpty() -> Text(stringResource(R.string.search_none))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (results.isNotEmpty()) {
                        TvButton(stringResource(R.string.play_all, results.size), { play(0) }, icon = Icons.Filled.PlayArrow)
                        TvButton(stringResource(R.string.shuffle), { play(0, shuffle = true) }, icon = Icons.Filled.Shuffle)
                    }
                    TvButton(stringResource(R.string.close_search), onClose, icon = Icons.Filled.Close)
                }
            }
            itemsIndexed(results, key = { _, h -> h.entry.path }) { i, h ->
                TvCard(
                    onClick = { play(i) },
                    modifier = (if (i == 0) Modifier.focusRequester(firstResult) else Modifier).fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.MusicNote, null)
                    Column {
                        Text(h.entry.name.substringBeforeLast('.'), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (h.folder.isNotEmpty()) Text(
                            h.folder.replace("/", "  ›  "), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.StartEllipsis,
                        )
                    }
                }
            }
        }
    }
}

/** The folder all of [paths] sit in, ending in '/', or "" if they share none. */
private fun commonFolder(paths: List<String>): String {
    if (paths.isEmpty()) return ""
    var prefix = paths.first().substringBeforeLast('/', "") + "/"
    for (p in paths) while (prefix.isNotEmpty() && !p.startsWith(prefix)) {
        prefix = prefix.dropLast(1).substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
    }
    return prefix
}
