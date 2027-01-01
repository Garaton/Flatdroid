package com.garathon.flatdroid

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import com.garathon.flatdroid.alpine.programs.AlpineChanges
import com.garathon.flatdroid.alpine.AlpineEnvironment
import com.garathon.flatdroid.alpine.GuestFiles
import com.garathon.flatdroid.audio.MicStreamer
import com.garathon.flatdroid.camera.AndroidCameras
import com.garathon.flatdroid.storage.AppData
import com.garathon.flatdroid.flatpak.AppDetails
import com.garathon.flatdroid.flatpak.FlatpakInstallation
import com.garathon.flatdroid.flatpak.tasks.Failure
import com.garathon.flatdroid.flatpak.tasks.Failures
import com.garathon.flatdroid.flatpak.tasks.FlatpakTask
import com.garathon.flatdroid.flatpak.tasks.FlatpakTaskService
import com.garathon.flatdroid.flatpak.tasks.FlatpakTasks
import com.garathon.flatdroid.flatpak.InstalledApp
import com.garathon.flatdroid.flatpak.InstalledApps
import com.garathon.flatdroid.flatpak.WebEngine
import com.garathon.flatdroid.session.SessionController
import com.garathon.flatdroid.shortcuts.ShortcutActivity
import com.garathon.flatdroid.shortcuts.QuietLaunch
import com.garathon.flatdroid.shortcuts.ShortcutLaunch
import com.garathon.flatdroid.shortcuts.Shortcuts
import com.garathon.flatdroid.ui.home.HomeViewModel
import com.garathon.flatdroid.ui.storage.StorageFlows
import com.garathon.flatdroid.viewer.ViewerActivity
import com.garathon.flatdroid.session.Sensor
import com.garathon.flatdroid.session.AlpineShell
import com.garathon.flatdroid.session.AlpineShellUser
import com.garathon.flatdroid.session.SessionService
import com.garathon.flatdroid.session.SessionState
import com.garathon.flatdroid.session.ExternalViewer
import com.garathon.flatdroid.settings.AppTime
import com.garathon.flatdroid.settings.MeteredWait
import com.garathon.flatdroid.settings.MobileData
import com.garathon.flatdroid.settings.MobileDataConsent
import com.garathon.flatdroid.settings.mobileDataPolicy
import com.garathon.flatdroid.settings.UserSettings
import com.garathon.flatdroid.storage.tasks.ImportTarget
import com.garathon.flatdroid.storage.sizes.SavedSizes
import com.garathon.flatdroid.storage.tasks.StorageTasks
import com.garathon.flatdroid.setup.PackageGroup
import com.garathon.flatdroid.setup.ResetMode
import com.garathon.flatdroid.setup.SetupController
import com.garathon.flatdroid.setup.SetupService
import com.garathon.flatdroid.setup.SetupStep
import com.garathon.flatdroid.ui.setup.CommandState
import com.garathon.flatdroid.ui.dialogs.ElectronDialog
import com.garathon.flatdroid.ui.dialogs.ExtraDataRestoredDialog
import com.garathon.flatdroid.ui.dialogs.FilesChangedDialog
import com.garathon.flatdroid.ui.dialogs.ReinstallFailedDialog
import com.garathon.flatdroid.flatpak.integrity.PendingPackage
import com.garathon.flatdroid.flatpak.integrity.PendingReinstall
import com.garathon.flatdroid.flatpak.integrity.ChangedPackage
import com.garathon.flatdroid.flatpak.integrity.IntegrityGuard
import com.garathon.flatdroid.ui.dialogs.PackagesDialog
import com.garathon.flatdroid.ui.home.HomeScreen
import com.garathon.flatdroid.ui.home.LaunchCover
import com.garathon.flatdroid.ui.home.PreloadNewIcons
import com.garathon.flatdroid.ui.home.InstallLinkDialog
import com.garathon.flatdroid.ui.home.StatusBar
import com.garathon.flatdroid.ui.browse.BrowseAppPager
import com.garathon.flatdroid.ui.browse.BrowseAppScreen
import com.garathon.flatdroid.ui.browse.OpenState
import com.garathon.flatdroid.ui.browse.rememberBrowseOrder
import com.garathon.flatdroid.ui.browse.BrowseScreen
import com.garathon.flatdroid.ui.browse.InstallState
import com.garathon.flatdroid.ui.browse.rememberBrowseListState
import com.garathon.flatdroid.flatpak.catalog.Catalog
import com.garathon.flatdroid.flatpak.catalog.CatalogImages
import com.garathon.flatdroid.flatpak.catalog.CatalogState
import com.garathon.flatdroid.ui.home.forgetIcons
import com.garathon.flatdroid.util.image.IsolatedImages
import com.garathon.flatdroid.util.DoneNotice
import com.garathon.flatdroid.ui.home.rememberHomeListState
import com.garathon.flatdroid.ui.dialogs.AlpineChangedDialog
import com.garathon.flatdroid.ui.dialogs.AlpineInstallDialog
import com.garathon.flatdroid.ui.dialogs.InstallDialog
import com.garathon.flatdroid.ui.dialogs.LogDialog
import com.garathon.flatdroid.ui.dialogs.UseLaunchDialog
import com.garathon.flatdroid.ui.dialogs.MeteredPauseDialog
import com.garathon.flatdroid.ui.dialogs.MobileDataDialog
import com.garathon.flatdroid.ui.setup.ResetScreen
import com.garathon.flatdroid.ui.setup.SetupSettingsScreen
import com.garathon.flatdroid.ui.setup.SetupScreen
import com.garathon.flatdroid.ui.common.followHideScreen
import com.garathon.flatdroid.ui.settings.AppPage
import com.garathon.flatdroid.ui.settings.app.AppSettingsEnv
import com.garathon.flatdroid.ui.settings.app.AppSettingsScreen
import com.garathon.flatdroid.ui.settings.GlobalPage
import com.garathon.flatdroid.ui.settings.global.GlobalSettingsEnv
import com.garathon.flatdroid.ui.settings.global.GlobalSettingsScreen
import com.garathon.flatdroid.ui.settings.global.GlobalStorageActions
import com.garathon.flatdroid.ui.settings.SettingsDraftModel
import com.garathon.flatdroid.ui.theme.FlatdroidTheme
import com.garathon.flatdroid.ui.home.LaunchQuestions
import com.garathon.flatdroid.ui.home.PendingLaunch
import com.garathon.flatdroid.ui.settings.PermissionAnswer
import com.garathon.flatdroid.ui.settings.PermissionAsk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import com.garathon.flatdroid.ui.theme.LocalReduceMotion
import com.garathon.flatdroid.ui.theme.instantChange

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val home: HomeViewModel by viewModels()
    private val drafts: SettingsDraftModel by viewModels()

    // What waits for an answer (a launch, the questions, Android's permission in flight) is kept in
    // the view models: a rotation rebuilds this window, and the answer comes to the new one.

    /** Android's answer to the microphone or camera permission request in flight: the page that asked applies it. */
    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val ask = drafts.asking
            drafts.asking = null
            if (ask != null) drafts.permissionAnswer = PermissionAnswer(ask, granted)
        }

    /**
     * Setup and launches go ahead whatever the answer; without the permission their notification
     * is just hidden. Nothing happens for an answer nothing waits for.
     */
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val appId = home.pendingLaunch
            home.pendingLaunch = null
            val setup = home.pendingSetup
            home.pendingSetup = false
            if (appId != null) continueLaunch(PendingLaunch(appId, prepareElectron = false)) else if (setup) SetupService.start(this)
        }

    /** Android's answer to the microphone or camera permission an Allow before a launch asked for: the launch goes on either way. */
    private val launchPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val questions = home.launchPermission ?: return@registerForActivityResult
            home.launchPermission = null
            if (!granted) Toast.makeText(this, refusedText(questions.asking), Toast.LENGTH_LONG).show()
            answered(questions, granted)
        }

    private val storage = StorageFlows(this, { home }, { viewModel })

    /** Whether the launcher takes home-screen shortcuts (asked once per window). */
    private val shortcutsSupported by lazy { Shortcuts.supported(this) }

    /** Asks the launcher to add [app]'s shortcut; it confirms with the user. */
    private fun addShortcut(app: InstalledApp) {
        lifecycleScope.launch {
            val added = withContext(Dispatchers.IO) { Shortcuts.pin(this@MainActivity, app) }
            if (!added) Toast.makeText(this@MainActivity, R.string.shortcut_failed, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * An app a Flathub link named ([LinkActivity]): its confirmation opens in the window. An app a
     * home-screen shortcut started ([ShortcutActivity]): it starts once the window is up. Not when
     * the window is reopened from Recents, which hands back the intent that first started it.
     */
    private fun handleLink(intent: Intent?) {
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        intent.getStringExtra(EXTRA_LAUNCH)?.let { token ->
            intent.removeExtra(EXTRA_LAUNCH)
            val id = takeLaunch(token) ?: return@let
            // Only once set up: a launch held until setup ends would start unasked.
            if (InstalledApps.isValidId(id) && SetupController.state.value.isComplete) home.requestShortcutLaunch(id)
        }
        val id = intent.getStringExtra(EXTRA_INSTALL)?.takeIf(InstalledApps::isFlatpakId) ?: return
        intent.removeExtra(EXTRA_INSTALL)
        home.requestInstall(id)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLink(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Flatdroid's icon, on a task that is open already but was started some other way (from a
        // notification, say): Android adds a second window on top. Close it, so the task shows what
        // was open (the viewer of a running app) as the icon would otherwise.
        if (savedInstanceState == null && !isTaskRoot && isLauncherIntent(intent) && !intent.hasExtra(EXTRA_INSTALL) && !intent.hasExtra(EXTRA_LAUNCH)) {
            finish()
            return
        }
        // Only on the first creation: a recreation (rotation) still holds the link in the intent.
        if (savedInstanceState == null) handleLink(intent)
        followHideScreen()
        storage.restore()
        enableEdgeToEdge()
        val languages = GuestFiles.flatpakLanguages(deviceLanguageTags())
        setContent {
            FlatdroidTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    val setup by SetupController.state.collectAsState()
                    val modifier = Modifier.padding(innerPadding)
                    var screen by rememberSaveable(stateSaver = Screen.Saver) { mutableStateOf<Screen>(Screen.Home) }
                    // Screen 1: the user's settings, asked before setup (again after a reset, pre-filled);
                    // setup's last step applies them. Screen 2: setup, the same for everyone. Then the app.
                    val stage = when {
                        setup.resetting -> AppStage.RESETTING
                        !setup.settingsChosen && !setup.isComplete && !setup.running -> AppStage.CHOICES
                        !setup.isComplete || setup.running -> AppStage.SETUP
                        else -> AppStage.MAIN
                    }
                    val reduceMotion = LocalReduceMotion.current
                    AnimatedContent(
                        targetState = stage,
                        transitionSpec = {
                            if (reduceMotion) return@AnimatedContent instantChange()
                            val shift = { width: Int -> width / 12 }
                            // Forward goes in from the right, back (a reset) from the left.
                            val forward = targetState.ordinal > initialState.ordinal
                            if (targetState == AppStage.RESETTING || initialState == AppStage.RESETTING) {
                                return@AnimatedContent fadeIn(tween(300, delayMillis = 100)) togetherWith fadeOut(tween(150))
                            }
                            (fadeIn(tween(300, delayMillis = 100)) + slideInHorizontally(tween(350)) { if (forward) shift(it) else -shift(it) }) togetherWith
                                (fadeOut(tween(150)) + slideOutHorizontally(tween(350)) { if (forward) -shift(it) else shift(it) })
                        },
                        label = "setup stage",
                    ) { shown ->
                        when (shown) {
                            AppStage.CHOICES -> SetupSettingsScreen(
                                settings = remember { savedSettings(languages) },
                                deviceLanguages = languages,
                                error = setup.error,
                                onContinue = { SetupController.settings(this@MainActivity).save(it); startSetup() },
                                modifier = modifier,
                            )
                            AppStage.SETUP -> {
                                // Read here and not above: the command's output changes ten times a second, which would redraw the whole window.
                                val output by viewModel.output.collectAsState()
                                val running by viewModel.running.collectAsState()
                                SetupScreen(
                                    ui = setup,
                                    onStart = ::startSetup,
                                    onReset = ::resetAlpine,
                                    modifier = modifier,
                                    // Once Alpine is extracted, commands can look into a failed setup.
                                    command = if (SetupStep.ROOTFS in setup.completed) CommandState(output, running, viewModel::run, viewModel::cancel) else null,
                                )
                            }
                            AppStage.MAIN -> Box {
                                Main(screen, { screen = it }, languages, modifier)
                                // A shortcut's app on its way: the window behind isn't seen until its viewer opens.
                                val cover by home.launchCover.collectAsState()
                                cover?.let { id ->
                                    val apps by home.apps.collectAsState()
                                    val session by SessionController.ui.collectAsState()
                                    LaunchCover(
                                        appId = id,
                                        app = apps?.firstOrNull { it.id == id },
                                        state = session.state,
                                        onSkipCheck = { SessionController.skipFileCheck() },
                                        onStop = { home.clearLaunchCover(); SessionService.stop(this@MainActivity) },
                                        onBack = home::clearLaunchCover,
                                    )
                                }
                            }
                            AppStage.RESETTING -> ResetScreen(setup.detail, modifier)
                        }
                    }
                }
            }
        }
    }

    /** Where the first run is: the user's choices, the installation, then the app itself; and the reset between. */
    private enum class AppStage { CHOICES, SETUP, MAIN, RESETTING }

    /** Everything after setup: home, Settings and each app's settings. */
    @Composable
    private fun Main(screen: Screen, navigate: (Screen) -> Unit, languages: String, modifier: Modifier) {
        val applying by viewModel.applying.collectAsState()
        val settingsError by viewModel.settingsError.collectAsState()
        val apps by home.apps.collectAsState()
        PreloadNewIcons(apps)
        val session by SessionController.ui.collectAsState()
        val task by FlatpakTasks.ui.collectAsState()
        val failures by Failures.list.collectAsState()
        // The session's state is always read here (not in a short-circuited `||`): this body must
        // recompose whenever it changes, since the screens below are drawn in an AnimatedContent
        // whose lambda keeps what is computed here until this body runs again. Reading it only
        // while the session was idle left the buttons disabled after a session ended.
        val sessionState = session.state
        val sessionBusy = sessionState !is SessionState.Idle
        // The home list's position and search, kept here so they survive a visit to Settings.
        val homeListState = rememberHomeListState()
        val browseListState = rememberBrowseListState()
        // Developer options show the logs of what runs; read again whenever the screen changes (Settings can change them).
        // Flatdroid's saved settings, read once per level (on the way back from Settings, which may have
        // changed them), not on every page of a settings screen.
        val saved = remember(screen.level) { savedSettings(languages) }
        val developerOptions = saved.developerOptions
        val showTimeUsed = saved.appTime == AppTime.TIME_USED
        // The app is up: Flatdroid's window opens it, once, when the user started it from here and is still here.
        val upSession = sessionState as? SessionState.Running
        // Keyed on the session itself: each launch is a new state (Starting, null here, between two).
        // Waits for this window to be in front (a rotation or a visit to another app only delays it), and
        // is dropped when the session ends without it ever opening.
        val inFront by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
        LaunchedEffect(upSession, inFront == Lifecycle.State.RESUMED) {
            if (upSession != null && upSession.appId == home.autoOpenApp && inFront == Lifecycle.State.RESUMED) openViewer(upSession)
        }
        // The viewer opened some other way (the notification's Open app): this window has nothing left to open.
        val viewerOpen by SessionController.viewerVisible.collectAsState()
        LaunchedEffect(viewerOpen) { if (viewerOpen) home.autoOpenApp = null }
        // A relaunch (Electron's fallback flags, or without /.flatpak-info) closes the viewer with the
        // first process: the app it showed is opened again once it is back up.
        var viewedApp by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(sessionState, viewerOpen) {
            when (val s = sessionState) {
                is SessionState.Running -> if (viewerOpen) viewedApp = s.appId
                is SessionState.Starting -> if (s.appId == viewedApp) { viewedApp = null; home.autoOpenApp = s.appId }
                is SessionState.Idle -> viewedApp = null
                else -> Unit
            }
        }
        var wasBusy by remember { mutableStateOf(false) }
        LaunchedEffect(sessionBusy) {
            if (sessionBusy) wasBusy = true else if (wasBusy) { wasBusy = false; home.autoOpenApp = null }
        }
        val taskRunning = task.running != null
        // No task while an app runs, and no app while a task runs: a running app could take over
        // Alpine processes started after it ([AlpineCommands]).
        val shellName = stringResource(R.string.alpine_shell)
        val nameOf = { id: String -> apps?.firstOrNull { it.id == id }?.name ?: if (id == AlpineShell.ID) shellName else id }
        // Settings open with fresh drafts, wherever they are opened from (Home, or an app's page in the browser).
        val go = { target: Screen ->
            if (!screen.inSettings() && target.inSettings()) {
                drafts.clear()
                when (target) {
                    is Screen.Settings -> drafts.openGlobal(savedSettings(languages))
                    is Screen.AppSettings -> drafts.openApp(target.appId, AppData.settings(this, target.appId).load())
                    else -> Unit
                }
            }
            navigate(target)
        }
        // A home-screen shortcut's app: started from Home as its row would be, shown when it runs, or
        // refused (another app or a task came first since the shortcut's own check).
        val shortcutLaunch by home.shortcutLaunch.collectAsState()
        LaunchedEffect(shortcutLaunch) {
            val id = shortcutLaunch ?: return@LaunchedEffect
            home.clearShortcutLaunch()
            val decision = ShortcutLaunch.decide(id, sessionState, busy = taskRunning)
            ShortcutActivity.refusal(this@MainActivity, decision)?.let {
                home.clearLaunchCover()
                return@LaunchedEffect Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
            }
            go(Screen.Home)
            when {
                upSession?.appId == id -> openViewer(upSession)
                // Starting (or asking): its viewer opens once it is up.
                sessionState.appIdOrNull == id -> home.autoOpenApp = id
                else -> {
                    home.lastStarted = null
                    launch(id)
                    // It stopped to ask something (or was refused): the questions show over Home, uncovered.
                    if (home.lastStarted != id) home.clearLaunchCover()
                }
            }
        }
        // The cover goes once the window is hidden behind the app's viewer (its own or an external
        // one), not while the viewer is still coming in over it; or when the start ended without
        // one. A start that never got going goes after a few seconds.
        val cover by home.launchCover.collectAsState()
        var coverSeenBusy by remember(cover) { mutableStateOf(false) }
        LaunchedEffect(cover, sessionState.appIdOrNull == cover, upSession?.appId == cover, inFront) {
            val id = cover ?: return@LaunchedEffect
            when {
                upSession?.appId == id && !inFront.isAtLeast(Lifecycle.State.STARTED) -> home.clearLaunchCover()
                sessionState.appIdOrNull == id -> coverSeenBusy = true
                coverSeenBusy -> home.clearLaunchCover()
                else -> { delay(COVER_WAIT_MS); home.clearLaunchCover() }
            }
        }
        // The drafts go once the settings screens are left and no longer drawn (they stay while one slides out).
        val inSettings = screen.inSettings()
        val settingsInUse by rememberUpdatedState(inSettings)
        val settingsDrawn = remember { intArrayOf(0) }
        // Settings that were applied: the window that is there now answers, not the one that asked.
        val currentGo by rememberUpdatedState(go)
        LaunchedEffect(Unit) {
            viewModel.applied.collect { after ->
                currentGo(Screen.Home)
                storage.refresh()
                when (after) {
                    MainViewModel.AfterApply.HOME -> Unit
                    MainViewModel.AfterApply.REINSTALL_ALL -> FlatpakTaskService.start(this@MainActivity, FlatpakTask.ReinstallAll)
                    MainViewModel.AfterApply.BASELINE_ALL ->
                        if (!FlatpakTaskService.start(this@MainActivity, FlatpakTask.BaselineAll)) Toast.makeText(this@MainActivity, R.string.task_busy, Toast.LENGTH_LONG).show()
                }
            }
        }
        BackHandler(enabled = screen != Screen.Home) {
            go(screen.parent ?: Screen.Home)
        }

        storage.Dialogs(nameOf)
        // A Flathub link (or appstream:// one) that named an app: confirm, then the normal install (queued if something runs).
        val installLink by home.installLink.collectAsState()
        installLink?.let { id ->
            InstallLinkDialog(
                id, remember { AlpineEnvironment.get(this@MainActivity).arch },
                // Unknown until the list has loaded: no Install before then.
                installed = apps?.any { it.id == id },
                busy = sessionBusy || taskRunning,
                mobileDataBlocked = { mobileDataPolicy() == MobileData.NEVER },
                runtimeInstalled = { ref ->
                    // Flathub names its own architecture (the app is the same on ours): look for this phone's.
                    val env = AlpineEnvironment.get(this@MainActivity)
                    FlatpakInstallation(env.flatpakDir, env.arch).runtime(ref.copy(arch = env.arch)) != null
                },
                onInstall = { home.clearInstallLink(); startDownload(FlatpakTask.Install(listOf(id))) },
                onDismiss = home::clearInstallLink,
            )
        }
        // Flathub's catalog (the browser's): app names for the waiting installs, IDs for the typed ones.
        val catalog by Catalog.state.collectAsState()
        val catalogIndex = (catalog as? CatalogState.Ready)?.index
        // Over Home and the browser: typed app IDs, the mobile data question, the logs of the bottom bar.
        var installDialog by rememberSaveable { mutableStateOf(false) }
        var alpineInstallDialog by rememberSaveable { mutableStateOf(false) }
        // Alpine safe launch found changes: asked until answered, since nothing runs in Alpine meanwhile.
        val alpineChanged by AlpineChanges.pendingState.collectAsState()
        alpineChanged?.let { changes ->
            AlpineChangedDialog(
                changes,
                onReinstall = { go(Screen.Home); resetAlpine(ResetMode.KEEP_FLATPAKS) },
                onKeep = { AlpineChanges.clear(this@MainActivity) },
            )
        }
        var log by rememberSaveable { mutableStateOf<LogKind?>(null) }
        /** The failure whose log is open ([Failures]): its own output, kept with it. */
        var failureLog by remember { mutableStateOf<Failure?>(null) }
        if (alpineInstallDialog) {
            AlpineInstallDialog(
                onInstall = {
                    startDownload(FlatpakTask.AlpineInstall(it))
                    alpineInstallDialog = false
                },
                onDismiss = { alpineInstallDialog = false },
            )
        }
        if (installDialog) {
            InstallDialog(
                onInstall = {
                    startDownload(FlatpakTask.Install(it))
                    installDialog = false
                },
                onDismiss = { installDialog = false },
                inCatalog = catalogIndex?.let { index -> { id: String -> id in index } },
                installed = apps?.mapTo(HashSet()) { it.id },
            )
        }
        when (log) {
            LogKind.SESSION -> {
                val lines by SessionController.log.collectAsState()
                LogDialog(getString(R.string.session_log_title), lines) { log = null }
            }
            LogKind.TASK -> {
                val lines by FlatpakTasks.log.collectAsState()
                LogDialog(getString(R.string.task_log_title), lines) { log = null }
            }
            null -> Unit
        }
        failureLog?.let { failure ->
            val title = if (failure is Failure.Task) R.string.task_log_title else R.string.session_log_title
            LogDialog(getString(title), failure.log) { failureLog = null }
        }
        // The questions a launch stops to ask: on whichever screen the launch began (Home's list or an app's page in the browser).
        (session.state as? SessionState.ElectronOffer)?.let { offer ->
            ElectronDialog(
                offer, nameOf(offer.appId), remember { AlpineEnvironment.get(this@MainActivity).arch },
                onAccept = { SessionController.ended(null); continueLaunch(PendingLaunch(offer.appId, prepareElectron = true)) },
                onDismiss = { SessionController.ended(null) },
            )
        }
        (session.state as? SessionState.PackagesOffer)?.let { offer ->
            val monospace = remember { PackageGroup.ANDROID_MONOSPACE.isFile }
            val policy = mobileDataPolicy()
            PackagesDialog(
                offer, nameOf(offer.appId), offer.group.downloadMb(monospace), metered = policy != MobileData.ALWAYS,
                onAccept = {
                    SessionController.ended(null)
                    when {
                        mobileDataPolicy() == MobileData.NEVER -> Toast.makeText(this, R.string.mobile_data_blocked, Toast.LENGTH_LONG).show()
                        offer.appId == AlpineShell.ID -> openAlpineShell(null, offer.group)
                        else -> continueLaunch(PendingLaunch(offer.appId, prepareElectron = false, addPackages = offer.group, shell = offer.shell))
                    }
                },
                onDismiss = { SessionController.ended(null) },
            )
        }
        (session.state as? SessionState.FilesChanged)?.let { changed ->
            FilesChangedDialog(
                stringResource(R.string.files_changed_title, nameOf(changed.appId)), stringResource(R.string.session_files_changed),
                remember(changed) { ChangedPackage.of(changed.problems) }, stringResource(R.string.session_reinstall),
                onReinstall = { SessionController.ended(null); startDownload(FlatpakTask.Reinstall(changed.appId)) },
                // Kept: the app starts again by the user's tap, as the check now passes.
                onKeep = { SessionController.ended(null); keepChanges(changed.problems) {} },
                onDismiss = { SessionController.ended(null) },
            )
        }
        task.changedBeforeUpdate?.let { problems ->
            FilesChangedDialog(
                stringResource(R.string.update_files_changed_title), stringResource(R.string.update_files_changed_text),
                remember(problems) { ChangedPackage.of(problems) }, stringResource(R.string.update_files_changed_reinstall),
                onReinstall = { FlatpakTasks.answerChanged(); reinstallThenUpdate(problems) },
                onKeep = { FlatpakTasks.answerChanged(); keepChanges(problems) { startDownload(FlatpakTask.UpdateAll) } },
                onDismiss = FlatpakTasks::answerChanged,
            )
        }
        val unfinished by PendingReinstall.state.collectAsState()
        val failed = remember(unfinished) { unfinished.filterNot { it.auto } }
        // Not over a reinstall that runs or waits, nor over the question about its download.
        if (failed.isNotEmpty() && !taskRunning && task.queue.none { it is FlatpakTask.Restore } && home.meteredQuestion == null) {
            ReinstallFailedDialog(
                remember(failed) { ChangedPackage.ofPending(failed) },
                onReinstall = { startDownload(FlatpakTask.Restore(asked = true)) },
                onKeep = { keepPending(failed) },
                onClose = { forgetPending(failed) },
            )
        }
        task.extraDataRestored?.let { ExtraDataRestoredDialog(it.scripts, it.changed, FlatpakTasks::answerExtraData) }
        home.launchQuestions?.let { questions ->
            UseLaunchDialog(
                questions.asking,
                nameOf(questions.launch.appId),
                onAnswer = { allow ->
                    home.launchQuestions = null
                    // Android's own permission, at the first Allow.
                    val permission = SessionService.permission(questions.asking)
                    if (allow && permission != null && !SessionService.hasPermission(this, questions.asking)) {
                        home.launchPermission = questions
                        launchPermissionRequest.launch(permission)
                    } else {
                        answered(questions, allow)
                    }
                },
                onDismiss = { home.launchQuestions = null },
            )
        }
        home.meteredQuestion?.let { tasks ->
            MobileDataDialog(
                // The answer holds for this network, so a download already waiting on it follows it too.
                onDownload = { home.meteredQuestion = null; MobileDataConsent.allowNow(this); FlatpakTaskService.mobileDataChanged(); tasks.forEach(::startTask) },
                onWait = { home.meteredQuestion = null; MobileDataConsent.waitNow(this); FlatpakTaskService.mobileDataChanged(); tasks.forEach(::startTask) },
                onDismiss = { home.meteredQuestion = null },
            )
        }
        if (task.meteredWait == MeteredWait.ASK) {
            MeteredPauseDialog(
                onContinue = FlatpakTaskService::continueOnMobileData,
                onWait = FlatpakTaskService::waitForWifi,
                onCancel = { FlatpakTaskService.cancel(this) },
            )
        }
        val installedIds = remember(apps) { apps?.map { it.id }?.toSet() }
        // As the catalog names them (`<ID>/<branch>`), for the browser's filter; read again when the apps change.
        val installedRuntimes by produceState(emptySet<String>(), apps) {
            value = withContext(Dispatchers.IO) {
                val env = AlpineEnvironment.get(this@MainActivity)
                runCatching { FlatpakInstallation(env.flatpakDir, env.arch).runtimeRefs().mapTo(HashSet()) { "${it.name}/${it.branch}" } }.getOrDefault(emptySet())
            }
        }
        val installingIds = (task.running as? FlatpakTask.Install)?.appIds.orEmpty()
        val bottomBar = @Composable {
            StatusBar(
                task, session, { FlatpakTaskService.describe(this@MainActivity, it) }, developerOptions,
                onCancelTask = { FlatpakTaskService.cancel(this@MainActivity) }, onDismissTask = FlatpakTasks::dismiss, onTaskLog = { log = LogKind.TASK },
                onDismissSession = SessionController::dismissMessage, onSessionLog = { log = LogKind.SESSION }, onClearQueue = FlatpakTasks::clearQueue,
                failures = failures, onDismissFailure = Failures::dismiss, onFailureLog = { failureLog = it },
                onUnqueue = FlatpakTasks::unqueue,
                onUnqueueApp = FlatpakTasks::unqueueApp,
                queuedName = { id -> apps?.firstOrNull { it.id == id }?.name ?: catalogIndex?.app(id)?.name ?: id },
            )
        }
        // The browser was left: its pictures leave memory (those on disk stay for this run), and
        // the image helper ends now rather than after its idle time.
        val inBrowser = screen is Screen.Browse || screen is Screen.BrowseApp
        LaunchedEffect(inBrowser) {
            if (!inBrowser) {
                withContext(Dispatchers.IO) { CatalogImages.release() }
                forgetIcons(Catalog.iconsDir(this@MainActivity))
                IsolatedImages.release()
            }
        }
        val storageTasks by StorageTasks.ui.collectAsState()
        // A session that ends while Flatdroid is open may leave a temporary home to ask about.
        // Also the waiting tasks, when a question after the session (answered here) held them back.
        LaunchedEffect(sessionBusy) {
            if (!sessionBusy) {
                storage.checkTempHomes()
                FlatpakTaskService.startNext(this@MainActivity)
            }
        }

        // Measured again after storage tasks, which change it.
        val savedSizes by SavedSizes.updates.collectAsState()
        // Read again after storage tasks and once sizes measured in the background are saved.
        if (screen is Screen.Settings) LaunchedEffect(storageTasks.generation, savedSizes) { home.measureFlatdroid() }
        // The bottom bar is on every screen, below them and outside their transitions: it stays still
        // while a screen slides, and a screen ends above it, so nothing scrolls under it.
        Column(modifier) {
        // Between levels (home, settings, the browser) the screen slides sideways; pages of one
        // level change inside their own screen.
        val reduceMotion = LocalReduceMotion.current
        AnimatedContent(
            targetState = screen,
            modifier = Modifier.weight(1f),
            contentKey = { it.level },
            transitionSpec = {
                if (reduceMotion) return@AnimatedContent instantChange()
                val forward = targetState.level > initialState.level
                // The settings screen is on the home screen's side: an app's from the left, the rest from the right.
                val from = if (forward) targetState.side else -initialState.side
                (fadeIn(tween(250)) + slideInHorizontally(tween(300)) { from * it / 6 }) togetherWith
                    (fadeOut(tween(200)) + slideOutHorizontally(tween(300)) { -from * it / 6 })
            },
            label = "screen",
        ) { target ->
        if (target.inSettings()) DisposableEffect(Unit) {
            settingsDrawn[0]++
            onDispose { if (--settingsDrawn[0] == 0 && !settingsInUse) drafts.clear() }
        }
        when (target) {
            is Screen.Settings -> {
                val draft = drafts.global
                if (draft == null) {
                    LaunchedEffect(Unit) { drafts.openGlobal(savedSettings(languages)) }
                    return@AnimatedContent
                }
                // The shared home is saved when it is changed, so keep the saved one.
                fun withSavedHome(new: UserSettings) = new.copy(sharedHome = SetupController.saved(this@MainActivity)?.sharedHome)
                GlobalSettingsScreen(
                    page = target.page,
                    onPage = { go(Screen.Settings(it)) },
                    draft = draft,
                    env = GlobalSettingsEnv(
                        deviceLanguages = languages,
                        viewers = remember { ExternalViewer.installed(this@MainActivity) },
                        applying = applying,
                        error = settingsError,
                        sharedHome = storage.sharedHomeDisplay,
                        allFilesAccess = storage.broadAccess.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.R },
                        storage = home.flatdroidStorage.collectAsState().value,
                        storageBusy = storageTasks.running != null || storageTasks.queued.isNotEmpty(),
                        canReset = !sessionBusy && !taskRunning,
                        runningAppId = sessionState.appIdOrNull,
                        actions = GlobalStorageActions(
                            onChangeSharedHome = storage::changeSharedHome,
                            onAllFilesAccess = storage::openAllFilesAccess,
                            onClearAllCaches = home::clearAllCaches,
                            onClearUnusedAppData = home::clearUnusedAppData,
                            onClearUnusedHomes = home::clearUnusedHomes,
                            onExportAllHomes = storage::exportAllHomes,
                            onImportAllHomes = storage::importAllHomes,
                            onExportAllAppFiles = storage::exportAllAppFiles,
                            onImportAllAppFiles = storage::importAllAppFiles,
                            onExportSharedDotfiles = storage::exportSharedDotfiles,
                            onImportSharedDotfiles = storage::importSharedDotfiles,
                            onResetSharedDotfiles = home::resetSharedDotfiles,
                            onExportSettings = storage::exportFlatdroidSettings,
                                onImportSettings = storage::importFlatdroidSettings,
                            onAddFiles = { storage.importFiles(ImportTarget.Shared) },
                            onAddZip = storage::importZipIntoSharedHome,
                            onResetAllHomes = home::resetAllHomes,
                            onResetAllAppData = home::resetAllAppData,
                            onAppStorage = { id, action -> storage.storageAction(id, action) },
                            onOpenHome = storage::openHomeInFiles,
                            onUninstall = { id, deleteData, keepRuntimes -> uninstall(apps, id, deleteData, keepRuntimes) },
                            onRemoveRuntime = { id ->
                                FlatpakTaskService.run(this@MainActivity, FlatpakTask.RemoveRuntime(id))
                            },
                        ),
                        onReset = { mode -> go(Screen.Home); resetAlpine(mode) },
                        onResetSettings = { viewModel.applySettings(UserSettings.defaults(languages), MainViewModel.AfterApply.HOME) },
                        canStartSession = !sessionBusy && !taskRunning && !applying,
                        onAlpineShell = { user -> go(Screen.Home); openAlpineShell(user) },
                        apps = apps.orEmpty(),
                        taskText = task.running?.let { task.phase ?: FlatpakTaskService.describe(this@MainActivity, it) },
                        hasCamera = remember { AndroidCameras.present(this@MainActivity) },
                        // Asks the camera service, so off the main thread; none until it answers.
                        cameraResolutions = produceState(emptyMap<Int, List<AndroidCameras.Resolution>>()) {
                            value = withContext(Dispatchers.IO) { AndroidCameras.resolutions(this@MainActivity) }
                        }.value,
                    ),
                    onSave = { new -> viewModel.applySettings(withSavedHome(new), MainViewModel.AfterApply.HOME) },
                    // Settings are persisted before the event is sent, so the reinstall's baseline sees the check on.
                    onSaveAndReinstallAll = { new -> viewModel.applySettings(withSavedHome(new), MainViewModel.AfterApply.REINSTALL_ALL) },
                    onSaveAndBaselineAll = { new -> viewModel.applySettings(withSavedHome(new), MainViewModel.AfterApply.BASELINE_ALL) },
                    onDiscard = { go(Screen.Home); viewModel.clearSettingsError() },
                )
            }
            is Screen.AppSettings -> {
                val list = apps ?: return@AnimatedContent
                val app = list.firstOrNull { it.id == target.appId }
                if (app == null || session.state.appIdOrNull == app.id) {
                    // Uninstalled meanwhile, or running (Home and the browser don't open a running app's settings).
                    LaunchedEffect(Unit) { go(target.parent ?: Screen.Home) }
                    return@AnimatedContent
                }
                val store = remember(app.id) { AppData.settings(this@MainActivity, app.id) }
                val draft = drafts.app?.takeIf { it.appId == app.id }?.draft
                if (draft == null) {
                    LaunchedEffect(app.id) { drafts.openApp(app.id, store.load()) }
                    return@AnimatedContent
                }
                val appStorage by home.storage.collectAsState()
                // Again after every copy, export, import or reset.
                LaunchedEffect(app.id, storageTasks.generation, savedSizes) { home.measureStorage(app.id) }
                val appBusy = storageTasks.busyWith(app.id)
                val webEngine by produceState<WebEngine?>(null, app.id) {
                    value = withContext(Dispatchers.IO) { InstalledApps(this@MainActivity).webEngine(app.id) }
                }
                val details by produceState<AppDetails?>(null, app.id) {
                    value = withContext(Dispatchers.IO) { InstalledApps(this@MainActivity).details(app.id) }
                }
                AppSettingsScreen(
                    page = target.page,
                    onPage = { go(target.copy(page = it)) },
                    draft = draft,
                    env = AppSettingsEnv(
                        app = app,
                        details = details,
                        storage = appStorage[app.id],
                        canChangeFiles = session.state.appIdOrNull != app.id && !appBusy,
                        // An uninstall waits in the queue behind what runs (this app too).
                        canUninstall = true,
                        developerOptions = developerOptions,
                        webEngine = webEngine,
                        hasCamera = remember { AndroidCameras.present(this@MainActivity) },
                        // Asks the camera service, so off the main thread; none until it answers.
                        cameraResolutions = produceState(emptyMap<Int, List<AndroidCameras.Resolution>>()) {
                            value = withContext(Dispatchers.IO) { AndroidCameras.resolutions(this@MainActivity) }
                        }.value,
                        onRequestMicrophone = ::requestMicrophone,
                        onRequestCamera = ::requestCamera,
                        permissionAnswer = drafts.permissionAnswer,
                        onPermissionHandled = { drafts.permissionAnswer = null },
                        onUninstall = { deleteData, keepRuntimes ->
                            uninstall(apps, app.id, deleteData, keepRuntimes)
                            go(Screen.Home)
                        },
                        onAddShortcut = if (shortcutsSupported) ({ addShortcut(app) }) else null,
                        sharedHome = storage.sharedHomeDisplay,
                        broadAccess = storage.broadAccess,
                        onStorage = { action -> storage.storageAction(app.id, action) },
                        onOpenHome = { storage.openHomeInFiles(app.id) },
                        limitDevices = saved.security.limitDevices,
                        externalViewer = saved.externalViewer,
                        onResetFlatdroidSettings = {
                            // The app's use and what the launcher learned stay: they aren't settings.
                            lifecycleScope.launch {
                                val failure = withContext(Dispatchers.IO) {
                                    try { store.reset(); AppData.scrollFile(this@MainActivity, app.id).delete(); null } catch (e: IOException) { e }
                                }
                                if (failure == null) go(target.parent ?: Screen.Home)
                                else Toast.makeText(this@MainActivity, getString(R.string.storage_failed, failure.message ?: failure.toString()), Toast.LENGTH_LONG).show()
                            }
                        },
                        canOpenTerminal = !sessionBusy && !taskRunning,
                        onOpenTerminal = { go(Screen.Home); continueLaunch(PendingLaunch(app.id, prepareElectron = false, shell = true)) },
                    ),
                    onSave = { new ->
                        // Written off the main thread; a failed write (storage full) keeps the screen open.
                        lifecycleScope.launch {
                            val failure = withContext(Dispatchers.IO) {
                                try {
                                    store.update { old ->
                                        new.withLauncherState(old).copy(wholeDev = if (developerOptions) new.wholeDev else old.wholeDev)
                                    }
                                    null
                                } catch (e: IOException) {
                                    e
                                }
                            }
                            if (failure == null) go(target.parent ?: Screen.Home)
                            else Toast.makeText(this@MainActivity, getString(R.string.storage_failed, failure.message ?: failure.toString()), Toast.LENGTH_LONG).show()
                        }
                    },
                    onDiscard = { go(target.parent ?: Screen.Home) },
                )
            }
            Screen.Browse -> {
                LaunchedEffect(Unit) { Catalog.open(this@MainActivity) }
                BrowseScreen(
                    state = catalog,
                    listState = browseListState,
                    installed = installedIds.orEmpty(),
                    installedRuntimes = installedRuntimes,
                    queued = task.queuedInstalls,
                    installing = installingIds,
                    // A refresh waits in the queue like any task; off while one runs or waits.
                    canRefresh = task.running != FlatpakTask.RefreshCatalog && FlatpakTask.RefreshCatalog !in task.queue && !task.catalogWithUpdate,
                    onBack = { go(Screen.Home) },
                    onOpenApp = { go(Screen.BrowseApp(it)) },
                    onRefresh = { startDownload(FlatpakTask.RefreshCatalog) },
                    onInstallById = { installDialog = true },
                    onAlpineInstall = { alpineInstallDialog = true },
                    onRetry = { Catalog.open(this@MainActivity) },
                )
            }
            is Screen.BrowseApp -> {
                LaunchedEffect(Unit) { Catalog.open(this@MainActivity) }
                BrowseAppPager(
                    ids = rememberBrowseOrder(catalog, browseListState, installedRuntimes),
                    current = target.appId,
                    // Back to the list shows the app swiped to.
                    onSettled = { id, index ->
                        browseListState.list.requestScrollToItem(index)
                        go(Screen.BrowseApp(id))
                    },
                    onBack = { go(Screen.Browse) },
                ) { id, nearby, onTitle ->
                    val entry = catalogIndex?.app(id)
                    BrowseAppScreen(
                        appId = id,
                        nearby = nearby,
                        app = entry,
                        index = catalogIndex,
                        catalogLoading = catalog is CatalogState.Loading || catalog is CatalogState.Idle,
                        arch = remember { AlpineEnvironment.get(this@MainActivity).arch },
                        listedVerified = id in ((catalog as? CatalogState.Ready)?.lists?.verified ?: emptySet()),
                        installState = when {
                            id in installingIds -> InstallState.INSTALLING
                            id in task.queuedInstalls -> InstallState.QUEUED
                            installedIds == null -> InstallState.UNKNOWN
                            id in installedIds -> InstallState.INSTALLED
                            else -> InstallState.NOT_INSTALLED
                        },
                        // The setting as loaded for this screen: not read from disk again while the page composes.
                        mobileDataBlocked = { mobileDataPolicy(this@MainActivity, saved.mobileData) == MobileData.NEVER },
                        mobileData = { mobileDataPolicy(this@MainActivity, saved.mobileData) },
                        runtimeInstalled = { ref ->
                            // Flathub names its own architecture (the app is the same on ours): look for this phone's.
                            val env = AlpineEnvironment.get(this@MainActivity)
                            FlatpakInstallation(env.flatpakDir, env.arch).runtime(ref.copy(arch = env.arch)) != null
                        },
                        onInstall = { startDownload(FlatpakTask.Install(listOf(id))) },
                        onUnqueue = { FlatpakTasks.unqueueInstall(id) },
                        // The app already running opens its viewer again, as Home's running row does.
                        open = when {
                            sessionState.appIdOrNull == id -> when (sessionState) {
                                is SessionState.Running -> OpenState.RUNNING
                                is SessionState.Stopping -> OpenState.BUSY
                                else -> OpenState.STARTING
                            }
                            !sessionBusy && !taskRunning -> OpenState.READY
                            else -> OpenState.BUSY
                        },
                        onOpen = { upSession?.takeIf { it.appId == id }?.let(::openViewer) ?: launch(id) },
                        onAppSettings = {
                            // A running app's settings don't open (they would only bounce back).
                            if (session.state.appIdOrNull == id) Toast.makeText(this@MainActivity, R.string.app_running_settings, Toast.LENGTH_LONG).show()
                            else go(Screen.AppSettings(id, fromBrowser = true))
                        },
                        onUninstall = { deleteData, keepRuntimes ->
                            FlatpakTaskService.run(this@MainActivity, FlatpakTask.Uninstall(id, deleteData, keepRuntimes))
                        },
                        onAddShortcut = apps?.firstOrNull { it.id == id }?.takeIf { shortcutsSupported }?.let { app -> { addShortcut(app) } },
                        onTitle = onTitle,
                    )
                }
            }
            Screen.Home -> {
                HomeScreen(
                    apps = apps,
                    session = session,
                    task = task,
                    listState = homeListState,
                    developerOptions = developerOptions,
                    showTimeUsed = showTimeUsed,
                    canLaunch = !sessionBusy && !taskRunning && !applying,
                    // Browsing needs nothing idle; an install then waits in the queue.
                    canInstall = true,
                    // Waits in the queue behind what runs; off while an update runs or waits.
                    canUpdate = task.running != FlatpakTask.UpdateAll && FlatpakTask.UpdateAll !in task.queue,
                    onLaunch = { launch(it.id) },
                    onAppSettings = { go(Screen.AppSettings(it.id)) },
                    onInstall = { go(Screen.Browse) },
                    onUpdateAll = { startDownload(FlatpakTask.UpdateAll) },
                    onSettings = { go(Screen.Settings()) },
                    onImportFiles = { storage.importFiles(ImportTarget.Shared) },
                    onImportZip = storage::importZipIntoSharedHome,
                    onOpenApp = ::openViewer,
                    onStopApp = { SessionService.stop(this@MainActivity) },
                    onSessionLog = { log = LogKind.SESSION },
                    onSkipCheck = { SessionController.skipFileCheck() },
                )
            }
        }
        }
        bottomBar()
        }
    }

    /** Every task the user starts waits in the queue behind a running task or app (the bottom bar shows it). */
    private fun startTask(task: FlatpakTask) {
        FlatpakTaskService.run(this, task)
    }

    /** Uninstalls [id]: a Flatpak, or an Alpine program's package ([InstalledApp.alpinePackage]). */
    private fun uninstall(apps: List<InstalledApp>?, id: String, deleteData: Boolean, keepRuntimes: Boolean) {
        val alpinePackage = apps?.firstOrNull { it.id == id }?.alpinePackage
        FlatpakTaskService.run(
            this, if (alpinePackage != null) FlatpakTask.AlpineRemove(id, alpinePackage, deleteData) else FlatpakTask.Uninstall(id, deleteData, keepRuntimes),
        )
    }

    /** Starts a task that downloads, first doing what the mobile data setting says on a metered connection. */
    private fun startDownload(task: FlatpakTask) = startDownloads(listOf(task))

    /** [startDownload] for [tasks], in order, with one question for all of them. */
    private fun startDownloads(tasks: List<FlatpakTask>) {
        when (mobileDataPolicy()) {
            MobileData.ALWAYS -> tasks.forEach(::startTask)
            MobileData.ASK -> home.meteredQuestion = tasks
            MobileData.NEVER -> Toast.makeText(this, R.string.mobile_data_blocked, Toast.LENGTH_LONG).show()
        }
    }

    /** Records [problems]' changed files as the originals ([IntegrityGuard.keep]), then [then]. */
    private fun keepChanges(problems: List<IntegrityGuard.Problem>, then: () -> Unit) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { IntegrityGuard(this@MainActivity).keep(problems) }
            then()
        }
    }

    /** The user keeps what a failed reinstall left changed in [packages], and it is forgotten. */
    private fun keepPending(packages: List<PendingPackage>) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val guard = IntegrityGuard(this@MainActivity)
                guard.keep(guard.problems(packages))
                PendingReinstall.update(this@MainActivity) { record -> PendingReinstall.without(record, packages.map { it.ref }) }
            }
        }
    }

    /** The user closed the dialog about [packages]: their reinstall is forgotten. */
    private fun forgetPending(packages: List<PendingPackage>) {
        lifecycleScope.launch(Dispatchers.IO) {
            PendingReinstall.update(this@MainActivity) { record -> PendingReinstall.without(record, packages.map { it.ref }) }
        }
    }

    /** Reinstalls what [problems] changed, through as few apps as cover it, then updates everything. */
    private fun reinstallThenUpdate(problems: List<IntegrityGuard.Problem>) {
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) { IntegrityGuard(this@MainActivity).appsToReinstall(problems) }
            startDownloads(apps.map(FlatpakTask::Reinstall) + FlatpakTask.UpdateAll)
        }
    }

    /** What a download does now: the mobile data setting on a metered connection, and always otherwise. */
    private fun mobileDataPolicy(): MobileData = mobileDataPolicy(this)

    /** Launches [appId]; the notification permission is asked first, as for setup. */
    private fun launch(appId: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            home.pendingLaunch = appId
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            continueLaunch(PendingLaunch(appId, prepareElectron = false))
        }
    }

    /** The storage checks (StorageFlows.beforeLaunch), then the microphone and camera questions when needed, then the session. */
    private fun continueLaunch(pending: PendingLaunch) = storage.beforeLaunch(pending.appId, onReady = {
        ask(LaunchQuestions(pending, QuietLaunch.launchQuestions(this, pending.appId), emptyMap()))
    })

    /** The next question before the launch, or the launch once none is left. */
    private fun ask(questions: LaunchQuestions) {
        if (questions.remaining.isEmpty()) start(questions.launch, questions.answers) else home.launchQuestions = questions
    }

    private fun answered(questions: LaunchQuestions, allow: Boolean) =
        ask(questions.copy(remaining = questions.remaining.drop(1), answers = questions.answers + (questions.asking to allow)))

    private fun refusedText(sensor: Sensor) = when (sensor) {
        Sensor.MICROPHONE -> R.string.app_settings_microphone_android_denied
        Sensor.CAMERA -> R.string.app_settings_camera_android_denied
        Sensor.SCREEN -> R.string.app_settings_screen_android_denied
    }

    private fun start(pending: PendingLaunch, answers: Map<Sensor, Boolean>) {
        home.lastStarted = pending.appId
        // Started from this window: when the app is up and this window is in front, its viewer opens.
        home.autoOpenApp = pending.appId
        when {
            pending.prepareElectron -> SessionService.prepareElectronAndLaunch(this, pending.appId, answers)
            pending.addPackages != null -> SessionService.addPackagesAndLaunch(this, pending.appId, pending.addPackages, answers, pending.shell)
            else -> SessionService.launch(this, pending.appId, answers, pending.shell)
        }
    }

    /**
     * Alpine's shell in a window, as [user] (null: the saved setting), after adding [packages] when
     * the user agreed to; its viewer opens when it is up, as an app's does.
     */
    private fun openAlpineShell(user: AlpineShellUser?, packages: PackageGroup? = null) {
        home.autoOpenApp = AlpineShell.ID
        SessionService.alpineShell(this, user, packages)
    }

    /** Asks Android for the microphone permission; the answer reaches the Permissions page ([SettingsDraftModel.permissionAnswer]). */
    private fun requestMicrophone() = requestPermission(PermissionAsk.MICROPHONE, Manifest.permission.RECORD_AUDIO, MicStreamer.hasPermission(this))

    private fun requestCamera() = requestPermission(PermissionAsk.CAMERA, Manifest.permission.CAMERA, AndroidCameras.hasPermission(this))

    private fun requestPermission(ask: PermissionAsk, permission: String, granted: Boolean) {
        if (granted) {
            drafts.permissionAnswer = PermissionAnswer(ask, true)
            return
        }
        drafts.asking = ask
        permissionRequest.launch(permission)
    }

    private fun openViewer(session: SessionState.Running) {
        home.autoOpenApp = null
        // An open viewer comes forward rather than a second one (a link can bring this window above it).
        if (session.socket != null) return startActivity(Intent(this, ViewerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        val password = session.password ?: return
        val settings = SetupController.saved(this)
        try {
            val intent = ExternalViewer.intent(this, password, settings?.vncViewer, username = session.username)
                ?: throw ActivityNotFoundException()
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            val message = if (ExternalViewer.installed(this).isEmpty()) R.string.session_no_viewer else R.string.session_choose_viewer
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onStart() {
        super.onStart()
        FlatpakTasks.barShown(true)
    }

    override fun onStop() {
        FlatpakTasks.barShown(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        SetupController.refresh(this)
        home.reload()
        storage.refresh()
        if (SetupController.state.value.isComplete && !SessionController.isBusy) {
            storage.checkUnfinished()
            storage.checkTempHomes()
        }
        // What finished while Flatdroid was away is on the screen now.
        DoneNotice.cancel(this, DoneNotice.TASKS_ID)
        DoneNotice.cancel(this, DoneNotice.SETUP_ID)
        // A repair or baselines Flatdroid owes, then tasks Android didn't let start while Flatdroid was in the background.
        if (SetupController.state.value.isComplete) FlatpakTaskService.startNext(this)
    }

    private fun startSetup() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            home.pendingSetup = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            SetupService.start(this)
        }
    }

    private fun savedSettings(deviceLanguages: String) =
        SetupController.saved(this) ?: UserSettings.defaults(deviceLanguages)

    private fun resetAlpine(mode: ResetMode) = SetupService.reset(this, mode)

    private fun deviceLanguageTags(): List<String> {
        val locales = LocaleList.getDefault()
        return (0 until locales.size()).map { locales[it].toLanguageTag() }
    }

    companion object {
        private const val EXTRA_INSTALL = "com.garathon.flatdroid.INSTALL"
        private const val EXTRA_LAUNCH = "com.garathon.flatdroid.LAUNCH"
        /** How long a shortcut's cover waits for a start that doesn't begin. */
        private const val COVER_WAIT_MS = 4_000L

        private fun isLauncherIntent(intent: Intent?) = intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)

        /**
         * Brings Flatdroid's window forward, as it was. The intent is the launcher's (extras don't
         * count), so the task it may start is the one the icon opens later, and the window already
         * open is reused, not stacked again.
         */
        fun windowIntent(context: Context): Intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)

        /** The window, to ask about installing [appId]. */
        fun installIntent(context: Context, appId: String): Intent = windowIntent(context).putExtra(EXTRA_INSTALL, appId)

        /**
         * The window, to start [appId] as a tap in its list does (or show it, when it runs). The
         * window is exported, so the intent carries a one-time token, not the app: another app can
         * open the window but can't start anything in it.
         */
        fun launchIntent(context: Context, appId: String): Intent {
            val token = UUID.randomUUID().toString()
            pendingLaunch = token to appId
            return windowIntent(context).putExtra(EXTRA_LAUNCH, token)
        }

        /** The last [launchIntent]'s token and app. */
        @Volatile private var pendingLaunch: Pair<String, String>? = null

        /** The app [token] stands for, once; null for a token Flatdroid didn't hand out. */
        @Synchronized private fun takeLaunch(token: String): String? =
            pendingLaunch?.takeIf { it.first == token }?.second?.also { pendingLaunch = null }
    }
}

/** Where the user is once setup is done. Saved across recreation as its [key]. */
private sealed interface Screen {
    val key: String

    /** Home is the first level, settings (with an app's) the second: screens slide between levels. */
    val level: Int

    /** Which side of the home screen it slides in from: 1 right, -1 left. */
    val side: Int

    data object Home : Screen {
        override val key = "home"
        override val level = 0
        override val side = 0
    }

    data class Settings(val page: GlobalPage = GlobalPage.OVERVIEW) : Screen {
        override val key get() = "$SETTINGS_PREFIX${page.key}"
        override val level = 1
        override val side = 1
    }

    /** Flathub's apps; an app's page is a level deeper. */
    data object Browse : Screen {
        override val key = "browse"
        override val level = 1
        override val side = 1
    }

    data class BrowseApp(val appId: String) : Screen {
        override val key get() = "$BROWSE_PREFIX$appId"
        override val level = 2
        override val side = 1
    }

    /** [fromBrowser]: opened from the app's page in the browser, which Back, Save and Discard return to. */
    data class AppSettings(val appId: String, val page: AppPage = AppPage.OVERVIEW, val fromBrowser: Boolean = false) : Screen {
        override val key get() = "${if (fromBrowser) BROWSER_APP_PREFIX else APP_PREFIX}${page.key}:$appId"
        override val level get() = if (fromBrowser) 3 else 1
        override val side = -1
    }

    /** Whether it is one of the screens that edit a draft ([SettingsDraftModel]). */
    fun inSettings(): Boolean = this is Settings || this is AppSettings

    /** Where Back goes; null on the home screen. */
    val parent: Screen?
        get() = when (this) {
            Home -> null
            is BrowseApp -> Browse
            Browse -> Home
            is AppSettings -> if (fromBrowser) BrowseApp(appId) else Home
            is Settings -> Home
        }

    companion object {
        private const val SETTINGS_PREFIX = "settings:"
        private const val APP_PREFIX = "app:"
        private const val BROWSER_APP_PREFIX = "browserapp:"
        private const val BROWSE_PREFIX = "browse:"

        val Saver = Saver<Screen, String>(
            save = { it.key },
            restore = { key ->
                when {
                    key.startsWith(SETTINGS_PREFIX) -> Settings(GlobalPage.of(key.removePrefix(SETTINGS_PREFIX)))
                    key.startsWith(APP_PREFIX) -> key.removePrefix(APP_PREFIX).split(":", limit = 2).let { AppSettings(it.getOrElse(1) { "" }, AppPage.of(it[0])) }
                    key.startsWith(BROWSER_APP_PREFIX) -> key.removePrefix(BROWSER_APP_PREFIX).split(":", limit = 2)
                        .let { AppSettings(it.getOrElse(1) { "" }, AppPage.of(it[0]), fromBrowser = true) }
                    key == Browse.key -> Browse
                    key.startsWith(BROWSE_PREFIX) -> key.removePrefix(BROWSE_PREFIX).takeIf(InstalledApps::isFlatpakId)?.let { BrowseApp(it) } ?: Browse
                    else -> Home
                }
            },
        )
    }
}

/** Which output the log dialog shows. */
private enum class LogKind { SESSION, TASK }
