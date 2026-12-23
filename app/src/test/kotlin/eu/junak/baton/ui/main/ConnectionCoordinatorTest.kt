package eu.junak.baton.ui.main

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionCoordinatorTest {
    @Test
    fun `sync sleeps only when both UI and speaker are inactive`() {
        assertFalse(shouldKeepSyncConnected(uiStarted = false, speakerEnabled = false, signInNeeded = false))
        assertTrue(shouldKeepSyncConnected(uiStarted = true, speakerEnabled = false, signInNeeded = false))
        assertTrue(shouldKeepSyncConnected(uiStarted = false, speakerEnabled = true, signInNeeded = false))
        assertTrue(shouldKeepSyncConnected(uiStarted = true, speakerEnabled = true, signInNeeded = false))
    }

    @Test
    fun `sync stays down until the next sign-in`() {
        assertFalse(shouldKeepSyncConnected(uiStarted = true, speakerEnabled = true, signInNeeded = true))
    }
}
