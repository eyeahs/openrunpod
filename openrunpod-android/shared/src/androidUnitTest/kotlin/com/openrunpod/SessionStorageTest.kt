package com.openrunpod

import com.openrunpod.data.SessionRecorder
import com.openrunpod.data.SessionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionStorageTest {
    @Test
    fun recordingsStartedInTheSameSecondKeepSeparateFiles() {
        val root = Files.createTempDirectory("orp_sessions").toFile()
        try {
            val store = SessionStore(root)
            val id = "20261120_100000"
            val first = store.newSessionDir(id)
            SessionRecorder(first, emptyMap()).use { it.writeRaw(42, ShortArray(6), 0) }
            File(first, "labels.txt").writeText("first session label\n")

            val second = store.newSessionDir(id)
            SessionRecorder(second, emptyMap()).use { it.writeRaw(43, ShortArray(6), 0) }

            assertEquals(id, first.name)
            assertNotEquals(first, second)
            assertEquals("42,0,0,0,0,0,0", File(first, "raw.csv").readLines().last())
            assertEquals("43,0,0,0,0,0,0", File(second, "raw.csv").readLines().last())
            assertEquals("first session label\n", File(first, "labels.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
