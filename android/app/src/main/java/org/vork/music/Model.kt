package org.vork.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A song in a library, as the core reads it (its tags, else its path). */
data class Track(
    val ns: String,
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val albumArtist: String?,
    val number: Int?,
    val disc: Int?,
    val year: Int?,
    val genre: String?,
    /** Seconds, if known. */
    val duration: Long?,
    val cap: String,
    val mime: String,
    val favorite: Boolean,
    /** A track in a whole-album file: its start and end there in ms (end null: to the file's end). */
    val clipStartMs: Long? = null,
    val clipEndMs: Long? = null,
    /** Its album's `audio.albumkey` (the album's screen opens by it); null without one. */
    val group: String? = null,
    /** Its album artist's `sort.artist` (the artist's screen opens by it). */
    val sortArtist: String? = null,
    /** A cover when no album is at hand (the one vork-classify fetched). */
    val cover: Cover? = null,
) {
    val key: String get() = "$ns|$id"

    /** The record it is in (a cue track's id is `<record>#<n>`). */
    val record: String get() = id.substringBefore('#')

    /** The bytes it has: the read-cap's last field. */
    val size: Long get() = cap.substringAfterLast(':').toLongOrNull() ?: -1

    fun uri(): Uri = Uri.Builder().scheme(SCHEME).authority("track").appendQueryParameter("ns", ns).appendQueryParameter("cap", cap).build()

    /** For the player: what it plays and shows (the notification, lock screen, car). */
    fun mediaItem(album: Album?): MediaItem {
        val uri = uri()
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist.ifEmpty { null })
            .setAlbumTitle(album?.name ?: this.album)
            .setAlbumArtist(album?.artist ?: albumArtist)
            .setTrackNumber(number)
            .setDiscNumber(disc)
            .setRecordingYear(year)
            .setGenre(genre)
            .setArtworkUri((album?.cover ?: cover)?.uri())
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
        val clip = clipStartMs?.let { start ->
            MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(start)
                .setEndPositionMs(clipEndMs ?: C.TIME_END_OF_SOURCE)
                .build()
        }
        return MediaItem.Builder()
            .setMediaId(key)
            .setUri(uri)
            .apply { if (clip != null) setClippingConfiguration(clip) }
            .setMimeType(mime.ifEmpty { null })
            .setMediaMetadata(meta)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .build()
    }

    companion object {
        const val SCHEME = "vork"

        /** A whole album in one file (cut by a cue sheet): no track number, 20 minutes or more, an album. */
        const val WHOLE_ALBUM_SECONDS = 1200L

        fun of(j: JSONObject) = Track(
            ns = j.getString("ns"),
            id = j.getString("id"),
            title = j.optString("title"),
            artist = j.optString("artist"),
            album = j.str("album"),
            albumArtist = j.str("albumartist"),
            number = j.int("track"),
            disc = j.int("disc"),
            year = j.int("year"),
            genre = j.str("genre"),
            duration = j.int("duration")?.toLong(),
            cap = j.getString("cap"),
            mime = j.optString("mime"),
            favorite = j.optBoolean("favorite"),
            clipStartMs = if (j.isNull("clipStart") || !j.has("clipStart")) null else j.optLong("clipStart"),
            clipEndMs = if (j.isNull("clipEnd") || !j.has("clipEnd")) null else j.optLong("clipEnd"),
        )

        /**
         * A song of a view's row (its derived keys, `file.*`): null if it has
         * no content. A whole-album file (cue) is one song titled by its album.
         */
        fun of(r: Row): Track? {
            val cap = r.blocks.firstOrNull() ?: return null
            val album = r.text("file.album")
            val duration = r.int("duration")?.takeIf { it > 0 }
            val whole = album != null && r.int("file.track") == null && (duration ?: 0) >= WHOLE_ALBUM_SECONDS
            val path = r.text("path").orEmpty()
            val stem = path.substringAfterLast('/').substringBeforeLast('.').ifEmpty { r.id.take(8) }
            return Track(
                ns = r.library,
                id = r.id,
                title = (if (whole) album else r.text("file.title")) ?: stem,
                artist = r.text("audio.artist") ?: r.text("file.artist").orEmpty(),
                album = album,
                albumArtist = r.text("file.artist"),
                number = r.int("file.track")?.toInt()?.takeIf { it > 0 },
                disc = r.int("file.disc")?.toInt()?.takeIf { it > 0 },
                year = r.int("file.year")?.toInt()?.takeIf { it > 0 },
                genre = r.text("audio.genre"),
                duration = duration,
                cap = cap,
                mime = r.text("mime").orEmpty(),
                favorite = r.attrs.optBoolean("favorite"),
                group = r.text("audio.albumkey"),
                sortArtist = r.text("sort.artist"),
                cover = blockCover(r, "cover"),
            )
        }
    }
}

private fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k).ifEmpty { null }
private fun JSONObject.int(k: String): Int? = if (isNull(k) || !has(k)) null else optInt(k).takeIf { it > 0 }

/** An album's cover: an image record's small block and its whole content. */
data class Cover(val ns: String, val thumb: String, val full: String) {
    fun uri(): Uri = Uri.Builder().scheme(Track.SCHEME).authority("cover").appendQueryParameter("ns", ns).appendQueryParameter("thumb", thumb).appendQueryParameter("full", full).build()

    companion object {
        fun of(u: Uri): Cover? {
            if (u.scheme != Track.SCHEME || u.authority != "cover") return null
            return Cover(u.getQueryParameter("ns") ?: return null, u.getQueryParameter("thumb") ?: return null, u.getQueryParameter("full") ?: return null)
        }

        fun of(j: JSONObject?): Cover? = j?.let { Cover(it.getString("ns"), it.getString("thumb"), it.getString("full")) }
    }
}

/** The picture a row's `block:<role>` names (vork-classify's fetched cover or artist photo). */
fun blockCover(r: Row, role: String): Cover? {
    val i = r.int("block:$role")?.toInt() ?: return null
    if (i <= 0) return null
    val cap = r.blocks.getOrNull(i) ?: return null
    return Cover(r.library, cap, cap)
}

/** An album, as `Core.album` reads it: its tracks from any of the libraries shown. */
data class Album(
    val key: String,
    /** Its `audio.albumkey`. */
    val group: String,
    val sortArtist: String,
    val name: String,
    val artist: String,
    val year: Int?,
    val cover: Cover?,
    val tracks: List<Track>,
    /** A picture of its artist (their folder's own). */
    val artistCover: Cover? = null,
) {
    val duration: Long get() = tracks.sumOf { it.duration ?: 0 }
    val libraries: Set<String> get() = tracks.map { it.ns }.toSet()

    companion object {
        fun of(j: JSONObject): Album {
            val t = j.optJSONArray("tracks") ?: JSONArray()
            val group = j.optString("group")
            val sortArtist = j.optString("sortArtist")
            return Album(
                key = j.optString("key"),
                group = group,
                sortArtist = sortArtist,
                name = j.optString("name"),
                artist = j.optString("artist"),
                year = j.int("year"),
                cover = Cover.of(j.optJSONObject("cover")),
                tracks = (0 until t.length()).map { Track.of(t.getJSONObject(it)).copy(group = group.ifEmpty { null }, sortArtist = sortArtist.ifEmpty { null }) },
                artistCover = Cover.of(j.optJSONObject("artistCover")),
            )
        }
    }
}

/** An album or artist as a group view's group shows it: from its representative row. */
class Cell(val group: Group) {
    val name: String get() = group.first.text("file.album") ?: ""
    val artist: String get() = group.first.text("file.artist") ?: ""
    val year: Int? get() = group.first.int("file.year")?.toInt()?.takeIf { it > 0 }
    val count: Int get() = group.count
}

/** `sort.artist` as the derived keys make it (`sort_form`): for an artist without the key at hand. */
fun sortForm(s: String): String {
    val joined = s.lowercase().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    for (article in listOf("the ", "a ", "an ")) {
        val rest = joined.removePrefix(article)
        if (rest != joined && rest.isNotEmpty()) return rest
    }
    return joined
}

/** A library this app may use. */
data class Lib(val name: String, val writable: Boolean)

/** The time from the activity's start to the first albums shown, logged once (the 2 s goal of ADR-0041). */
object Startup {
    var created = 0L
    private var logged = false

    fun firstAlbums() {
        if (logged || created == 0L) return
        logged = true
        Log.i("vork-music", "vork-music: first albums in ${SystemClock.elapsedRealtime() - created} ms")
    }
}

/**
 * What the app shows: the libraries it may use (each shown or not), and
 * vorkd's live views of those shown (ADR-0041): the albums, the artists, the
 * songs, each library's counts. Only the rows on screen are read; the views
 * tell what changes. Nothing reads a whole library.
 *
 * Threading: everything here is called on Main; blocking calls run on IO.
 */
class Collection(private val context: Context) {
    var libraries by mutableStateOf<List<Lib>>(emptyList())
    val hidden = mutableStateListOf<String>().apply { addAll(prefs().getStringSet("hidden", emptySet())!!) }
    var albums by mutableStateOf<GroupSource?>(null)
        private set
    var artists by mutableStateOf<GroupSource?>(null)
        private set
    var songs by mutableStateOf<RowSource?>(null)
        private set
    /** A library's count views: its music, its audio files, and those of them with derived keys. */
    private class Counts(val keyed: RowSource, val files: RowSource, val kinded: RowSource) {
        val all get() = listOf(keyed, files, kinded)
    }
    private var countViews by mutableStateOf<Map<String, Counts>>(emptyMap())
    /**
     * Per library, once counted: its music files with derived keys, and its
     * audio files without derived keys (not yet sorted: an older
     * vork-extractd, or its first pass not there yet; audiobooks with keys
     * are not among them).
     */
    val counts: Map<String, Pair<Int, Int>> by derivedStateOf {
        countViews.filterValues { c -> c.all.all { it.version > 0 } }.mapValues { (_, c) -> c.keyed.total to (c.files.total - c.kinded.total).coerceAtLeast(0) }
    }
    /** The search the lists are open with, and whether Songs shows only the starred. */
    var search by mutableStateOf("")
        private set
    var starredOnly by mutableStateOf(false)
        private set
    /** "Reading libraries…"; null when done. */
    var reading by mutableStateOf<String?>(null)
    var error by mutableStateOf("")
    /** Bumped when the views are opened anew. */
    var generation by mutableIntStateOf(0)
        private set
    /** Bumped when a star was set here (an open album reads itself again). */
    var stars by mutableIntStateOf(0)
        private set

    /** Stars set here, shown at once until the views bring them (or a minute passes). */
    private class Star(val on: Boolean, val until: Long)
    private val starred = mutableStateMapOf<String, Star>()

    /** Albums as last read, by group (the screen shows one at once when opened again). */
    val albumCache = HashMap<String, Album>()

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loading = Mutex()
    private val troubles = HashMap<Any, Trouble>()

    private fun prefs() = context.getSharedPreferences("collection", Context.MODE_PRIVATE)

    val shown: List<String> get() = libraries.map { it.name }.filter { it !in hidden }
    private val shownJson: String get() = JSONArray(shown).toString()

    fun toggle(name: String) {
        if (name in hidden) hidden.remove(name) else hidden.add(name)
        prefs().edit().putStringSet("hidden", hidden.toSet()).apply()
    }

    /** `t` with the star set here, if any. */
    fun look(t: Track): Track {
        val s = starred["${t.ns}|${t.record}"] ?: return t
        return if (SystemClock.elapsedRealtime() < s.until) t.copy(favorite = s.on) else t
    }

    /** Stars a track here at once, as the core was asked to. */
    fun starred(t: Track, on: Boolean) {
        starred["${t.ns}|${t.record}"] = Star(on, SystemClock.elapsedRealtime() + 60_000)
    }

    fun starSaved() {
        stars += 1
    }

    /** The error the last album read showed (gone when one works again). */
    private val albumTrouble = Trouble()

    /** The album of `group` in the libraries shown, read now (null: none, or an error, shown). */
    suspend fun readAlbum(group: String): Album? {
        val libs = shownJson
        val answer = core { Core.album(libs, group) }
        if (answer == "null") {
            albumTrouble.over()
            return null
        }
        val j = JSONObject(answer)
        if (j.has("error")) {
            albumTrouble.show(j.optString("error"))
            return null
        }
        albumTrouble.over()
        return Album.of(j).also { albumCache[group] = it }
    }

    /** A group view of the libraries shown (an artist's albums): [release] it when its screen leaves. */
    fun groups(spec: JSONObject): GroupSource = GroupSource(shown, spec)

    /** A row view of the libraries shown (an open album's count): [release] it when its screen leaves. */
    fun rows(spec: JSONObject): RowSource = RowSource(shown, spec)

    /** Lets a view go, off Main. */
    fun release(source: Any) {
        troubles.remove(source)?.over()
        background.launch {
            runCatching {
                when (source) {
                    is RowSource -> source.release()
                    is GroupSource -> source.release()
                }
            }
        }
    }

    /** Opens [source] with [open] now; if that fails, the error shows and its follow loop opens it later. */
    private suspend fun tryOpen(source: Any, open: suspend () -> Unit) {
        val trouble = troubles.getOrPut(source) { Trouble() }
        try {
            open()
            trouble.over()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            trouble.show(e)
        }
    }

    /** Reads the libraries and opens the views of those shown anew. */
    suspend fun load() = loading.withLock { loadNow() }

    private suspend fun loadNow() {
        val answer = core { Core.libraries() }
        if (answer.trimStart().startsWith("{")) {
            error = JSONObject(answer).optString("error")
            return
        }
        error = ""
        val a = JSONArray(answer)
        libraries = (0 until a.length()).map { a.getJSONObject(it) }.map { Lib(it.getString("name"), it.optBoolean("writable")) }
        starred.clear()
        albumCache.clear()
        Pictures.clear()
        reading = "Reading libraries…"
        try {
            openLists()
            // Every library's counts (hidden ones too, to say what's in them).
            val old = countViews.values.toList()
            val counts = libraries.associate { l ->
                val one = listOf(l.name)
                l.name to Counts(RowSource(one, Spec.library()), RowSource(one, Spec.files()), RowSource(one, Spec.kinded()))
            }
            countViews = counts
            old.forEach { c -> c.all.forEach { release(it) } }
            for (c in counts.values) for (v in c.all) tryOpen(v) { v.open() }
        } finally {
            reading = null
            generation += 1
        }
    }

    /**
     * Opens the lists (albums, artists, songs) of the libraries shown, with
     * the search, and lets the old ones go. Each is held as soon as it is
     * made: one that fails to open is opened by its follow loop later.
     */
    private suspend fun openLists() {
        val names = shown
        val old = listOfNotNull(albums, artists, songs)
        if (names.isEmpty()) {
            albums = null
            artists = null
            songs = null
            old.forEach { release(it) }
            return
        }
        val al = GroupSource(names, GroupSpec.albums(search))
        val ar = GroupSource(names, GroupSpec.artists(search))
        val so = RowSource(names, Spec.songs(search, starredOnly))
        albums = al
        artists = ar
        songs = so
        old.forEach { release(it) }
        tryOpen(al) { al.open() }
        if (al.total > 0) Startup.firstAlbums()
        tryOpen(ar) { ar.open() }
        tryOpen(so) {
            so.open()
            so.ensure(0)
        }
    }

    /** Opens the lists anew with a search (words, all must match) and Songs' starred filter. */
    suspend fun query(search: String, starredOnly: Boolean) = loading.withLock {
        if (search == this.search && starredOnly == this.starredOnly) return@withLock
        this.search = search
        this.starredOnly = starredOnly
        reading = "Searching…"
        try {
            openLists()
        } finally {
            reading = null
            generation += 1
        }
    }

    /**
     * Waits on [s] while it's held, applying what it says; opens it first if
     * that hasn't worked yet ([rows]: and reads its first page).
     */
    suspend fun follow(s: RowSource, rows: Boolean = false) = keep(s, { s.closed }) {
        if (s.version == 0) {
            s.open()
            if (rows) s.ensure(0)
        } else {
            s.waitAndApply(60_000)
        }
    }

    suspend fun follow(g: GroupSource) = keep(g, { g.closed }) {
        if (g.version == 0) g.open() else g.waitAndApply(60_000)
    }

    /** Follows every view held, until cancelled (a new [generation], or the app leaves the screen). */
    suspend fun followAll() = coroutineScope {
        albums?.let { g -> launch { follow(g) } }
        artists?.let { g -> launch { follow(g) } }
        songs?.let { s -> launch { follow(s, rows = true) } }
        countViews.values.forEach { c -> c.all.forEach { v -> launch { follow(v) } } }
    }

    /**
     * Runs [step] again and again until [done]; an error shows, and it tries
     * again a little later. The error it showed goes once a step works again,
     * or once [source] is let go.
     */
    private suspend fun keep(source: Any, done: () -> Boolean, step: suspend () -> Unit) {
        val trouble = troubles.getOrPut(source) { Trouble() }
        while (!done()) {
            try {
                step()
                trouble.over()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (done()) return
                trouble.show(e)
                delay(5_000)
            }
        }
    }

    /** An error one loop shows, taken away when that loop works again (unless another took its place). */
    inner class Trouble {
        private var shown: String? = null

        fun show(e: Exception) = show(e.message ?: e.toString())

        fun show(m: String) {
            error = m
            shown = m
        }

        fun over() {
            val m = shown ?: return
            if (error == m) error = ""
            shown = null
        }
    }
}

/** Names a folder's cover goes by, the first preferred (as the core's `COVER_NAMES`). */
val COVER_NAMES = listOf("cover", "folder", "front", "album", "albumart")
/** An artist's folder: their own picture first. */
val ARTIST_NAMES = listOf("artist") + COVER_NAMES

/**
 * Album covers and artist pictures for the cells on screen, found as the
 * Global Constraints of ADR-0041 part 4 say (a saved cover, the folder's, the
 * fetched one), each once, kept for the app's life.
 */
object Pictures {
    private val albums = HashMap<String, Cover?>()
    private val artists = HashMap<String, Cover?>()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val lookups = Dispatchers.IO.limitedParallelism(4)

    private fun folderOf(path: String): String = path.substringBeforeLast('/', "")

    /** A cover as the core answers one: `{ns, thumb, full}` or `null`. */
    private fun answer(s: String): Cover? = s.trim().takeIf { it.startsWith("{") }?.let { Cover.of(JSONObject(it)) }

    private fun albumKey(r: Row) = r.text("audio.albumkey") ?: "${r.library}|${folderOf(r.text("path").orEmpty())}"
    private fun artistKey(r: Row) = r.text("sort.artist") ?: r.text("file.artist").orEmpty()

    fun albumCached(r: Row): Cover? = albums[albumKey(r)]
    fun artistCached(r: Row): Cover? = artists[artistKey(r)]

    /** Found anew from the next reload on (a cover put in since). */
    fun clear() {
        albums.clear()
        artists.clear()
    }

    /** The cover of the album row [r] is in (its group's representative, or a song). */
    suspend fun album(libraries: List<String>, r: Row): Cover? {
        val key = albumKey(r)
        if (albums.containsKey(key)) return albums[key]
        val libs = JSONArray(libraries).toString()
        val artist = r.text("file.artist").orEmpty()
        val name = r.text("file.album").orEmpty()
        val folder = folderOf(r.text("path").orEmpty())
        val found = withContext(lookups) { answer(Core.albumCover(libs, r.library, artist, name, folder)) }
        val c = found ?: blockCover(r, "cover")
        albums[key] = c
        return c
    }

    /** An artist's picture from their group's representative [r]: their folder's, the fetched one, else its album's cover. */
    suspend fun artist(libraries: List<String>, r: Row): Cover? {
        val key = artistKey(r)
        if (artists.containsKey(key)) return artists[key]
        val name = r.text("file.artist").orEmpty()
        // The folder above the album's, when it is named for the artist.
        val above = folderOf(folderOf(r.text("path").orEmpty()))
        val own = if (above.isNotEmpty() && above.substringAfterLast('/').equals(name, ignoreCase = true)) {
            val names = JSONArray(ARTIST_NAMES).toString()
            withContext(lookups) { answer(Core.folderCover(r.library, above, names)) }
        } else null
        val c = own ?: blockCover(r, "artist") ?: album(libraries, r)
        artists[key] = c
        return c
    }
}

/**
 * Covers as bitmaps: read through the core, decoded no bigger than shown,
 * kept in memory while there's room.
 */
object Covers {
    private const val MAX = 16L shl 20

    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val reads = Dispatchers.IO.limitedParallelism(4)

    fun cached(c: Cover, side: Int): Bitmap? = cache.get(key(c, side))

    private fun key(c: Cover, side: Int) = "${c.full}@$side"

    /** The cover at about `side` pixels: its small block when that's enough, else the whole picture. */
    suspend fun load(c: Cover, side: Int): Bitmap? {
        cache.get(key(c, side))?.let { return it }
        val caps = if (side <= 320) listOf(c.thumb, c.full) else listOf(c.full, c.thumb)
        for (cap in caps.distinct()) {
            val bytes = withContext(reads) { Core.read(c.ns, cap, MAX) } ?: continue
            val b = withContext(Dispatchers.Default) { decode(bytes, side) } ?: continue
            cache.put(key(c, side), b)
            return b
        }
        return null
    }

    /** Blocking, for the player's notification (off the main thread). */
    fun loadNow(c: Cover, side: Int): Bitmap? {
        cache.get(key(c, side))?.let { return it }
        for (cap in listOf(c.full, c.thumb).distinct()) {
            val bytes = Core.read(c.ns, cap, MAX) ?: continue
            val b = decode(bytes, side) ?: continue
            cache.put(key(c, side), b)
            return b
        }
        return null
    }

    fun decode(bytes: ByteArray, side: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= side) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}

fun duration(seconds: Long): String {
    val h = seconds / 3600
    val m = seconds / 60 % 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
