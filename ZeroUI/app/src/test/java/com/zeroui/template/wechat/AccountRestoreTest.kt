package com.zeroui.template.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountRestoreTest {
    @Test
    fun mapsKnownArchiveEntries() {
        assertEquals("plain.db", entryTarget("database/plain.db"))
        assertEquals("raw/EnMicroMsg.db", entryTarget("database/raw/EnMicroMsg.db"))
        assertEquals("raw/EnMicroMsg.db-wal", entryTarget("database/raw/EnMicroMsg.db-wal"))
        assertEquals("media/image2/ab/cd/th_1", entryTarget("resources/image2/ab/cd/th_1"))
    }

    @Test
    fun rejectsTraversalAndUnknownEntries() {
        assertNull(entryTarget("resources/../../evil"))
        assertNull(entryTarget("resources//abs"))
        assertNull(entryTarget("resources/a\\b"))
        assertNull(entryTarget("resources/C:evil"))
        assertNull(entryTarget("database/raw/sub/EnMicroMsg.db"))
        assertNull(entryTarget("database/raw/notes.txt"))
        assertNull(entryTarget("KeyInfo.bin"))
        assertNull(entryTarget("shared_prefs/auth.xml"))
        assertNull(entryTarget("meta.json"))
        assertNull(entryTarget("resources/"))
        assertNull(entryTarget("/etc/passwd"))
    }
}
