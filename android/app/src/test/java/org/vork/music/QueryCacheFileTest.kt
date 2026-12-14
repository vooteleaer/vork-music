package org.vork.music

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class QueryCacheFileTest {
    /** I4: the old app's file held whole libraries; it goes, and a new name is used. */
    @Test
    fun old_whole_library_cache_is_deleted_and_not_reused() {
        val dir = Files.createTempDirectory("qc").toFile()
        val old = File(dir, "queries.bin").apply { writeText("whole libraries") }
        val f = queryCacheFile(dir)
        assertFalse("the old file is deleted", old.exists())
        assertNotEquals("queries.bin", f.name)
        assertEquals(dir, f.parentFile)
        dir.deleteRecursively()
    }
}
