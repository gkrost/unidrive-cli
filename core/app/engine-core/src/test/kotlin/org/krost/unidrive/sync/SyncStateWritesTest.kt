package org.krost.unidrive.sync

import org.krost.unidrive.testing.TestScratch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncStateWritesTest {
    private lateinit var db: StateDatabase

    @BeforeTest
    fun setUp() {
        db = StateDatabase(TestScratch.directory("sync-state-writes").resolve("state.db"))
        db.initialize()
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    @Test
    fun `an unchanged sync state value is not rewritten`() {
        assertTrue(db.setSyncStateIfChanged("k", "0"), "the first write lands")
        assertFalse(db.setSyncStateIfChanged("k", "0"), "the same value again is no write")
        assertEquals("0", db.getSyncState("k"))
    }

    @Test
    fun `a changed sync state value is written`() {
        db.setSyncStateIfChanged("k", "0")

        assertTrue(db.setSyncStateIfChanged("k", "1"))
        assertEquals("1", db.getSyncState("k"))
        assertTrue(db.setSyncStateIfChanged("k", "0"), "back to the first value is a change too")
        assertEquals("0", db.getSyncState("k"))
    }
}
