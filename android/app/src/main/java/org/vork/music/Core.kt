package org.vork.music

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The music core (Rust, `android/jni`). Every call blocks: call it off the
 * main thread. Answers are JSON; errors are a string, "" when fine.
 */
object Core {
    init {
        System.loadLibrary("vork_music")
    }

    /** `vork`: the class whose static `connect()` gives connections. */
    external fun init(vork: Class<*>)
    /** Keeps the query cache in [path] across starts (ADR-0040). */
    external fun keepQueryCache(path: String)
    /** The libraries this app may use: `[{name, writable}]`, or `{"error"}`. */
    external fun libraries(): String
    /** The albums of library `ns`, each with its tracks and cover, or `{"error"}`. */
    external fun albums(ns: String): String
    /** Opens a row view on `libraries` (a JSON array) and reads rows `pos..pos+len`: `{view, version, total, start, rows}` or `{error}` (ADR-0041). Spec: [Spec]. */
    external fun viewOpen(libraries: String, spec: String, pos: Long, len: Long): String
    external fun viewRead(view: Long, pos: Long, len: Long): String
    /** Waits up to `timeoutMs` for the view to pass `version`: `{version, total, ops}`, `{reset}` or `{error}`. */
    external fun viewWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String
    external fun viewClose(view: Long)
    /** As [viewOpen], for a group view ([GroupSpec]): `{view, version, total, start, groups}`. */
    external fun groupOpen(libraries: String, spec: String, pos: Long, len: Long): String
    external fun groupRead(view: Long, pos: Long, len: Long): String
    external fun groupWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String
    external fun groupClose(view: Long)
    /** The album whose tracks carry `audio.albumkey` [key] in `libraries` (a JSON array), as [albums] gives one plus `group`; `null` when there is none. */
    external fun album(libraries: String, key: String): String
    /** The best cover image in [folder] of library [ns] (`names` a JSON array, best first): `{ns, thumb, full}` or `null`. */
    external fun folderCover(ns: String, folder: String, names: String): String
    /** Bytes `offset..offset+len` of `cap` (fewer at its end), or null if not had within `waitMs`. */
    external fun readRange(ns: String, cap: String, offset: Long, len: Long, waitMs: Long): ByteArray?
    /** Block `cap` of a record in `ns` if at most `max` bytes, else null. */
    external fun read(ns: String, cap: String, max: Long): ByteArray?
    external fun setFavorite(ns: String, id: String, on: Boolean): String
    /** `{library: change count}`. */
    external fun changeCounts(libraries: String): String
    /** Waits (at most `timeoutMs`) until a library in `known` changes: `{changed, known}`. */
    external fun waitChange(known: String, timeoutMs: Long): String
    /** Where the core writes its own panics (a folder, and the header each report starts with). */
    external fun crashDir(dir: String, header: String)
    /** A crash or trouble report to vØrk storage (`kind`, from `source`): true once it took it. */
    external fun crashReport(kind: String, source: String, text: String): Boolean
}

suspend fun <T> core(work: () -> T): T = withContext(Dispatchers.IO) { work() }
