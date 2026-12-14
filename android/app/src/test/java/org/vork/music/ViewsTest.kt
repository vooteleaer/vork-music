package org.vork.music

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun rowJson(id: String) = JSONObject().put("library", "lib").put("id", id).put("key", "").put("attrs", JSONObject().put("file.title", id)).put("blocks", JSONArray())

private fun groupJson(value: String, count: Int) = JSONObject().put("value", value).put("count", count).put("first", rowJson("first-$value"))

/** A row view and a group view in memory: rows "p0".."pN-1", counting the calls they get. */
private class FakeApi(n: Int) : ViewApi {
    val rows = MutableList(n) { "p$it" }
    var nextView = 1L
    var version = 1L
    val opens = ArrayList<Long>()
    val reads = ArrayList<Long>()
    /** What changed from version v to v+1, by v. */
    val history = HashMap<Long, JSONObject>()
    /** The next read answers "no such view". */
    var forgetOnRead = false

    /** The daemon's rows change: a remove at [pos], now version+1. */
    fun remove(pos: Int) {
        rows.removeAt(pos)
        history[version] = JSONObject().put("op", "remove").put("pos", pos).put("row", JSONObject.NULL)
        version++
    }

    /** Answers queued for the next waits. */
    val waits = ArrayDeque<String>()
    /** The window length each wait asked for. */
    val waitLens = ArrayList<Long>()

    /** The daemon's rows change: [id] inserted at [pos], now version+1. */
    fun insert(pos: Int, id: String) {
        rows.add(pos, id)
        history[version] = JSONObject().put("op", "insert").put("pos", pos).put("row", JSONObject.NULL)
        version++
    }

    private fun page(view: Long, pos: Long, len: Long): String {
        val a = JSONArray()
        for (i in pos.toInt() until minOf(rows.size, (pos + len).toInt())) a.put(rowJson(rows[i]))
        return JSONObject().put("view", view).put("version", version).put("total", rows.size).put("start", pos).put("rows", a).toString()
    }

    override fun viewOpen(libraries: String, spec: String, pos: Long, len: Long): String {
        val v = nextView++
        opens.add(v)
        return page(v, pos, len)
    }

    override fun viewRead(view: Long, pos: Long, len: Long): String {
        if (forgetOnRead) {
            forgetOnRead = false
            return """{"error":"no such view"}"""
        }
        reads.add(pos)
        return page(view, pos, len)
    }

    override fun viewWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String =
        waits.removeFirstOrNull().also { waitLens.add(len) } ?: run {
            val ops = JSONArray()
            for (v in version until this.version) ops.put(history.getValue(v))
            JSONObject().put("version", this.version).put("total", rows.size).put("ops", ops).toString()
        }

    override fun viewClose(view: Long) {}

    // Groups: "g0".."gN-1", counts 1.
    val groups = MutableList(0) { "" }
    var groupVersion = 1L
    var groupOpens = 0
    val groupReads = ArrayList<Long>()
    val groupWaits = ArrayDeque<String>()

    private fun groupPage(view: Long, pos: Long, len: Long): String {
        val a = JSONArray()
        for (i in pos.toInt() until minOf(groups.size, (pos + len).toInt())) a.put(groupJson(groups[i], 1))
        return JSONObject().put("view", view).put("version", groupVersion).put("total", groups.size).put("start", pos).put("groups", a).toString()
    }

    override fun groupOpen(libraries: String, spec: String, pos: Long, len: Long): String {
        groupOpens++
        return groupPage(7, pos, len)
    }

    override fun groupRead(view: Long, pos: Long, len: Long): String {
        groupReads.add(pos)
        return groupPage(view, pos, len)
    }

    override fun groupWait(view: Long, version: Long, pos: Long, len: Long, timeoutMs: Long): String =
        groupWaits.removeFirstOrNull() ?: JSONObject().put("version", groupVersion).put("total", groups.size).put("ops", JSONArray()).toString()

    override fun groupClose(view: Long) {}
}

class ViewsTest {
    private fun source(api: FakeApi, pageSize: Int = 200, keep: Int = 8) =
        RowSource(listOf("lib"), Spec.songs(""), api, pageSize, keep, Dispatchers.Unconfined)

    @Test
    fun pages_load_on_demand() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        assertEquals(1000, s.total)
        assertNull(s.get(450))
        s.ensure(450)
        assertEquals("p450", s.get(450)?.id)
        // Page 2 and its neighbours, no further.
        assertTrue(api.reads.toString(), api.reads.all { it in listOf(200L, 400L, 600L) })
        assertTrue(api.reads.contains(400L))
    }

    /** I3: "Shuffle all" draws from the whole view, a few small windows, not the pages held. */
    @Test
    fun sample_draws_from_the_whole_view_in_small_windows() = runBlocking {
        val api = FakeApi(5000)
        val s = source(api)
        s.open()
        s.ensure(0)
        val readsBefore = api.reads.size
        val rows = s.sample(200, window = 20, random = kotlin.random.Random(7))
        assertEquals(200, rows.size)
        assertEquals("no row twice", 200, rows.map { it.id }.toSet().size)
        assertTrue("beyond the pages held", rows.any { it.id.removePrefix("p").toInt() >= 1000 })
        assertTrue("a few windows, not the library", api.reads.size - readsBefore <= 12)
        // The held window is left as it was.
        assertEquals("p0", s.get(0)?.id)
        assertEquals(2, s.heldPages())
        // A small view gives what it has.
        val small = source(FakeApi(30))
        small.open()
        assertEquals(30, small.sample(200, window = 20).size)
    }

    @Test
    fun rows_carry_their_attributes() = runBlocking {
        val api = FakeApi(3)
        val s = source(api)
        s.open()
        s.ensure(0)
        val r = s.get(1)!!
        assertEquals("lib", r.library)
        assertEquals("p1", r.attrs.getString("file.title"))
    }

    @Test
    fun keeps_at_most_keepPages_pages() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api, pageSize = 10, keep = 8)
        s.open()
        for (pos in listOf(5, 905, 105, 805, 205, 705, 305, 605, 405, 505, 55, 855, 155, 755, 255, 655, 355, 555, 455, 955)) {
            s.ensure(pos)
            assertTrue(s.heldPages() <= 8)
        }
        assertEquals("p955", s.get(955)?.id)
        assertNull(s.get(5))
    }

    @Test
    fun applies_ops_and_keeps_window() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        s.ensure(450)
        val before449 = s.get(449)!!.id
        val ops = JSONArray()
            .put(JSONObject().put("op", "insert").put("pos", 0).put("row", rowJson("X")))
            .put(JSONObject().put("op", "remove").put("pos", 451))
        // The daemon's rows change the same way (re-reads see them).
        api.rows.add(0, "X")
        api.rows.removeAt(451)
        api.version = 2
        api.waits.add(JSONObject().put("version", 2).put("total", 1000).put("ops", ops).toString())
        s.waitAndApply(100)
        assertEquals("X", s.get(0)?.id)
        assertEquals(before449, s.get(450)?.id)
        assertEquals(1000, s.total)
    }

    @Test
    fun reopens_after_no_such_view() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        s.ensure(450)
        api.waits.add("""{"error":"no such view"}""")
        val opensBefore = api.opens.size
        s.waitAndApply(100)
        assertEquals(opensBefore + 1, api.opens.size)
        assertNotNull(s.get(450))
        assertEquals("p450", s.get(450)?.id)
    }

    /** A page read at a newer version than the rows held: ops must not apply twice. */
    @Test
    fun page_read_at_newer_version_is_not_shifted_twice() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        s.ensure(450)
        api.remove(0)
        // Scrolling on reads page 4 at the new version, while 1..3 are at the old one.
        s.ensure(650)
        s.waitAndApply(100)
        s.ensure(650)
        for (pos in 400 until 999) assertEquals("position $pos", api.rows[pos], s.get(pos)?.id)
    }

    @Test
    fun read_after_no_such_view_reopens_and_retries() = runBlocking {
        val api = FakeApi(1000)
        val s = source(api)
        s.open()
        api.forgetOnRead = true
        val opens = api.opens.size
        s.ensure(450)
        assertEquals(opens + 1, api.opens.size)
        assertEquals("p450", s.get(450)?.id)
    }

    @Test
    fun released_source_never_opens_again() = runBlocking {
        val api = FakeApi(10)
        val s = source(api)
        s.open()
        s.ensure(0)
        s.release()
        api.waits.add("""{"error":"no such view"}""")
        s.waitAndApply(10)
        s.ensure(0)
        assertEquals(1, api.opens.size)
        assertTrue(s.closed)
        assertNull(s.get(0))
    }

    @Test
    fun index_of_finds_a_row_after_inserts_above_it() = runBlocking {
        val api = FakeApi(50)
        val s = source(api, pageSize = 20)
        s.open()
        s.ensure(0)
        assertEquals(10, s.indexOf("lib", "p10", 10))
        api.insert(0, "new1")
        api.insert(0, "new2")
        s.waitAndApply(10)
        assertEquals(12, s.indexOf("lib", "p10", 10))
        assertNull(s.indexOf("lib", "p49", 10))
    }

    @Test
    fun count_views_wait_for_no_rows() = runBlocking {
        val api = FakeApi(30)
        val count = RowSource(listOf("lib"), Spec.library(), api, 200, 8, Dispatchers.Unconfined)
        count.open()
        count.waitAndApply(10)
        val songs = source(api)
        songs.open()
        songs.ensure(0)
        songs.waitAndApply(10)
        assertEquals(listOf(0L, 600L), api.waitLens)
        assertEquals(30, count.total)
    }

    /** An open album's count view and the unsorted counts ask for no rows; the album's version moves on a change to any of its tracks. */
    @Test
    fun album_and_kinded_counts_wait_for_no_rows() = runBlocking {
        val api = FakeApi(12)
        val album = RowSource(listOf("lib"), Spec.album("k"), api, 200, 8, Dispatchers.Unconfined)
        val kinded = RowSource(listOf("lib"), Spec.kinded(), api, 200, 8, Dispatchers.Unconfined)
        album.open()
        kinded.open()
        val before = album.version
        // A star on a track: an update op, no rows asked.
        api.history[api.version] = JSONObject().put("op", "update").put("pos", 3).put("row", JSONObject.NULL)
        api.version++
        album.waitAndApply(10)
        kinded.waitAndApply(10)
        assertEquals(listOf(0L, 0L), api.waitLens)
        assertTrue(album.version > before)
    }

    @Test
    fun specs_are_the_json_the_core_takes() {
        assertEquals("""{"songs":"love"}""", Spec.songs("love").toString())
        Spec.songs("", starred = true).let { assertEquals("", it.getString("songs")); assertTrue(it.getBoolean("starred")) }
        assertEquals("""{"files":true}""", Spec.files().toString())
        assertEquals("""{"kinded":true}""", Spec.kinded().toString())
        assertEquals("""{"album":"k"}""", Spec.album("k").toString())
        assertEquals("""{"library":true}""", Spec.library().toString())
        assertEquals("""{"albums":"x"}""", GroupSpec.albums("x").toString())
        assertEquals("""{"artists":""}""", GroupSpec.artists("").toString())
        assertEquals("""{"artistAlbums":"queen"}""", GroupSpec.artistAlbums("queen").toString())
    }

    private fun groupSource(api: FakeApi) = GroupSource(listOf("lib"), GroupSpec.albums(""), api, Dispatchers.Unconfined)

    @Test
    fun groups_are_read_whole() = runBlocking {
        val api = FakeApi(0)
        api.groups.addAll((0 until 1200).map { "g$it" })
        val s = groupSource(api)
        s.open()
        assertEquals(1200, s.groups.size)
        assertEquals("g1199", s.groups.last().value)
        assertEquals("first-g5", s.groups[5].first.id)
        assertEquals(listOf(500L, 1000L), api.groupReads)
    }

    @Test
    fun group_ops_upsert_and_remove() = runBlocking {
        val api = FakeApi(0)
        api.groups.addAll(listOf("a", "b", "c"))
        val s = groupSource(api)
        s.open()
        val ops = JSONArray()
            .put(JSONObject().put("op", "upsert").put("pos", 1).put("group", groupJson("b", 4)))
            .put(JSONObject().put("op", "upsert").put("pos", 0).put("group", groupJson("z", 1)))
            .put(JSONObject().put("op", "remove").put("pos", 3))
        api.groupWaits.add(JSONObject().put("version", 2).put("total", 3).put("ops", ops).toString())
        s.waitAndApply(10)
        // z inserted at 0 after b was replaced at 1 ("b" at 1 matched); a, z shift: [z, a, b(4)]; c removed.
        assertEquals(listOf("z", "a", "b"), s.groups.map { it.value })
        assertEquals(4, s.groups[2].count)
    }

    @Test
    fun groups_up_to_the_limit_are_read_whole() = runBlocking {
        val api = FakeApi(0)
        api.groups.addAll((0 until 2000).map { "g$it" })
        val s = groupSource(api)
        s.open()
        assertEquals(2000, s.total)
        assertEquals("g1999", s.get(1999)?.value)
        assertEquals(2000, s.groups.size)
    }

    /** Over 2000 groups (a friend's huge library): only the pages around the screen are read, as rows are. */
    @Test
    fun many_groups_are_windowed() = runBlocking {
        val api = FakeApi(0)
        api.groups.addAll((0 until 10_000).map { "g$it" })
        val s = groupSource(api)
        s.open()
        assertEquals(10_000, s.total)
        assertEquals("g0", s.get(0)?.value)
        assertNull(s.get(5000))
        assertTrue(api.groupReads.toString(), api.groupReads.isEmpty())
        s.ensure(5000)
        assertEquals("g5000", s.get(5000)?.value)
        // The page of 5000 and its neighbours (pages of 500), nothing else.
        assertTrue(api.groupReads.toString(), api.groupReads.all { it in listOf(4500L, 5000L, 5500L) })
        assertTrue(s.heldPages() <= 4)
        // An upsert at a held position that is the same group replaces it; a remove above shifts the window.
        val ops = JSONArray()
            .put(JSONObject().put("op", "upsert").put("pos", 5000).put("group", groupJson("g5000", 9)))
            .put(JSONObject().put("op", "remove").put("pos", 100))
        api.groups.removeAt(100)
        api.groupVersion = 2
        api.groupWaits.add(JSONObject().put("version", 2).put("total", api.groups.size).put("ops", ops).toString())
        s.waitAndApply(10)
        assertEquals(9_999, s.total)
        assertEquals("g5000", s.get(4999)?.value)
        assertEquals(9, s.get(4999)?.count)
        assertEquals("g5001", s.get(5000)?.value)
    }

    /** An upsert where no group is held can't be told from an insert: the window is read again. */
    @Test
    fun unknown_upsert_above_the_window_reads_it_again() = runBlocking {
        val api = FakeApi(0)
        api.groups.addAll((0 until 10_000).map { "g$it" })
        val s = groupSource(api)
        s.open()
        s.ensure(5000)
        // Page 0 (the first read) and pages 9-11 are held; 1000 is in neither.
        api.groups.add(1000, "new")
        api.groupVersion = 2
        val reads = api.groupReads.size
        val ops = JSONArray().put(JSONObject().put("op", "upsert").put("pos", 1000).put("group", groupJson("new", 1)))
        api.groupWaits.add(JSONObject().put("version", 2).put("total", api.groups.size).put("ops", ops).toString())
        s.waitAndApply(10)
        assertEquals(10_001, s.total)
        assertTrue(api.groupReads.size > reads)
        for (pos in 4600 until 5400) assertEquals("position $pos", api.groups[pos], s.get(pos)?.value)
    }

    @Test
    fun find_names_a_held_group() = runBlocking {
        val api = FakeApi(0)
        api.groups.addAll(listOf("a", "b"))
        val s = groupSource(api)
        s.open()
        assertEquals("b", s.find("b")?.value)
        assertNull(s.find("z"))
    }

    @Test
    fun group_reopens_after_no_such_view() = runBlocking {
        val api = FakeApi(0)
        api.groups.addAll(listOf("a", "b"))
        val s = groupSource(api)
        s.open()
        api.groupWaits.add("""{"error":"no such view"}""")
        s.waitAndApply(10)
        assertEquals(2, api.groupOpens)
        assertEquals(2, s.groups.size)
    }
}
