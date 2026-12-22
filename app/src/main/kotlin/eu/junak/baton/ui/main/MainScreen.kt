package eu.junak.baton.ui.main

import androidx.annotation.StringRes
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import dagger.hilt.android.lifecycle.HiltViewModel
import eu.junak.baton.R
import eu.junak.baton.core.model.Action
import eu.junak.baton.core.model.PlayerState
import eu.junak.baton.core.sync.ConnectionStatus
import eu.junak.baton.core.sync.SyncClient
import eu.junak.baton.feature.playback.PlaybackController
import eu.junak.baton.feature.update.UpdateState
import eu.junak.baton.feature.update.Updater
import eu.junak.baton.ui.console.ConsoleScreen
import eu.junak.baton.ui.console.ConsoleViewModel
import eu.junak.baton.ui.components.MiniPlayer
import eu.junak.baton.ui.library.LibraryScreen
import eu.junak.baton.ui.session.SessionScreen
import eu.junak.baton.ui.settings.SettingsScreen
import eu.junak.baton.ui.theme.ActiveAccent
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private enum class MainTab(@StringRes val label: Int, val icon: ImageVector) {
    CONSOLE(R.string.tab_console, Icons.Filled.PlayCircle),
    LIBRARY(R.string.tab_library, Icons.Filled.LibraryMusic),
    SESSION(R.string.tab_session, Icons.Filled.GraphicEq),
    SETTINGS(R.string.tab_settings, Icons.Filled.Settings),
}

/** App shell state: WS error frames (snackbar) + the global play/pause docked in the nav bar. */
@HiltViewModel
class MainViewModel @Inject constructor(
    private val syncClient: SyncClient,
    private val playbackController: PlaybackController,
    private val connectionCoordinator: ConnectionCoordinator,
    updater: Updater,
) : ViewModel() {
    val errors: SharedFlow<String> = syncClient.errors
    val outputFailed = playbackController.outputFailed
    fun acknowledgeFailure() = playbackController.acknowledgeFailure()

    /** The session died out from under us (expired, or revoked from another
     *  device). The screen routes to re-login — the server URL is kept, so
     *  it's one password away. */
    val sessionLost: SharedFlow<Unit> = syncClient.sessionExpired

    /** Tear down what a dead session can't drive: the speaker role (its
     *  foreground service would otherwise outlive the sign-out screen) and
     *  the now-guest socket (re-login reconnects with the fresh cookie). */
    fun onSessionLost() {
        playbackController.setEnabled(false)
        syncClient.disconnect()
    }

    data class PlayState(
        val isPlaying: Boolean = false,
        val connected: Boolean = false,
    )

    val playState: StateFlow<PlayState> =
        combine(syncClient.state, syncClient.status) { state, status ->
            PlayState(
                isPlaying = playPauseAction(state) == Action.Pause,
                connected = status == ConnectionStatus.CONNECTED,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), PlayState())

    /** Lights the Settings-tab badge while an update is available / in flight
     *  (fed by the silent launch-time check or a manual one). */
    val updateAvailable: StateFlow<Boolean> =
        updater.state
            .map {
                it is UpdateState.Available || it is UpdateState.Downloading || it is UpdateState.ReadyToInstall
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    /**
     * Toggle ambient playback. Returns false when starting it needs the operator to
     * choose an output first; when this phone is the only device, it becomes the output.
     */
    fun playPause(): Boolean {
        val state = syncClient.state.value
        val needsOutput = shouldSelectOutputBeforePlay(
            isPlaying = state?.isPlaying == true,
            hasActiveOutput = state?.activeOutputDeviceIds?.isNotEmpty() == true,
        )
        if (needsOutput && !playbackController.claimSoleOutput()) return false
        syncClient.send(playPauseAction(state))
        return true
    }

    fun setUiStarted(started: Boolean) {
        connectionCoordinator.setUiStarted(started)
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

@Composable
fun MainScreen(
    onSignedOut: () -> Unit,
    viewModel: MainViewModel = hiltViewModel(),
    consoleViewModel: ConsoleViewModel = hiltViewModel(),
) {
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    var openOutputPicker by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val playState by viewModel.playState.collectAsStateWithLifecycle()
    val outputFailed by viewModel.outputFailed.collectAsStateWithLifecycle()
    val speakerFailure = stringResource(R.string.speaker_failed)
    LaunchedEffect(outputFailed) {
        if (outputFailed) {
            snackbarHostState.showSnackbar(speakerFailure)
            viewModel.acknowledgeFailure()
        }
    }
    val updateAvailable by viewModel.updateAvailable.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val tabState = rememberSaveableStateHolder()
    val currentTrack by consoleViewModel.currentTrack.collectAsStateWithLifecycle()
    val showMiniPlayer = tabIndex != MainTab.CONSOLE.ordinal && currentTrack != null
    val scope = rememberCoroutineScope()
    val selectOutputMessage = stringResource(R.string.library_select_output)
    val showMessage: (String) -> Unit = { text ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(text)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setUiStarted(true)
                Lifecycle.Event.ON_STOP -> viewModel.setUiStarted(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            viewModel.setUiStarted(true)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setUiStarted(false)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.errors.collect { snackbarHostState.showSnackbar(it) }
    }

    LaunchedEffect(Unit) {
        viewModel.sessionLost.collect {
            viewModel.onSessionLost()
            onSignedOut() // → setup wizard, which starts at credentials (URL kept)
        }
    }

    Scaffold(
        bottomBar = {
            Column {
                if (showMiniPlayer) currentTrack?.let { track ->
                    MiniPlayer(track, consoleViewModel.coverUrl(track.id)) { tabIndex = MainTab.CONSOLE.ordinal }
                }
                DockedNavBar(
                    selectedIndex = tabIndex,
                    onSelect = { tabIndex = it },
                    isPlaying = playState.isPlaying,
                    enabled = playState.connected,
                    onPlayPause = {
                        if (!viewModel.playPause()) {
                            tabIndex = MainTab.CONSOLE.ordinal
                            openOutputPicker = true
                        }
                    },
                    settingsBadge = updateAvailable,
                    raisedPlayButton = !showMiniPlayer,
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            val selectedTab = MainTab.entries[tabIndex.coerceIn(0, MainTab.entries.lastIndex)]
            tabState.SaveableStateProvider(selectedTab.name) {
                when (selectedTab) {
                    MainTab.CONSOLE -> ConsoleScreen(
                        openDevices = openOutputPicker,
                        onOpenDevicesHandled = { openOutputPicker = false },
                        viewModel = consoleViewModel,
                    )
                    MainTab.LIBRARY -> LibraryScreen(
                        onSelectOutput = {
                            tabIndex = MainTab.CONSOLE.ordinal
                            openOutputPicker = true
                            showMessage(selectOutputMessage)
                        },
                        onMessage = showMessage,
                    )
                    MainTab.SESSION -> SessionScreen()
                    MainTab.SETTINGS -> SettingsScreen(onSignedOut = onSignedOut)
                }
            }
        }
    }
}

/** Pausing never needs an output; starting playback does. */
internal fun shouldSelectOutputBeforePlay(isPlaying: Boolean, hasActiveOutput: Boolean): Boolean =
    !isPlaying && !hasActiveOutput

/** Pause/Resume act on ambient only, so the dock follows ambient even while an
 *  interrupt plays over it (as in the web app). */
internal fun playPauseAction(state: PlayerState?): Action =
    if (state?.isPlaying == true) Action.Pause else Action.Resume

/**
 * Bottom nav with a center gap; the global play/pause rests in that gap, straddling the tab row
 * (its bottom inside the bar, its top poking up toward the Console's transport controls).
 */
@Composable
private fun DockedNavBar(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    isPlaying: Boolean,
    enabled: Boolean,
    onPlayPause: () -> Unit,
    settingsBadge: Boolean,
    raisedPlayButton: Boolean,
) {
    Box(Modifier.fillMaxWidth()) {
        Surface(tonalElevation = 3.dp, shadowElevation = 8.dp, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .height(if (raisedPlayButton) 56.dp else 64.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NavItem(MainTab.CONSOLE, selectedIndex == 0) { onSelect(0) }
                NavItem(MainTab.LIBRARY, selectedIndex == 1) { onSelect(1) }
                Spacer(Modifier.width(72.dp)) // gap the play button rests in
                NavItem(MainTab.SESSION, selectedIndex == 2) { onSelect(2) }
                NavItem(MainTab.SETTINGS, selectedIndex == 3, badge = settingsBadge) { onSelect(3) }
            }
        }
        FilledIconButton(
            onClick = onPlayPause,
            enabled = enabled,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset(y = if (raisedPlayButton) -32.dp else 0.dp)
                .size(64.dp),
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = stringResource(
                    if (isPlaying) R.string.action_pause else R.string.action_play,
                ),
                modifier = Modifier.size(32.dp),
            )
        }
    }
}

@Composable
private fun RowScope.NavItem(
    tab: MainTab,
    selected: Boolean,
    badge: Boolean = false,
    onClick: () -> Unit,
) {
    val color = if (selected) ActiveAccent else MaterialTheme.colorScheme.onSurfaceVariant
    val label = stringResource(tab.label)
    val badgeDescription = if (badge) stringResource(R.string.update_available_badge) else null
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .selectable(selected = selected, onClick = onClick, role = Role.Tab)
            .semantics(mergeDescendants = true) {
                badgeDescription?.let { stateDescription = it }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        BadgedBox(badge = { if (badge) Badge() }) {
            Icon(tab.icon, contentDescription = null, tint = color)
        }
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}
