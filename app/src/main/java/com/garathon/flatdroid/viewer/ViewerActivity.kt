package com.garathon.flatdroid.viewer

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.garathon.flatdroid.session.bus.AndroidNotifications
import com.garathon.flatdroid.session.AlpineShell
import com.garathon.flatdroid.session.links.LinkQuestion
import com.garathon.flatdroid.viewer.frames.NativeFrames
import com.garathon.flatdroid.viewer.clipboard.ImageTypes
import com.garathon.flatdroid.viewer.input.Keysyms
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.garathon.flatdroid.MainActivity
import com.garathon.flatdroid.R
import com.garathon.flatdroid.flatpak.InstalledApps
import com.garathon.flatdroid.session.HiddenPause
import com.garathon.flatdroid.session.SessionController
import com.garathon.flatdroid.session.SessionService
import com.garathon.flatdroid.session.SessionState
import com.garathon.flatdroid.ui.common.followHideScreen
import com.garathon.flatdroid.ui.theme.FlatdroidTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.garathon.flatdroid.ui.common.BusySpinner
import com.garathon.flatdroid.ui.common.FlatdroidAlertDialog
import com.garathon.flatdroid.util.debug.DebugLog
import com.garathon.flatdroid.settings.LiveSettings
import com.garathon.flatdroid.setup.SetupController
import com.garathon.flatdroid.viewer.profiler.ProfilerOverlay
import com.garathon.flatdroid.viewer.profiler.ProfilerView
import com.garathon.flatdroid.ui.theme.motion
import androidx.compose.animation.core.spring

/**
 * The running session's screen, full screen under a slim bar (back to the app list, the soft
 * keyboard, close the focused window, stop the app), with an extra keys row above the keyboard.
 * Android's Back goes to the app, as its own back. Leaving (the bar's back, Home) keeps the session
 * and its connection; it closes itself when the session ends. Rotation doesn't recreate it (manifest).
 */
@OptIn(ExperimentalLayoutApi::class)
class ViewerActivity : ComponentActivity() {
    private lateinit var view: ViewerView

    /**
     * The viewer over the surface its frames are shown on, without being drawn by the app (Android
     * 10 and later, see [NativeFrames]); the surface lies under the window, which leaves a hole for it.
     */
    private fun frameHolder(): View {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return view
        val surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit

            // Nothing drawn into the surface itself: where no frame covers it, Android's own black
            // background for it shows, a plain colour the compositor fills without another buffer.
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = view.surfaceChanged(surface)

            override fun surfaceDestroyed(holder: SurfaceHolder) = view.surfaceChanged(null)
        })
        return FrameLayout(this).apply {
            addView(surface)
            addView(view)
        }
    }

    /** Opened again from an app's notification: its default action goes to the app. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        AndroidNotifications.deliver(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Opened from an app's notification: its default action goes to the app.
        if (savedInstanceState == null) AndroidNotifications.deliver(intent)
        val session = SessionController.ui.value.state as? SessionState.Running
        val socket = session?.socket
        if (socket == null) {
            finish()
            return
        }
        shareClipboard = session.shareClipboard
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        followHideScreen()
        view = ViewerView(this, ViewerConnection).apply {
            followPercent = session.followPercent
            fitAboveCover = session.fitAboveKeyboard
            // Wayland has no server option for it: the app's copies stop here. Android's text
            // reaches the app only with the setting too, whatever the display server would do.
            if (session.shareClipboard) {
                onClipboard = ::copiedInApp
                onClipboardRequested = ::androidClipboardText
                onImageCopied = ::imageCopiedInApp
                onImageRequested = ::androidClipboardImage
                onBeforePaste = ::offerNewerClipboard
            }
            // A keyboard pasting what is on Android's clipboard: the app pastes it itself, at once.
            onLongText = { text ->
                if (session.shareClipboard && androidClipboardText() == text) keys.chord(Keysyms.PASTE)
                else Toast.makeText(this@ViewerActivity, R.string.viewer_text_too_long, Toast.LENGTH_LONG).show()
            }
            onThreeFingerTap = {
                val shown = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                showKeyboard(!shown)
            }
            onClosed = { error ->
                if (error != null) Toast.makeText(this@ViewerActivity, getString(R.string.viewer_disconnected, error), Toast.LENGTH_LONG).show()
                finish()
            }
        }
        setContent {
            FlatdroidTheme {
                val keyboardShown = WindowInsets.isImeVisible
                // The keyboard's height changes every frame while it moves: read only while laying
                // out (never composing), so the row and the frame keep up with it.
                val ime = WindowInsets.ime
                val rowHeight = with(LocalDensity.current) { (EXTRA_KEY_HEIGHT * EXTRA_KEYS.size).roundToPx() }
                // A long press on the keyboard button shows or hides the extra keys: on their own
                // without the keyboard, or above it while it is out (each remembered apart). The row
                // slides; read while laying out, like the keyboard.
                var keysAlone by rememberSaveable { mutableStateOf(false) }
                var keysWithKeyboard by rememberSaveable { mutableStateOf(true) }
                val slide = motion(spring(visibilityThreshold = 1))
                val keysAloneOffset = animateIntAsState(if (keysAlone) 0 else rowHeight, slide, label = "extra keys")
                val keysWithKeyboardOffset = animateIntAsState(if (keysWithKeyboard) 0 else rowHeight, slide, label = "extra keys with keyboard")
                var confirmStop by rememberSaveable { mutableStateOf(false) }
                val noWindow by remember {
                    SessionController.ui.map { (it.state as? SessionState.Running)?.noWindow == true }.distinctUntilChanged()
                }.collectAsState(false)
                // The profiler's button (a developer setting) steps through what it shows, kept for the next viewer.
                val user by LiveSettings.user.collectAsState()
                val showsProfiler = user?.showsProfiler == true
                // Read once: from then on the button sets it (and saves it).
                var profilerView by remember { mutableStateOf(user?.profilerView ?: ProfilerView.OFF) }
                val opening by remember {
                    SessionController.ui.map { (it.state as? SessionState.Running)?.opening == true }.distinctUntilChanged()
                }.collectAsState(false)
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        TopBar(
                            keyboardShown = keyboardShown,
                            onToggleKeys = { if (keyboardShown) keysWithKeyboard = !keysWithKeyboard else keysAlone = !keysAlone },
                            onStop = { confirmStop = true },
                            profiler = profilerView.takeIf { showsProfiler },
                            onProfiler = {
                                profilerView = profilerView.next
                                saveProfilerView(profilerView)
                            },
                        )
                        // The keyboard and the extra keys lie over the screen, which stays as it was.
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            AndroidView(factory = { frameHolder() }, modifier = Modifier.fillMaxSize().clipToBounds())
                            // Paused before its first window: the card asks instead of the spinner.
                            if (opening && !noWindow) Opening(Modifier.align(Alignment.Center))
                            if (noWindow) NoWindowCard(onStop = { SessionService.stop(this@ViewerActivity) }, Modifier.align(Alignment.Center))
                            if (showsProfiler) ProfilerOverlay(profilerView, ViewerConnection::takeCounts, Modifier.align(Alignment.TopStart))
                        }
                    }
                    if (confirmStop) StopDialog(onDismiss = { confirmStop = false })
                    // Above the extra keys and the keyboard, whichever is out.
                    LinkBar(
                        Modifier.align(Alignment.BottomCenter).imePadding().offset {
                            val keys = if (ime.getBottom(this) > 0) keysWithKeyboardOffset.value else keysAloneOffset.value
                            IntOffset(0, keys - rowHeight)
                        },
                    )
                    // Always there: above the keyboard while it is shown, sliding below the screen as it closes.
                    ExtraKeys(
                        Modifier.align(Alignment.BottomCenter).imePadding()
                            .offset {
                                val keyboard = ime.getBottom(this)
                                // With the keyboard: above it (sliding with it), unless hidden there, then behind it.
                                val withKeyboard = minOf((rowHeight - keyboard).coerceAtLeast(0), keysAloneOffset.value)
                                IntOffset(0, if (keyboard > 0) maxOf(withKeyboard, keysWithKeyboardOffset.value) else keysAloneOffset.value)
                            }
                            // The row's top is the top of all that covers the screen (the keyboard is below
                            // it, or above it when the row is hidden behind it): not asked for or copied.
                            .onGloballyPositioned { row ->
                                view.getLocationInWindow(viewLocation)
                                view.setCovered(viewLocation[1] + view.height - row.positionInWindow().y.roundToInt())
                            },
                    )
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = view.keys.chord(Keysyms.BACK)
        })
        view.requestFocus()
        ViewerConnection.attach(view)
        DisplayRefresh.ask(window, this, session.frameRate)
        ViewerConnection.open(this, socket, cacheDir, session.waylandSocket, session.shareClipboard, session.outputRefresh, session.appId, session.maximizeNewWindows, session.frameRate)
        appLabel = if (session.appId == AlpineShell.ID) getString(R.string.alpine_shell) else session.appId
        if (session.appId != AlpineShell.ID) lifecycleScope.launch(Dispatchers.IO) {
            InstalledApps(applicationContext).name(session.appId)?.let { name -> withContext(Dispatchers.Main) { appLabel = name } }
        }
        // On only while the app holds an inhibit (a video, a presentation); else Android's timeout.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                SessionController.keepScreenOn.collect { on ->
                    if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                SessionController.ui.collect { ui ->
                    if ((ui.state as? SessionState.Running)?.socket != socket) finish()
                }
            }
        }
    }

    @Composable
    private fun TopBar(keyboardShown: Boolean, onToggleKeys: () -> Unit, onStop: () -> Unit, profiler: ProfilerView?, onProfiler: () -> Unit) {
        // Flatdroid's background, as its other screens' top bars, so leaving for the list doesn't change it.
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                    .height(ViewerSize.BAR_HEIGHT_DP.dp),
            ) {
                IconButton(onClick = ::backToList, modifier = NO_KEY_FOCUS) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                }
                Text(
                    appLabel,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (profiler != null) {
                    IconButton(onClick = onProfiler, modifier = NO_KEY_FOCUS) {
                        Icon(
                            Icons.Filled.Speed, contentDescription = stringResource(R.string.viewer_profiler),
                            tint = if (profiler == ProfilerView.OFF) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                // Tap: the Android keyboard (with the extra keys above it); hold: the extra keys alone.
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = NO_KEY_FOCUS
                        .size(48.dp)
                        .clip(CircleShape)
                        .combinedClickable(
                            onClickLabel = stringResource(R.string.viewer_keyboard),
                            onLongClickLabel = stringResource(R.string.viewer_extra_keys),
                            onLongClick = onToggleKeys,
                            onClick = { showKeyboard(!keyboardShown) },
                        ),
                ) {
                    Icon(Icons.Filled.Keyboard, contentDescription = stringResource(R.string.viewer_keyboard))
                }
                IconButton(onClick = ::closeWindow, modifier = NO_KEY_FOCUS) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.viewer_close_window))
                }
                IconButton(onClick = onStop, modifier = NO_KEY_FOCUS) {
                    Icon(Icons.Filled.PowerSettingsNew, contentDescription = stringResource(R.string.session_stop))
                }
            }
        }
    }

    /** Saved as the user's settings (read again, so nothing else changed meanwhile is lost). */
    private fun saveProfilerView(view: ProfilerView) {
        val store = SetupController.settings(applicationContext)
        // One at a time, so quick taps are saved in their order.
        lifecycleScope.launch(SETTINGS_WRITES) {
            runCatching { store.load()?.let { if (it.profilerView != view) store.save(it.copy(profilerView = view)) } }
                .onFailure { DebugLog.w { "Viewer: the profiler's view not saved: $it" } }
        }
    }

    @Composable
    private fun StopDialog(onDismiss: () -> Unit) {
        FlatdroidAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.viewer_stop_title, appLabel)) },
            text = { Text(stringResource(R.string.viewer_stop_text)) },
            confirmButton = {
                TextButton(onClick = {
                    onDismiss()
                    SessionService.stop(this)
                }) { Text(stringResource(R.string.session_stop)) }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
        )
    }

    /** Over the empty screen of an app that has not shown its first window yet. */
    @Composable
    private fun Opening(modifier: Modifier) {
        Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BusySpinner(Modifier.size(32.dp))
            Text(stringResource(R.string.viewer_opening, appLabel), style = MaterialTheme.typography.bodyMedium, color = Color.White)
        }
    }

    /**
     * Over the empty screen of an app that was paused for having no window ([HiddenPause.windows]):
     * Resume lets it go on (and wait longer before the next pause), Stop stops it at once.
     */
    @Composable
    private fun NoWindowCard(onStop: () -> Unit, modifier: Modifier) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(16.dp),
            modifier = modifier.padding(24.dp).widthIn(max = 360.dp),
        ) {
            Column(Modifier.padding(20.dp)) {
                Text(stringResource(R.string.no_window_card, appLabel), style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onStop, modifier = NO_KEY_FOCUS) { Text(stringResource(R.string.session_stop)) }
                    TextButton(onClick = HiddenPause::resumeNoWindow, modifier = NO_KEY_FOCUS) { Text(stringResource(R.string.no_window_resume)) }
                }
            }
        }
    }

    /**
     * Asks before what the app wants to open does ([LinkQuestion]): a link's host with the whole
     * address below, or a file's name. The app picks the moment, so Open takes no tap at first (it
     * could have been meant for the app). No answer is a no.
     */
    @Composable
    private fun LinkBar(modifier: Modifier) {
        val asked by LinkQuestion.asked.collectAsState()
        val link = asked ?: return
        var ready by remember(link) { mutableStateOf(false) }
        LaunchedEffect(link) {
            delay(LINK_READY_MS)
            ready = true
            delay(LINK_SHOWN_MS)
            LinkQuestion.done(link)
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(12.dp),
            shadowElevation = 6.dp,
            modifier = modifier.padding(12.dp).widthIn(max = 560.dp).fillMaxWidth(),
        ) {
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                    Text(stringResource(R.string.link_question, link.title), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    link.address?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                TextButton(onClick = { openLink(link) }, enabled = ready, modifier = NO_KEY_FOCUS) {
                    Text(stringResource(R.string.link_open))
                }
                IconButton(onClick = { LinkQuestion.done(link) }, modifier = NO_KEY_FOCUS) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.link_dismiss))
                }
            }
        }
    }

    private fun openLink(link: LinkQuestion.Link) {
        LinkQuestion.done(link)
        try {
            startActivity(link.target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.link_no_app, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.link_no_app, Toast.LENGTH_SHORT).show()
        }
    }

    /** The app's ID until its name has been read. */
    private var appLabel by mutableStateOf("")

    private val viewLocation = IntArray(2)

    /**
     * Keys a phone keyboard lacks, in two rows above it while it is shown, the arrows where a
     * keyboard has them. Shift, Ctrl and Alt hold for the next key (highlighted until then); the
     * others are held as long as they are touched, so X repeats them.
     */
    @Composable
    private fun ExtraKeys(modifier: Modifier) {
        var latches by remember { mutableIntStateOf(0) }
        DisposableEffect(Unit) {
            view.keys.onLatchChanged = { latches++ }
            onDispose { view.keys.onLatchChanged = null }
        }
        // Read here and passed down, so a latch set or released (also by a typed key) redraws the keys.
        val latched = latches.let { EXTRA_KEYS.flatten().map { it.second }.filter { Keysyms.isModifier(it) && view.keys.isLatched(it) }.toSet() }
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = modifier.fillMaxWidth()) {
            Column {
                for (row in EXTRA_KEYS) {
                    Row(Modifier.fillMaxWidth().height(EXTRA_KEY_HEIGHT)) {
                        for ((label, keysym) in row) {
                            ExtraKey(label, keysym, latched = keysym in latched, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    /**
     * A key: pressed when the finger lifts (a modifier then latched for the next key), or once held
     * [HOLD_MS] (then repeating while held; a modifier held for the keys pressed meanwhile). A touch
     * that leaves the key or is taken by Android first (a swipe up from the screen's edge to show
     * its bars or go home starts on the keys) presses nothing. Every key works the same, wherever it is.
     */
    @Composable
    private fun ExtraKey(label: String, keysym: Int, latched: Boolean, modifier: Modifier) {
        val latchable = Keysyms.isModifier(keysym)
        var pressed by remember { mutableStateOf(false) }
        // A quick tap lifts within a frame or two: the highlight stays a little longer, so every tap shows.
        val unpressScope = rememberCoroutineScope()
        var unpress by remember { mutableStateOf<Job?>(null) }
        val colors = MaterialTheme.colorScheme
        // Latched (Shift, Ctrl, Alt waiting for the next key) or held under the finger.
        val background = when {
            latched -> colors.primaryContainer
            pressed -> colors.surfaceContainerHighest
            else -> Color.Transparent
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = modifier
                .fillMaxHeight()
                .padding(2.dp)
                .background(background, RoundedCornerShape(4.dp))
                .pointerInput(keysym) {
                    detectTapGestures(
                        onPress = {
                            unpress?.cancel()
                            pressed = true
                            val pressedAt = SystemClock.uptimeMillis()
                            // Wait for what this is: a tap, a hold, or a touch Android takes (its swipe).
                            val lifted = withTimeoutOrNull(HOLD_MS) { tryAwaitRelease() }
                            if (lifted == false) {
                                // Android took it, or the finger left the key: nothing pressed.
                                pressed = false
                                return@detectTapGestures
                            }
                            if (lifted == true) {
                                // A tap: pressed now, all at once.
                                if (latchable) {
                                    view.keys.hold(keysym)
                                    view.keys.release(keysym, true)
                                } else {
                                    view.keys.tap(keysym)
                                }
                                val shown = SystemClock.uptimeMillis() - pressedAt
                                unpress = unpressScope.launch {
                                    delay(MIN_HIGHLIGHT_MS - shown)
                                    pressed = false
                                }
                                return@detectTapGestures
                            }
                            // Held still: a press like any other from here.
                            if (latchable) {
                                // Held: down for the keys pressed meanwhile; tapped: latched for the next key.
                                view.keys.hold(keysym)
                                var tapped = false
                                try {
                                    tapped = tryAwaitRelease()
                                } finally {
                                    view.keys.release(keysym, tapped)
                                }
                            } else {
                                view.keys.down(keysym)
                                try {
                                    // Xvnc leaves key repeat to the viewer: repeated presses while held, at Android's rates.
                                    coroutineScope {
                                        val repeat = launch {
                                            delay(ViewConfiguration.getKeyRepeatTimeout().toLong())
                                            while (true) {
                                                view.keys.down(keysym)
                                                delay(ViewConfiguration.getKeyRepeatDelay().toLong())
                                            }
                                        }
                                        tryAwaitRelease()
                                        repeat.cancel()
                                    }
                                } finally {
                                    view.keys.up(keysym)
                                }
                            }
                            pressed = false
                        },
                    )
                },
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = if (latched) colors.onPrimaryContainer else colors.primary)
        }
    }

    /** Shows or hides the soft keyboard, typing into the viewer. */
    private fun showKeyboard(show: Boolean) {
        view.requestFocus()
        val controller = WindowCompat.getInsetsController(window, view)
        if (show) controller.show(WindowInsetsCompat.Type.ime()) else controller.hide(WindowInsetsCompat.Type.ime())
    }

    /** Flatdroid's app list; the session keeps running. */
    private fun backToList() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    /** Alt+F4, which Openbox's and labwc's configurations bind to closing the focused window. */
    private fun closeWindow() {
        ViewerConnection.key(true, KEY_ALT)
        ViewerConnection.key(true, KEY_F4)
        ViewerConnection.key(false, KEY_F4)
        ViewerConnection.key(false, KEY_ALT)
    }

    override fun onStart() {
        super.onStart()
        if (!::view.isInitialized) return
        ViewerConnection.shown(view, true)
        LinkQuestion.canAsk = true
        clipboard.addPrimaryClipChangedListener(clipChanged)
    }

    override fun onStop() {
        LinkQuestion.canAsk = false
        if (::view.isInitialized) {
            ViewerConnection.shown(view, false)
            clipboard.removePrimaryClipChangedListener(clipChanged)
        }
        super.onStop()
    }

    // ---- Clipboard: the app's copies go to Android's; Android's text or image goes to the app only when it pastes.

    private val clipboard by lazy { getSystemService(ClipboardManager::class.java) }
    /** The session shares the clipboard ([SessionState.Running.shareClipboard]). */
    private var shareClipboard = false
    private val clipChanged = ClipboardManager.OnPrimaryClipChangedListener { offerClipboard() }
    /** When the clip last offered to the app was made, so it is offered once. */
    private var offeredClip = NO_CLIP
    /** The text the app copied last, while its copy is what it pastes: null once Android's text was offered since. */
    private var appCopy: String? = null
    /** The app's copy didn't fit on Android's clipboard: the clip Android had then, which is older. */
    private var clipBeforeLostCopy = NO_CLIP

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android tells only the focused app about its clipboard (and only that it holds text, without reading it).
        if (hasFocus && ::view.isInitialized) offerClipboard()
    }

    /**
     * Tells the app there is new text or an image on Android's clipboard (text first, when a clip
     * has both), without reading it.
     */
    private fun offerClipboard() {
        if (!shareClipboard) return
        val description = clipboard.primaryClipDescription ?: return
        val imageTypes = if (description.hasMimeType("text/*")) null
        else ImageTypes.offered((0 until description.mimeTypeCount).map(description::getMimeType)) ?: return
        // The app's own copy, which it needn't be offered (another app's before it is).
        if (description.extras?.getString(OWN_CLIP) == ViewerConnection.clipMark) return
        val made = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) description.timestamp else NO_CLIP
        if (made != NO_CLIP && made == offeredClip) return
        offeredClip = made
        appCopy = null
        ViewerConnection.announceClipboard(imageTypes)
    }

    /**
     * The app pastes by key while its own copy is what it would get: Android's text, read now, goes
     * to it first if it isn't that copy. Android doesn't always say its clipboard changed (a clip
     * from outside Android, as a host's clipboard, can come only when read).
     */
    private fun offerNewerClipboard() {
        val copy = appCopy ?: return
        if (!shareClipboard) return
        val made = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) clipboard.primaryClipDescription?.timestamp ?: NO_CLIP else NO_CLIP
        if (clipBeforeLostCopy != NO_CLIP && made == clipBeforeLostCopy) return
        val text = androidClipboardText() ?: return
        if (text == copy) return
        appCopy = null
        offeredClip = made
        DebugLog.i("Viewer: Android's newer text offered before a paste")
        ViewerConnection.announceClipboard()
    }

    /**
     * The app pastes: Android's clipboard is read now, and only now. Only the text in the clip: one
     * behind an address could be of any size, or a file of Flatdroid's own, and would be read here
     * on the main thread.
     */
    private fun androidClipboardText(): String? =
        clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()

    /** The app pastes an image: the address of Android's, read now, and only now; null if the clip is no image. */
    private fun androidClipboardImage(): Uri? {
        val clip = clipboard.primaryClip?.takeIf { it.itemCount > 0 } ?: return null
        if (clip.description.hasMimeType("text/*") || !clip.description.hasMimeType("image/*")) return null
        return clip.getItemAt(0).uri
    }

    /** The app copied an image, kept at [uri]; null: it was too large. */
    private fun imageCopiedInApp(uri: Uri?) {
        appCopy = null
        clipBeforeLostCopy = NO_CLIP
        if (uri == null) {
            Toast.makeText(this, R.string.viewer_image_too_large, Toast.LENGTH_LONG).show()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) clipBeforeLostCopy = clipboard.primaryClipDescription?.timestamp ?: NO_CLIP
            return
        }
        try {
            clipboard.setPrimaryClip(own(ClipData.newUri(contentResolver, appLabel, uri)))
        } catch (_: RuntimeException) {
            return
        }
    }

    /** [clip], marked as this session's own copy. */
    private fun own(clip: ClipData) = clip.apply { description.extras = PersistableBundle().apply { putString(OWN_CLIP, ViewerConnection.clipMark) } }

    private fun copiedInApp(text: String) {
        appCopy = text
        clipBeforeLostCopy = NO_CLIP
        try {
            clipboard.setPrimaryClip(own(ClipData.newPlainText(appLabel, text)))
        } catch (_: RuntimeException) {
            // Android takes about 1 MB at most through its clipboard.
            Toast.makeText(this, R.string.viewer_copy_too_large, Toast.LENGTH_LONG).show()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) clipBeforeLostCopy = clipboard.primaryClipDescription?.timestamp ?: NO_CLIP
            return
        }
    }

    override fun onDestroy() {
        if (::view.isInitialized) ViewerConnection.detach(view)
        super.onDestroy()
    }

    private companion object {
        const val NO_CLIP = -1L
        /** Holds [ViewerConnection.clipMark] in the description of a clip the app copied. */
        const val OWN_CLIP = "com.garathon.flatdroid.own"

        /** The profiler's view is saved through this, one write at a time. */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val SETTINGS_WRITES = Dispatchers.IO.limitedParallelism(1)
        /** Before the link bar's Open takes a tap, and how long the bar then waits for one. */
        const val LINK_READY_MS = 600L
        const val LINK_SHOWN_MS = 12_000L

        const val KEY_ALT = Keysyms.ALT_L
        const val KEY_F4 = Keysyms.F1 + 3

        val EXTRA_KEY_HEIGHT = 40.dp

        /** How long an extra key waits, held, before it presses (Android takes a swipe well before). */
        const val HOLD_MS = 150L

        /** The shortest a tapped extra key shows as pressed. */
        const val MIN_HIGHLIGHT_MS = 120L

        /** The bar's buttons never take key focus: every key goes to the app (Enter would press a focused button). */
        val NO_KEY_FOCUS = Modifier.focusProperties { canFocus = false }

        /** The extra keys: two rows of key caps (not translated) and their keysyms. */
        val EXTRA_KEYS = listOf(
            listOf(
                "Esc" to Keysyms.ESCAPE, "Shift" to Keysyms.SHIFT_L, "Del" to Keysyms.DELETE,
                "Home" to Keysyms.HOME, "↑" to Keysyms.UP, "End" to Keysyms.END, "PgUp" to Keysyms.PAGE_UP,
            ),
            listOf(
                "Tab" to Keysyms.TAB, "Ctrl" to Keysyms.CONTROL_L, "Alt" to Keysyms.ALT_L,
                "←" to Keysyms.LEFT, "↓" to Keysyms.DOWN, "→" to Keysyms.RIGHT, "PgDn" to Keysyms.PAGE_DOWN,
            ),
        )
    }
}
