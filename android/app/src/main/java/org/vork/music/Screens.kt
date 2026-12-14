package org.vork.music

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.media3.common.Player

/** An album's cover, read when shown; a record sleeve's mark until then (or without one). */
@Composable
fun CoverImage(cover: Cover?, size: Dp, modifier: Modifier = Modifier) {
    val px = with(LocalDensity.current) { size.roundToPx() }
    var bitmap by remember(cover, px) { mutableStateOf(cover?.let { Covers.cached(it, px) }) }
    LaunchedEffect(cover, px) {
        if (bitmap == null && cover != null) bitmap = Covers.load(cover, px)
    }
    Box(modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        val b = bitmap
        if (b != null) {
            Image(b.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Filled.Album, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxSize(0.4f))
        }
    }
}

/**
 * Reads what the list shows: the first and last positions on screen, when
 * their page isn't held (a windowed view; a whole one has them all).
 */
@Composable
fun LoadVisible(source: Any, visible: () -> List<Int>, collection: Collection) {
    // Its error goes once a read works again.
    val trouble = remember(source) { collection.Trouble() }
    DisposableEffect(source) { onDispose { trouble.over() } }
    LaunchedEffect(source) {
        snapshotFlow {
            val v = when (source) {
                is RowSource -> source.version
                is GroupSource -> source.version
                else -> 0
            }
            v to visible()
        }.collect { (version, shown) ->
            if (version == 0) return@collect
            for (i in listOfNotNull(shown.minOrNull(), shown.maxOrNull()).distinct()) {
                try {
                    when (source) {
                        is RowSource -> if (i < source.total && source.get(i) == null) source.ensure(i)
                        is GroupSource -> if (i < source.total && source.get(i) == null) source.ensure(i)
                    }
                    trouble.over()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    trouble.show(e)
                }
            }
        }
    }
}

/** A grid of albums: the groups of an album group view (each an album's tracks in the libraries shown). */
@Composable
fun AlbumGrid(source: GroupSource?, collection: Collection, open: (String) -> Unit, empty: String = "", header: (@Composable () -> Unit)? = null) {
    val total = source?.total ?: 0
    if (total == 0 && header == null) {
        if (empty.isNotEmpty()) Text(empty, modifier = Modifier.padding(24.dp))
        return
    }
    val grid = rememberLazyGridState()
    val offset = if (header != null) 1 else 0
    if (source != null) LoadVisible(source, { grid.layoutInfo.visibleItemsInfo.map { it.index - offset }.filter { it >= 0 } }, collection)
    LazyVerticalGrid(GridCells.Adaptive(150.dp), state = grid, contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        header?.let { h -> item(span = { GridItemSpan(maxLineSpan) }) { h() } }
        if (source != null) items(total) { i ->
            source.version
            val g = source.get(i)
            if (g == null) {
                Box(Modifier.fillMaxWidth().aspectRatio(0.8f))
            } else {
                AlbumCellView(g, collection.shown, open)
            }
        }
    }
}

@Composable
private fun AlbumCellView(g: Group, libraries: List<String>, open: (String) -> Unit) {
    val cell = Cell(g)
    var cover by remember(g.value, g.first.id) { mutableStateOf(Pictures.albumCached(g.first)) }
    LaunchedEffect(g.value, g.first.id) {
        if (cover == null) cover = Pictures.album(libraries, g.first)
    }
    Column(Modifier.clickable { open(g.value) }) {
        CoverImage(cover, 180.dp, Modifier.fillMaxWidth().aspectRatio(1f))
        Text(cell.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
        Text(listOfNotNull(cell.artist.ifEmpty { null }, cell.year?.toString(), "${cell.count} song(s)").joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The artists: the groups of an artist group view. */
@Composable
fun ArtistList(source: GroupSource?, collection: Collection, open: (String, String) -> Unit, empty: String = "") {
    val total = source?.total ?: 0
    if (source == null || total == 0) {
        if (empty.isNotEmpty()) Text(empty, modifier = Modifier.padding(24.dp))
        return
    }
    val list = rememberLazyListState()
    LoadVisible(source, { list.layoutInfo.visibleItemsInfo.map { it.index } }, collection)
    LazyColumn(state = list) {
        items(total) { i ->
            source.version
            val g = source.get(i)
            if (g == null) {
                Box(Modifier.fillMaxWidth().height(72.dp))
                return@items
            }
            val name = g.first.text("file.artist") ?: g.value
            var picture by remember(g.value, g.first.id) { mutableStateOf(Pictures.artistCached(g.first)) }
            LaunchedEffect(g.value, g.first.id) {
                if (picture == null) picture = Pictures.artist(collection.shown, g.first)
            }
            Row(Modifier.fillMaxWidth().clickable { open(g.value, name) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                CoverImage(picture, 56.dp, Modifier.size(56.dp))
                Column(Modifier.padding(start = 16.dp)) {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    Text("${g.count} song(s)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** An artist's albums: a group view of their own, let go when the screen leaves. */
@Composable
fun ArtistScreen(key: String, collection: Collection, actions: TrackActions) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val source = remember(key, collection.generation) { collection.groups(GroupSpec.artistAlbums(key)) }
    DisposableEffect(source) { onDispose { collection.release(source) } }
    // Opened by its follow loop (again later if that fails), while on screen.
    LaunchedEffect(source) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { collection.follow(source) }
    }
    // Their albums, read when played.
    val play: (Boolean) -> Unit = { shuffled ->
        scope.launch {
            val albums = (0 until source.total).mapNotNull { source.get(it)?.value }.mapNotNull { collection.readAlbum(it) }
            val tracks = albums.flatMap { it.tracks }.map(collection::look)
            if (shuffled) actions.shuffle(tracks, albums) else actions.play(tracks, 0, albums)
        }
    }
    AlbumGrid(source, collection, actions.openAlbum, header = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { play(false) }) { Icon(Icons.Filled.PlayArrow, null); Text("Play") }
            OutlinedButton(onClick = { play(true) }) { Icon(Icons.Filled.Shuffle, null); Text("Shuffle") }
        }
    })
}

/**
 * An album: read with `Core.album` (its tracks in the libraries shown, cue
 * sheets cut), and again when its group in the album view changes (a song
 * or a star from elsewhere) or a star is set here.
 */
@Composable
fun AlbumScreen(group: String, collection: Collection, playing: Playing, actions: TrackActions) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val g = collection.albums?.let { it.version; it.find(group) }
    val stamp = g?.let { "${it.count}|${it.first.library}|${it.first.id}|${it.first.attrs}" }
    // Its tracks, counted: the view's version moves on a change to any of them
    // (a star set elsewhere on a track that isn't the group's representative).
    val tracksView = remember(group, collection.generation) { collection.rows(Spec.album(group)) }
    DisposableEffect(tracksView) { onDispose { collection.release(tracksView) } }
    LaunchedEffect(tracksView) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { collection.follow(tracksView) }
    }
    // Opening it (0 to 1) is no change.
    val changes = tracksView.version.coerceAtLeast(1)
    var album by remember(group) { mutableStateOf(collection.albumCache[group]) }
    var read by remember(group) { mutableStateOf(album != null) }
    LaunchedEffect(group, stamp, collection.generation, collection.stars, changes) {
        collection.readAlbum(group)?.let { album = it }
        read = true
    }
    val a = album
    if (a == null) {
        if (read) Text("This album isn't in the libraries shown.", modifier = Modifier.padding(24.dp))
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val tracks = a.tracks.map(collection::look)
    val discs = tracks.mapNotNull { it.disc }.toSet().size > 1
    val cover = a.cover ?: g?.let { Pictures.albumCached(it.first) }
    LazyColumn {
        item {
            Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                CoverImage(cover, 280.dp, Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(1f))
                Text(a.name, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp))
                if (a.artist.isNotEmpty()) {
                    Text(a.artist, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { actions.openArtist(a.sortArtist.ifEmpty { sortForm(a.artist) }, a.artist) })
                }
                val facts = listOfNotNull(a.year?.toString(), "${tracks.size} song(s)", a.duration.takeIf { it > 0 }?.let { duration(it) }, a.libraries.joinToString(", "))
                Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
                    Button(onClick = { actions.play(tracks, 0, listOf(a)) }) { Icon(Icons.Filled.PlayArrow, null); Text("Play") }
                    OutlinedButton(onClick = { actions.shuffle(tracks, listOf(a)) }) { Icon(Icons.Filled.Shuffle, null); Text("Shuffle") }
                }
            }
        }
        itemsIndexed(tracks, key = { _, t -> t.key }) { i, t ->
            if (discs && (i == 0 || tracks[i - 1].disc != t.disc)) {
                Text("Disc ${t.disc ?: 1}", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp))
            }
            TrackRow(
                t,
                lead = { Text(t.number?.toString() ?: "", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(32.dp)) },
                sub = t.artist.takeIf { it.isNotEmpty() && !it.equals(a.artist, true) },
                current = playing.current?.mediaId == t.key,
                actions = actions,
                showAlbum = false,
                onClick = { actions.play(tracks, i, listOf(a)) },
            )
        }
    }
}

/** Every song of the libraries shown, by title: a row view, only the rows on screen read. */
@Composable
fun SongList(source: RowSource?, collection: Collection, playing: Playing, actions: TrackActions, empty: String = "") {
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val total = source?.total ?: 0
    if (source != null) LoadVisible(source, { list.layoutInfo.visibleItemsInfo.map { it.index - 1 }.filter { it >= 0 } }, collection)
    LazyColumn(state = list) {
        item {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { source?.let { actions.shuffleSongs(it) } }, enabled = total > 0) { Icon(Icons.Filled.Shuffle, null); Text("Shuffle all") }
                FilterChip(
                    selected = collection.starredOnly,
                    onClick = { scope.launch { collection.query(collection.search, !collection.starredOnly) } },
                    label = { Text("Starred") },
                    leadingIcon = { Icon(Icons.Filled.Star, null, Modifier.size(18.dp)) },
                )
            }
            if (total == 0 && empty.isNotEmpty()) Text(empty, modifier = Modifier.padding(24.dp))
        }
        if (source != null) items(total) { i ->
            source.version
            val r = source.get(i)
            val t = r?.let { Track.of(it) }?.let(collection::look)
            if (r == null || t == null) {
                Box(Modifier.fillMaxWidth().height(60.dp))
                return@items
            }
            var cover by remember(r.library, r.id) { mutableStateOf(Pictures.albumCached(r)) }
            LaunchedEffect(r.library, r.id) {
                if (cover == null) cover = Pictures.album(collection.shown, r)
            }
            TrackRow(
                t,
                lead = { CoverImage(cover, 48.dp, Modifier.size(48.dp)) },
                sub = listOfNotNull(t.artist.ifEmpty { null }, t.album).joinToString(" · "),
                current = playing.current?.mediaId == t.key,
                actions = actions,
                onClick = { actions.playSongs(source, i) },
            )
        }
    }
}

@Composable
fun TrackRow(
    t: Track,
    lead: @Composable () -> Unit,
    sub: String?,
    current: Boolean,
    actions: TrackActions,
    showAlbum: Boolean = true,
    onClick: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 16.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        lead()
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                t.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (current) FontWeight.Bold else null,
                color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!sub.isNullOrEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        t.duration?.let { Text(duration(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        IconButton(onClick = { actions.star(t) }) {
            Icon(if (t.favorite) Icons.Filled.Star else Icons.Filled.StarBorder, if (t.favorite) "Unstar" else "Star", tint = if (t.favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Play next") }, onClick = { menu = false; actions.playNext(t) })
                DropdownMenuItem(text = { Text("Add to queue") }, onClick = { menu = false; actions.enqueue(t) })
                val group = t.group
                if (showAlbum && group != null) {
                    DropdownMenuItem(text = { Text("Go to album") }, onClick = { menu = false; actions.openAlbum(group) })
                }
                val artist = t.albumArtist ?: t.artist.ifEmpty { null }
                if (artist != null) {
                    DropdownMenuItem(text = { Text("Go to artist") }, onClick = { menu = false; actions.openArtist(t.sortArtist ?: sortForm(artist), artist) })
                }
            }
        }
    }
}

/** At the bottom while something plays: what, and play/pause and next. Tap for the whole player. */
@Composable
fun MiniPlayer(playing: Playing, open: () -> Unit) {
    val item = playing.current ?: return
    val m = item.mediaMetadata
    Surface(tonalElevation = 3.dp) {
        Column {
            val p = if (playing.length > 0) (playing.position.toFloat() / playing.length).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().height(2.dp))
            Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                CoverImage(m.artworkUri?.let { Cover.of(it) }, 44.dp, Modifier.size(44.dp))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(m.title?.toString() ?: "", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(m.artist?.toString() ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PlayPause(playing, Modifier)
                IconButton(onClick = { playing.next() }) { Icon(Icons.Filled.SkipNext, "Next") }
            }
        }
    }
}

@Composable
private fun PlayPause(playing: Playing, modifier: Modifier, big: Boolean = false) {
    val icon = if (playing.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow
    val label = if (playing.playing) "Pause" else "Play"
    Box(contentAlignment = Alignment.Center) {
        if (big) {
            FilledIconButton(onClick = { playing.toggle() }, modifier = modifier.size(72.dp)) { Icon(icon, label, Modifier.size(40.dp)) }
        } else {
            IconButton(onClick = { playing.toggle() }, modifier = modifier) { Icon(icon, label) }
        }
        // Waiting for pieces from another node: say so, so it doesn't look stuck.
        if (playing.buffering) CircularProgressIndicator(Modifier.size(if (big) 80.dp else 40.dp), strokeWidth = 2.dp)
    }
}

/** The whole player: the cover, where the song is, the buttons, and what plays next. */
@Composable
fun NowPlaying(playing: Playing, collection: Collection, actions: TrackActions, close: () -> Unit) {
    val item = playing.current ?: return
    val m = item.mediaMetadata
    val track = playing.trackOf(item.mediaId)?.let(collection::look)
    var dragging by remember { mutableStateOf<Float?>(null) }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = close) { Icon(Icons.Filled.KeyboardArrowDown, "Close") }
                    Spacer(Modifier.weight(1f))
                    Text(m.albumTitle?.toString() ?: "", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clickable {
                        track?.group?.let { close(); actions.openAlbum(it) }
                    })
                    Spacer(Modifier.weight(1f))
                    Spacer(Modifier.size(48.dp))
                }
                CoverImage(m.artworkUri?.let { Cover.of(it) }, 360.dp, Modifier.widthIn(max = 360.dp).fillMaxWidth().aspectRatio(1f).padding(top = 8.dp))
                Row(Modifier.fillMaxWidth().padding(top = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.title?.toString() ?: "", style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(m.artist?.toString() ?: "", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (track != null) {
                        IconButton(onClick = { actions.star(track) }) {
                            Icon(if (track.favorite) Icons.Filled.Star else Icons.Filled.StarBorder, if (track.favorite) "Unstar" else "Star", tint = if (track.favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                val length = playing.length.coerceAtLeast(1)
                Slider(
                    value = dragging ?: (playing.position.toFloat() / length).coerceIn(0f, 1f),
                    onValueChange = { dragging = it },
                    onValueChangeFinished = { dragging?.let { playing.seek((it * length).toLong()) }; dragging = null },
                    modifier = Modifier.padding(top = 12.dp),
                )
                Row(Modifier.fillMaxWidth()) {
                    val at = dragging?.let { (it * length).toLong() } ?: playing.position
                    Text(duration(at / 1000), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.weight(1f))
                    Text(if (playing.length > 0) duration(playing.length / 1000) else "", style = MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    val on = MaterialTheme.colorScheme.primary
                    val off = MaterialTheme.colorScheme.onSurfaceVariant
                    IconButton(onClick = { playing.toggleShuffle() }) { Icon(Icons.Filled.Shuffle, if (playing.shuffle) "Shuffle on" else "Shuffle off", tint = if (playing.shuffle) on else off) }
                    IconButton(onClick = { playing.previous() }) { Icon(Icons.Filled.SkipPrevious, "Previous", Modifier.size(36.dp)) }
                    PlayPause(playing, Modifier, big = true)
                    IconButton(onClick = { playing.next() }) { Icon(Icons.Filled.SkipNext, "Next", Modifier.size(36.dp)) }
                    IconButton(onClick = { playing.cycleRepeat() }) {
                        when (playing.repeat) {
                            Player.REPEAT_MODE_ONE -> Icon(Icons.Filled.RepeatOne, "Repeat this song", tint = on)
                            Player.REPEAT_MODE_ALL -> Icon(Icons.Filled.Repeat, "Repeat all", tint = on)
                            else -> Icon(Icons.Filled.Repeat, "Repeat off", tint = off)
                        }
                    }
                }
                playing.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                HorizontalDivider(Modifier.padding(top = 8.dp))
                Text("Up next", style = MaterialTheme.typography.titleSmall, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
            }
        }
        val at = playing.queue.indexOfFirst { it.mediaId == item.mediaId }
        val next: List<MediaItem> = if (at >= 0) playing.queue.drop(at + 1) else emptyList()
        // A song can be queued twice: keyed by place.
        itemsIndexed(next.take(100), key = { i, q -> "$i:${q.mediaId}" }) { _, q ->
            val qm = q.mediaMetadata
            Row(Modifier.fillMaxWidth().clickable { playing.jump(q) }.padding(horizontal = 24.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                CoverImage(qm.artworkUri?.let { Cover.of(it) }, 40.dp, Modifier.size(40.dp))
                Column(Modifier.padding(start = 12.dp)) {
                    Text(qm.title?.toString() ?: "", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(qm.artist?.toString() ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (next.isEmpty()) item {
            Text(if (playing.repeat == Player.REPEAT_MODE_OFF) "Nothing after this song." else "Starts again from the first.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 24.dp))
        }
    }
}
