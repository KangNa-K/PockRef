package com.pockref.app

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.DragEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import androidx.core.view.WindowCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pockref.app.data.AppPreferences
import com.pockref.app.data.CrashHandler
import com.pockref.app.data.RecoverySessionManager
import com.pockref.app.data.shouldRestoreBackup
import com.pockref.app.model.SelectionMode
import com.pockref.app.model.isCanvasOpen
import com.pockref.app.model.isGlbDocument
import com.pockref.app.spen.SpenButtonDetector
import com.pockref.app.spen.SpenMotionEventBridge
import com.pockref.app.ui.PockRefAction
import android.view.KeyEvent
import com.pockref.app.ui.CanvasShortcut
import com.pockref.app.ui.PockRefApp
import com.pockref.app.ui.PockRefViewModel
import com.pockref.app.ui.isPurSceneFileName
import com.pockref.app.ui.theme.PockRefTheme

class MainActivity : ComponentActivity() {

    private val viewModel: PockRefViewModel by viewModels()
    private var handleShortcut: ((CanvasShortcut) -> Boolean)? = null
    private val consumedKeys = mutableSetOf<Int>()

    // ComponentActivity marks this callback as library-group restricted even
    // though overriding it and forwarding to super is the documented Activity
    // input path. Keep the suppression local to this required bridge.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP && consumedKeys.remove(code)) return true
        if (event.action != KeyEvent.ACTION_DOWN || event.isCanceled) return super.dispatchKeyEvent(event)
        if (event.repeatCount > 0) return code in consumedKeys || super.dispatchKeyEvent(event)
        consumedKeys.remove(code)
        if (event.isMetaPressed || event.isFunctionPressed || event.isSymPressed ||
            currentFocus?.onCheckIsTextEditor() == true
        ) return super.dispatchKeyEvent(event)

        val mask = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON
        val modifiers = event.modifiers and mask
        val shortcut = CanvasShortcut.match(code, modifiers) ?: return super.dispatchKeyEvent(event)
        val dispatchToFocusFirst = modifiers == 0 && when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
            else -> false
        }
        if (dispatchToFocusFirst && super.dispatchKeyEvent(event)) return true
        if (handleShortcut?.invoke(shortcut) != true) {
            return !dispatchToFocusFirst && super.dispatchKeyEvent(event)
        }
        consumedKeys.add(code)
        return true
    }

    private lateinit var recoverySessionManager: RecoverySessionManager

    /**
     * Full-screen S Pen input bridge. The floating window owns
     * a separate bridge because it receives a separate window's
     * events, but both hosts dispatch through [dispatchSpenEvent].
     */
    private lateinit var spenInputBridge: SpenMotionEventBridge
    private var awaitingOverlayPermission: Boolean = false

    /**
     * S Pen side-button touch hook. The system dispatches
     * `ACTION_DOWN` / `ACTION_MOVE` / `ACTION_UP` to this
     * Activity while its full-screen window owns the input.
     * The event then flows through to Compose unchanged.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::spenInputBridge.isInitialized) {
            spenInputBridge.onMotionEvent(event)
        }
        return super.dispatchTouchEvent(event)
    }

    /**
     * S Pen side-button hover hook. Samsung S Pen reports
     * `ACTION_HOVER_MOVE` / `ACTION_HOVER_ENTER` /
     * `ACTION_HOVER_EXIT` with the same `buttonState` field
     * as touch events. `dispatchGenericMotionEvent` is the
     * framework entry point for these; reading
     * [MotionEvent.getButtonState] here catches the side
     * button while the pen tip is NEAR the screen but not
     * touching. Without this hook, the user has to make
     * contact with the screen to register a button press,
     * which kills the "hover-and-trigger-toolbar" UX.
     *
     * `dispatchGenericMotionEvent` is called by the framework
     * for every generic motion event the Activity receives
     * — touch, hover, trackball, etc. — and `return
     * super.dispatchGenericMotionEvent(event)` forwards the
     * event unchanged to the Compose pointer chain (which
     * ignores hover events for non-stylus sources but still
     * does the right thing for stylus hover, e.g. the
     * magnifier overlay).
     */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (::spenInputBridge.isInitialized) {
            spenInputBridge.onMotionEvent(event)
        }
        return super.dispatchGenericMotionEvent(event)
    }

    /**
     * Map a detector edge event to ViewModel actions.
     *
     * The user's spec for the S Pen binding (in either
     * [com.pockref.app.spen.SpenMode]):
     *   - BoxStart → enter BOX mode (rectangle drag)
     *   - BoxEnd   → exit box mode; if 2+ images are
     *                currently selected, fall through to
     *                MULTI (lasso); otherwise fall through to
     *                SINGLE (default tap-to-select).
     *                The "selected count" is read from the
     *                LATEST uiState snapshot at the moment
     *                of the BoxEnd dispatch — same value the
     *                user sees on screen.
     *
     * The Multi / Single detector events (PRESS_AND_HOLD
     * mode only) are emitted by the detector for future
     * re-use (e.g. "tap the S Pen button to enter multi
     * lasso regardless of box selection") and currently
     * silently ignored here.
     */
    private fun dispatchSpenEvent(event: SpenButtonDetector.ButtonEvent) {
        if (viewModel.uiState.value.markupModeActive || viewModel.uiState.value.model3DEdit != null) return
        when (event) {
            SpenButtonDetector.ButtonEvent.BoxStart -> {
                viewModel.onAction(PockRefAction.SetSelectionMode(SelectionMode.BOX))
                viewModel.onAction(PockRefAction.BeginBoxSelect)
            }
            SpenButtonDetector.ButtonEvent.BoxEnd -> {
                // V_NOW: per the user's spec, the post-BoxEnd
                // selection mode depends on how many images
                // the user ended up selecting inside the box.
                // Read the LATEST uiState value (the one
                // reducer wrote to in response to the box
                // commit), not a stale snapshot from
                // detector construction.
                val selectedCount = viewModel.uiState.value
                    .selectedImageIds
                    .size
                val nextMode = if (selectedCount >= 2) {
                    SelectionMode.MULTI
                } else {
                    // 0 or 1 images selected — fall back to
                    // the single-tap baseline.
                    SelectionMode.SINGLE
                }
                viewModel.onAction(PockRefAction.SetSelectionMode(nextMode))
            }
            SpenButtonDetector.ButtonEvent.Multi -> Unit
            SpenButtonDetector.ButtonEvent.Single -> {
                // V_NOW (D3): the DoubleTap mode fires
                // Single alongside BoxEnd as the "I
                // double-tapped to exit, force single
                // selection regardless of box outcome"
                // signal. The caller (us) responds by
                // switching the selection mode back to
                // SINGLE. This OVERRIDES the BoxEnd
                // above's count-based MULTI choice
                // (the user's double-tap is an
                // explicit "I don't want multi"
                // signal). The reducer's
                // SetSelectionMode(SINGLE) cascades
                // through [selectedImageIds] (single-
                // select mode keeps at most 1 image
                // selected) so the canvas visibly
                // collapses any multi-selection down
                // to a single image (or empty if the
                // box didn't hit anything).
                viewModel.onAction(PockRefAction.SetSelectionMode(SelectionMode.SINGLE))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        awaitingOverlayPermission = savedInstanceState?.getBoolean(STATE_AWAITING_OVERLAY_PERMISSION) == true
        // V_NOW (2026-06-16, "启动页导出运行日志" feature):
        // Install the crash handler BEFORE any other init so
        // we catch crashes from enableEdgeToEdge / setContent /
        // Compose initialization onward. Idempotent — a
        // second install is a no-op.
        CrashHandler.install(application)
        recoverySessionManager = RecoverySessionManager(application)
        val previousSessionActive = recoverySessionManager.beginSession()
        enableEdgeToEdge()

        spenInputBridge = SpenMotionEventBridge(
            SpenButtonDetector(
                // V_NOW: gesture mode is read from
                // AppPreferences (default PRESS_AND_HOLD) on
                // every MainActivity onCreate. Changing the mode
                // in the settings panel takes effect on the next
                // MainActivity recreation — not mid-gesture —
                // because the detector is a state machine, not a
                // hot-swappable policy layer. In-flight gestures
                // from the previous mode finish in the old state
                // machine before the swap, which is the safe
                // behavior (no half-state from a hot-swap race).
                mode = AppPreferences(this).spenMode,
                onEvent = ::dispatchSpenEvent,
            ),
        )

        setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            PockRefTheme(themeMode = state.themeMode, frostedGlassEnabled = state.frostedGlassEnabled) {
                val backdrop = if (state.isCanvasOpen) state.backgroundColor else MaterialTheme.colorScheme.background
                val lightBackdrop = backdrop.luminance() > 0.18f
                LaunchedEffect(lightBackdrop) {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = lightBackdrop
                        isAppearanceLightNavigationBars = lightBackdrop
                    }
                }
                PockRefApp(
                    registerShortcutHandler = { handleShortcut = it },
                    state = state,
                    updateController = viewModel.appUpdateController,
                    onAction = viewModel::onAction,
                    imageLazyLoader = viewModel.imageLazyLoader,
                    imageDecoder = viewModel.imageDecoder,
                    coreRuntime = viewModel.coreCoordinator.runtime,
                    errorsFlow = viewModel.errors,
                    onEnterFloatingWindow = ::enterFloatingWindow,
                    // V_NOW (2026-06-16): bridge the
                    // [LogExportFab] click to
                    // [PockRefViewModel.startLogExport].
                    onStartLogExport = viewModel::startLogExport,
                    exportInProgressFlow = viewModel.logExportInProgress,
                )
            }
        }

        window.decorView.setOnDragListener(dragListener)
        val shouldRecover = viewModel.hasUpdateRecovery() ||
            shouldRestoreBackup(
                previousSessionActive, hasExternalOpenRequest = false, alreadyChecked = savedInstanceState != null,
            )
        if (!handleOpenIntent(intent, restoreBeforeModelImport = shouldRecover) && shouldRecover) {
            viewModel.restorePreviousSessionIfAvailable()
        }
    }

    /**
     * Start the interactive system overlay rather than Android PiP. PiP routes
     * touch input through the system media-controls layer on Samsung devices;
     * the overlay remains focusable and therefore keeps the existing canvas
     * gestures, controls, and text input interactive.
     */
    private fun enterFloatingWindow() {
        if (!Settings.canDrawOverlays(this)) {
            awaitingOverlayPermission = true
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        "package:$packageName".toUri(),
                    ),
                )
            } catch (error: RuntimeException) {
                awaitingOverlayPermission = false
                Log.w(TAG, "Unable to open overlay permission settings", error)
                Toast.makeText(this, "无法打开悬浮窗权限设置", Toast.LENGTH_SHORT).show()
            }
            return
        }
        FloatingWindowService.launch(
            activity = this,
            viewModel = viewModel,
            spenMode = spenInputBridge.mode,
            onSpenEvent = ::dispatchSpenEvent,
        )
        moveTaskToBack(true)
    }

    override fun onResume() {
        super.onResume()
        viewModel.onUpdateForeground()
        if (!awaitingOverlayPermission) return
        awaitingOverlayPermission = false
        if (Settings.canDrawOverlays(this)) {
            FloatingWindowService.launch(
                activity = this,
                viewModel = viewModel,
                spenMode = spenInputBridge.mode,
                onSpenEvent = ::dispatchSpenEvent,
            )
            moveTaskToBack(true)
        }
    }

    override fun onPause() {
        super.onPause()
        viewModel.appUpdateController.onBackground()
        if (::spenInputBridge.isInitialized) {
            spenInputBridge.cancel()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_AWAITING_OVERLAY_PERMISSION, awaitingOverlayPermission)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOpenIntent(intent)
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations && ::recoverySessionManager.isInitialized) {
            viewModel.endRecoverySession()
        }
        super.onDestroy()
    }

    /**
     * V_NOW: window-blur → unified menu collapse.
     *
     * Fires every time the window's focus state changes (the
     * framework contract — see [android.app.Activity.onWindowFocusChanged]
     * KDoc). We care about the *loses-focus* edge:
     *
     *   - System status-bar pulled down
     *   - A dialog / permission prompt / notification shade
     *     drawn on top
     *   - Recent-apps switcher or split-screen another-app
     *     entering focus
     *   - S Pen button triggered the system air-command
     *
     * all surface to the user as "the software lost focus",
     * and our spec is that the 3 floating menu bars (top
     * toolbar / selection floating toolbar / bottom-right
     * action panel) all collapse so that "失焦期间软件内
     * 无任何活跃菜单栏". The single
     * [PockRefAction.SetMenuBarsCollapsed] reducer handles
     * all 3 collapses atomically (one `state.copy(...)` in
     * one StateFlow update), so the user can't observe an
     * intermediate frame where 2 of 3 are still open.
     *
     * On the *gains-focus* edge we deliberately do NOT
     * dispatch anything — the spec is "聚焦时不主动恢复
     * 菜单栏(保留失焦前用户状态)". The chrome stays
     * collapsed until the user manually re-opens it. This
     * matches the "no surprises after a stray notification"
     * UX contract: the user always comes back to a clean
     * canvas + just-the-FAB state, never to a stale
     * half-open menu.
     *
     * Dispatching the action via [viewModel] (not via a
     * `setContent { ... }` lambda) means the order is
     * deterministic relative to any in-flight UI gestures
     * — the VM serializes the action on its own
     * single-threaded dispatcher, so no Compose recomposition
     * can interleave between the blur edge and the collapse
     * copy.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            viewModel.onAction(PockRefAction.SetMenuBarsCollapsed)
        } else {
            // V_NOW (focus-restore follow-up): the user
            // spec is "窗口重新聚焦后,菜单栏应恢复为失焦
            // 前用户设定的状态,而非默认全收起或默认全
            // 展开". The reducer reads the snapshot written
            // by the previous collapse copy and writes the
            // pre-blur values back. Idempotent on the initial
            // Activity onCreate focus edge (uiState.menuBarsCollapsed
            // = false → reducer no-ops). The dispatch path is
            // symmetric to the blur branch above — same
            // viewModel-serialized guarantee, no Compose
            // interleave.
            viewModel.onAction(PockRefAction.RestoreMenuBarsOnFocus)
        }
    }

    private fun handleOpenIntent(intent: Intent?, restoreBeforeModelImport: Boolean = false): Boolean {
        val action = intent?.action ?: return false
        val uri: Uri? = when (action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            else -> null
        }
        if (uri == null) return false
        val resolverMime = runCatching { contentResolver.getType(uri) }.getOrNull()
        val name = viewModel.queryDisplayNameSync(uri) ?: uri.lastPathSegment
        if (isGlbDocument(name, intent.type) || isGlbDocument(name, resolverMime)) {
            if (restoreBeforeModelImport) viewModel.restorePreviousSessionIfAvailable()
            viewModel.importExternalModel(uri)
            return true
        }
        val isPurView = action == Intent.ACTION_VIEW && (intent.type == null || intent.type == "*/*" ||
            intent.type.equals("application/octet-stream", ignoreCase = true))
        if (isPurSceneFileName(name) || isPurSceneFileName(uri.lastPathSegment) || isPurView) {
            viewModel.onAction(PockRefAction.OpenRecentScene(uri.toString()))
            return true
        }
        if (action == Intent.ACTION_SEND) viewModel.reportError("分享的文件不是 .glb 模型或 .pur 画板")
        return false
    }

    private val dragListener = View.OnDragListener { _, event ->
        when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                val mimeTypes = event.clipDescription?.let { desc ->
                    (0 until desc.mimeTypeCount).map { desc.getMimeType(it) }
                } ?: emptyList()
                viewModel.uiState.value.model3DEdit == null && mimeTypes.any {
                    it.startsWith("image/") || it == com.pockref.app.model.GLB_MIME_TYPE ||
                        it == "application/octet-stream"
                }
            }
            DragEvent.ACTION_DRAG_ENTERED -> {
                viewModel.onAction(PockRefAction.SetDragOver(true))
                true
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                viewModel.onAction(PockRefAction.SetDragOver(false))
                true
            }
            DragEvent.ACTION_DRAG_ENDED -> {
                viewModel.onAction(PockRefAction.SetDragOver(false))
                true
            }
            DragEvent.ACTION_DROP -> {
                val clipData = event.clipData ?: return@OnDragListener false
                val permission = requestDragAndDropPermissions(event)
                val uris = mutableListOf<Uri>()
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i).uri?.let { uris.add(it) }
                }
                if (uris.isNotEmpty()) {
                    viewModel.onAction(PockRefAction.DropImages(uris, permission, androidx.compose.ui.geometry.Offset(event.x, event.y)))
                } else {
                    permission?.release()
                }
                viewModel.onAction(PockRefAction.SetDragOver(false))
                uris.isNotEmpty()
            }
            else -> false
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val STATE_AWAITING_OVERLAY_PERMISSION = "awaitingOverlayPermission"

        /**
         * V_NOW: MIME type for the app's native `.pur` scene
         * format. Declared in [AndroidManifest.xml] as the
         * third intent filter (after `application/octet-stream`
         * and the `star slash star` catch-all for backward
         * compat) so PockRef is registered as a handler for
         * this MIME. File managers that show a "Open with"
         * picker use the URI's MIME type as the filter key;
         * with this MIME, tapping a .pur file in a file
         * manager will surface PockRef in the picker (and,
         * after the user picks it once, the system remembers
         * it as the default for this MIME).
         *
         * The `application/x-` prefix is the de-facto custom-
         * MIME convention on Android (e.g. F-Droid, KDE
         * Connect, Termux all do this). The full IANA-registered
         * path would be a `vnd.*` subtype, but those require
         * a formal IETF submission which a single-app file
         * format doesn't need. `x-` keeps the registration
         * effort at "write the constant" while still letting
         * the system distinguish PockRef scenes from generic
         * binary blobs.
         *
         * Old .pur files saved with `application/octet-stream`
         * are still openable via the catch-all (any-MIME)
         * filter — the new MIME is additive, not replacing.
         *
         * V_NOW Kotlin gotcha: writing the star-slash-star
         * catch-all MIME literally in a KDoc comment is a
         * parse error because `star slash` is the block-
         * comment terminator. This block had it inside
         * backticks; the lexer still terminates the comment
         * early. Wording the literal as "star slash star" /
         * "(any-MIME)" sidesteps it.
         */
        const val PUR_SCENE_MIME: String = "application/x-pockref-scene"
    }
}
