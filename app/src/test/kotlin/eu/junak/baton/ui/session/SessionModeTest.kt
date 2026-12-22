package eu.junak.baton.ui.session

import eu.junak.baton.core.network.api.ModeDetail
import eu.junak.baton.core.network.api.ModeSummary
import eu.junak.baton.core.network.api.ModeUpdate
import eu.junak.baton.core.network.api.ModesApi
import eu.junak.baton.core.network.api.PlaylistMeta
import eu.junak.baton.core.network.api.PlaylistsApi
import eu.junak.baton.core.network.api.PresetManifest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionModeTest {
    @Test
    fun slowModeIsCancelledAndPartialFailuresRetryOnRefreshAndReconnect() = runTest {
        var cancelled = false
        var attempts = 0
        val modes = object : ModesApi {
            override suspend fun list() = listOf(ModeSummary("new", "New"))
            override suspend fun detail(id: String): ModeDetail {
                if (id == "old") {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                }
                return ModeDetail(id, "New")
            }
            override suspend fun presets(id: String): List<PresetManifest> {
                if (id == "new" && ++attempts == 1) error("offline")
                return emptyList()
            }
            override suspend fun update(id: String, update: ModeUpdate) = error("no writes")
        }
        val playlists = object : PlaylistsApi {
            override suspend fun list(modeId: String) =
                listOf(PlaylistMeta(2, "Intro", modeId), PlaylistMeta(6, "Intro", modeId))
        }
        val requests = MutableStateFlow<ModeRequest?>(ModeRequest("old", 0, 1, 0))
        val seen = mutableListOf<ModeData>()
        backgroundScope.launch { loadSessionModes(requests, modes, playlists) { seen.add(it) } }
        runCurrent()
        requests.value = ModeRequest("new", 0, 1, 0)
        runCurrent()
        assertTrue(cancelled)
        assertTrue(seen.last().failed)
        assertEquals("new", seen.last().detail?.id)
        assertEquals(2, playlistIdsByName(seen.last().playlists)["Intro"])
        requests.value = ModeRequest("new", 0, 1, 1)
        runCurrent()
        assertFalse(seen.last().failed)
        requests.value = ModeRequest("new", 1, 1, 1)
        runCurrent()
        requests.value = ModeRequest("new", 1, 2, 1)
        runCurrent()
        assertEquals(4, attempts)
        assertTrue(seen.none { it.detail?.id == "old" })
    }
}
