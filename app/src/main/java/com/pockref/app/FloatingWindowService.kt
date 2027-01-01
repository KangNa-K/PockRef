package com.pockref.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Outline
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Minimize
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Color
import com.pockref.app.ui.dispatchKeyWeave
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.pockref.app.ui.PockRefApp
import com.pockref.app.ui.PockRefAction
import com.pockref.app.ui.PockRefViewModel
import com.pockref.app.ui.theme.PockRefTheme
import com.pockref.app.spen.SpenButtonDetector
import com.pockref.app.spen.SpenMotionEventBridge
import com.pockref.app.spen.SpenMode
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Process-local bridge between the visible Activity and the overlay service.
 *
 * The overlay deliberately renders the same ViewModel instance as MainActivity.
 * This keeps the canvas, undo history, active document, file permissions, and
 * Activity Result registrations intact while the user works in another app.
 */
private object FloatingWindowSession {
    private var activity: MainActivity? = null
    private var viewModel: PockRefViewModel? = null
    private var spenMode: SpenMode? = null
    private var onSpenEvent: ((SpenButtonDetector.ButtonEvent) -> Unit)? = null

    fun attach(
        hostActivity: MainActivity,
        hostViewModel: PockRefViewModel,
        hostSpenMode: SpenMode,
        hostOnSpenEvent: (SpenButtonDetector.ButtonEvent) -> Unit,
    ) {
        activity = hostActivity
        viewModel = hostViewModel
        spenMode = hostSpenMode
        onSpenEvent = hostOnSpenEvent
    }

    fun current(): Host? {
        val currentActivity = activity ?: return null
        val currentViewModel = viewModel ?: return null
        val currentSpenMode = spenMode ?: return null
        val currentOnSpenEvent = onSpenEvent ?: return null
        return Host(
            activity = currentActivity,
            viewModel = currentViewModel,
            spenMode = currentSpenMode,
            onSpenEvent = currentOnSpenEvent,
        )
    }

    fun clear() {
        activity = null
        viewModel = null
        spenMode = null
        onSpenEvent = null
    }

    data class Host(
        val activity: MainActivity,
        val viewModel: PockRefViewModel,
        val spenMode: SpenMode,
        val onSpenEvent: (SpenButtonDetector.ButtonEvent) -> Unit,
    )
}

/** A lifecycle that remains active while MainActivity is backgrounded. */
private class FloatingWindowLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this).apply {
        currentState = Lifecycle.State.RESUMED
    }

    override val lifecycle: Lifecycle
        get() = registry

    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
    }
}

/**
 * Observes overlay-window input before forwarding it unchanged to Compose.
 * Created only in code (never inflated from XML), so it doesn't need the
 * standard `(Context, AttributeSet)` constructors.
 */
@SuppressLint("ViewConstructor")
private class SpenInputFrameLayout(
    context: Context,
    private val dispatchShortcut: (String) -> String?,
    private val onMotionEvent: (MotionEvent) -> Unit,
) : FrameLayout(context) {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        KeyWeaveWindow.open(context, dispatchShortcut)
    }

    override fun onDetachedFromWindow() {
        KeyWeaveWindow.close()
        super.onDetachedFromWindow()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        onMotionEvent(event)
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        onMotionEvent(event)
        return super.dispatchGenericMotionEvent(event)
    }
}

/**
 * A non-focusable [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY] host
 * for PockRef's existing Compose application. Unlike Android PiP, this window
 * receives normal touch input from the canvas and every existing control while
 * leaving hardware-key focus with the app underneath.
 */
class FloatingWindowService : Service() {

    private lateinit var overlayContext: Context
    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var overlayOwner: FloatingWindowLifecycleOwner? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var spenInputBridge: SpenMotionEventBridge? = null
    private var bubbleView: View? = null
    private var bubbleLayoutParams: WindowManager.LayoutParams? = null
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) reattachWindow()
        }
    }
    private var receiverRegistered = false
    private var dragStartBounds: FloatingWindowBounds? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, foregroundNotification())
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                unlockReceiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
        showFloatingWindow()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(unlockReceiver)
            receiverRegistered = false
        }
        spenInputBridge?.reset()
        spenInputBridge = null
        overlayView?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        bubbleView?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        overlayView = null
        bubbleView = null
        overlayOwner?.destroy()
        overlayOwner = null
        layoutParams = null
        bubbleLayoutParams = null
        FloatingWindowSession.current()?.viewModel?.let { viewModel ->
            if (viewModel.uiState.value.model3DEdit?.floatingWindow == true) {
                viewModel.onAction(PockRefAction.CancelModel3DEdit)
            }
        }
        FloatingWindowSession.clear()
        super.onDestroy()
    }

    private fun foregroundNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "悬浮参考图板",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
        } else {
            // Pre-O devices have no notification channels; the channel-less
            // constructor is the only option there.
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("悬浮参考图板正在运行")
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
    }

    private fun reattachWindow() {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val view = overlayView ?: bubbleView ?: return
        val wasBubble = view === bubbleView
        val params = if (wasBubble) bubbleLayoutParams else layoutParams
        if (view.isAttachedToWindow && params != null) {
            try {
                windowManager.updateViewLayout(view, params)
                return
            } catch (error: RuntimeException) {
                Log.w(TAG, "Floating window is no longer registered; recreating it", error)
            }
        }
        runCatching { windowManager.removeViewImmediate(view) }
        if (wasBubble) {
            bubbleView = null
            bubbleLayoutParams = null
        } else {
            overlayView = null
            layoutParams = null
            overlayOwner?.destroy()
            overlayOwner = null
            spenInputBridge?.reset()
            spenInputBridge = null
        }
        try {
            if (wasBubble) showBubble() else showFloatingWindow()
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to restore floating window after unlock", error)
            stopSelf()
        }
    }

    private fun showFloatingWindow() {
        if (overlayView != null) return
        if (bubbleView != null) removeBubble()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val host = FloatingWindowSession.current() ?: run {
            stopSelf()
            return
        }

        initializeWindowEnvironment(host.activity)
        val owner = FloatingWindowLifecycleOwner()
        val params = createLayoutParams()
        val inputBridge = SpenMotionEventBridge(
            SpenButtonDetector(
                mode = host.spenMode,
                onEvent = host.onSpenEvent,
            ),
        )
        var minimalMode by mutableStateOf(preferences().getBoolean(KEY_MINIMAL_MODE, false))
        fun toggleMinimalMode() {
            minimalMode = !minimalMode
            preferences().edit { putBoolean(KEY_MINIMAL_MODE, minimalMode) }
        }
        val view = SpenInputFrameLayout(overlayContext, { id ->
            if (FloatingWindowSession.current()?.viewModel !== host.viewModel) "window_closed"
            else if (id == "window.toggle_minimal") {
                toggleMinimalMode()
                null
            } else host.viewModel.uiState.value.dispatchKeyWeave(id, host.viewModel::onAction)
        }) { event ->
            KeyWeaveWindow.input(event.actionMasked)
            inputBridge.onButtonState(event.buttonState)
        }.apply {
            // The Activity supplies file pickers and back dispatch; this owner
            // keeps composition and gesture handling alive after it is hidden.
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(host.activity)
            setViewTreeSavedStateRegistryOwner(host.activity)
            setViewTreeOnBackPressedDispatcherOwner(host.activity)
            addView(
                // Keep Activity-owned dialogs and result launchers on their
                // original UI context. Only the outer window's ViewRoot and
                // geometry belong to the independent overlay environment.
                ComposeView(host.activity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setContent {
                        val state by host.viewModel.uiState.collectAsState()
                        PockRefTheme(
                            themeMode = state.themeMode,
                            frostedGlassEnabled = state.frostedGlassEnabled,
                        ) {
                            FloatingWindowFrame(
                                viewModel = host.viewModel,
                                state = state,
                                minimalMode = minimalMode,
                                onToggleMinimalMode = ::toggleMinimalMode,
                                onDragStart = ::beginWindowDrag,
                                onDrag = ::dragWindow,
                                onDragEnd = ::finishWindowDrag,
                                onRestoreFullScreen = ::restoreFullScreen,
                                onMinimize = ::minimizeToBubble,
                                onCloseFloatingWindow = ::closeFloatingWindow,
                            )
                        }
                    }
                },
            )
        }

        spenInputBridge = inputBridge
        overlayOwner = owner
        overlayView = view
        layoutParams = params
        windowManager.addView(view, params)
    }

    @SuppressLint("RtlHardcoded")
    private fun createLayoutParams(): WindowManager.LayoutParams {
        val metrics = screenMetrics()
        val topInset = statusBarInsetPx()
        val usableHeight = (metrics.heightPixels - topInset - dp(WINDOW_MARGIN_DP))
            .coerceAtLeast(dp(MIN_WINDOW_HEIGHT_DP))
        val width = savedDimension(
            key = KEY_WIDTH,
            fallback = (metrics.widthPixels * DEFAULT_WINDOW_WIDTH_FRACTION).roundToInt(),
            min = dp(MIN_WINDOW_WIDTH_DP),
            max = (metrics.widthPixels - dp(WINDOW_MARGIN_DP)).coerceAtLeast(dp(MIN_WINDOW_WIDTH_DP)),
        )
        val height = savedDimension(
            key = KEY_HEIGHT,
            fallback = (metrics.heightPixels * DEFAULT_WINDOW_HEIGHT_FRACTION).roundToInt(),
            min = dp(MIN_WINDOW_HEIGHT_DP),
            max = usableHeight,
        )
        val x = preferences().getInt(KEY_X, (metrics.widthPixels - width) / 2)
            .coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0))
        val y = preferences().getInt(KEY_Y, topInset + (usableHeight - height) / 4)
            .coerceIn(topInset, (metrics.heightPixels - dp(WINDOW_MARGIN_DP) - height).coerceAtLeast(topInset))

        return WindowManager.LayoutParams(
            width,
            height,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            // Keep the overlay touchable for its canvas and chrome, but do not
            // let it become the system input-focus window. Without
            // FLAG_NOT_FOCUSABLE, hardware keyboards and other key devices are
            // routed to this overlay; unhandled keys do not fall through to
            // the app underneath. NOT_TOUCH_MODAL still lets the underlying
            // app receive taps outside this window.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // MotionEvent.rawX and LayoutParams.x use physical left-origin coordinates.
            gravity = Gravity.TOP or Gravity.LEFT
            this.x = x
            this.y = y
            // The non-deprecated path is WindowInsets-based IME handling,
            // which the overlay doesn't implement yet; keep the legacy mode.
            softInputMode = @Suppress("DEPRECATION") WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
    }

    private fun beginWindowDrag() {
        val params = layoutParams ?: return
        val metrics = screenMetrics()
        val start = FloatingWindowBounds(params.x, params.y, params.width, params.height)
        val fitted = start.fitWithin(
            metrics.widthPixels,
            statusBarInsetPx(),
            metrics.heightPixels - dp(WINDOW_MARGIN_DP),
        )
        if (fitted != start) {
            updateLayout { layout, _ ->
                layout.x = fitted.x
                layout.y = fitted.y
                layout.width = fitted.width
                layout.height = fitted.height
            }
        }
        dragStartBounds = fitted
    }

    private fun dragWindow(target: FloatingWindowDragTarget, deltaX: Float, deltaY: Float) {
        val start = dragStartBounds ?: return
        updateLayout { params, metrics ->
            val topInset = statusBarInsetPx()
            val screenBottom = metrics.heightPixels - dp(WINDOW_MARGIN_DP)
            val bounds = start.dragged(
                target = target,
                dx = deltaX.roundToInt(),
                dy = deltaY.roundToInt(),
                screenWidth = metrics.widthPixels,
                screenBottom = screenBottom,
                screenTop = topInset,
                minWidth = dp(MIN_WINDOW_WIDTH_DP).coerceAtMost(metrics.widthPixels),
                minHeight = dp(MIN_WINDOW_HEIGHT_DP).coerceAtMost(
                    (screenBottom - topInset).coerceAtLeast(1),
                ),
            )
            params.x = bounds.x
            params.y = bounds.y
            params.width = bounds.width
            params.height = bounds.height
        }
    }

    private fun updateLayout(update: (WindowManager.LayoutParams, DisplayMetrics) -> Unit) {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        update(params, screenMetrics())
        windowManager.updateViewLayout(view, params)
    }

    private fun finishWindowDrag() {
        dragStartBounds = null
        val params = layoutParams ?: return
        preferences().edit {
            putInt(KEY_WIDTH, params.width)
            putInt(KEY_HEIGHT, params.height)
            putInt(KEY_X, params.x)
            putInt(KEY_Y, params.y)
        }
    }

    private fun restoreFullScreen() {
        removeBubble()
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            },
        )
        stopSelf()
    }

    private fun closeFloatingWindow() {
        FloatingWindowSession.current()?.activity?.moveTaskToBack(true)
        stopSelf()
    }

    private fun minimizeToBubble() {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        preferences().edit {
            putInt(KEY_X, params.x)
            putInt(KEY_Y, params.y)
        }
        windowManager.removeViewImmediate(view)
        overlayView = null
        overlayOwner?.destroy()
        overlayOwner = null
        spenInputBridge?.reset()
        spenInputBridge = null
        layoutParams = null
        showBubble()
    }

    @SuppressLint("RtlHardcoded")
    private fun showBubble() {
        if (bubbleView != null) return
        val metrics = screenMetrics()
        val size = dp(BUBBLE_SIZE_DP)
        val topInset = statusBarInsetPx()
        val params = WindowManager.LayoutParams(
            size,
            size,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // The bubble drag also stores LayoutParams.x from rawX, so this must
            // remain anchored to the physical left edge in RTL layouts.
            gravity = Gravity.TOP or Gravity.LEFT
            x = preferences().getInt(
                KEY_BUBBLE_X,
                metrics.widthPixels - size - dp(WINDOW_MARGIN_DP),
            ).coerceIn(0, (metrics.widthPixels - size).coerceAtLeast(0))
            y = preferences().getInt(KEY_BUBBLE_Y, topInset + dp(WINDOW_MARGIN_DP))
                .coerceIn(topInset, (metrics.heightPixels - size).coerceAtLeast(topInset))
        }
        val bubble = ImageView(overlayContext).apply {
            setImageDrawable(applicationInfo.loadIcon(packageManager))
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = null
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            elevation = 0f
            contentDescription = getString(R.string.app_name)
            // Taps arrive via BubbleTouchListener -> performClick(); TalkBack's
            // click action reaches this listener directly.
            setOnClickListener { restoreFromBubble() }
            // Lint cannot see that BubbleTouchListener calls performClick() on tap.
            @Suppress("ClickableViewAccessibility")
            setOnTouchListener(BubbleTouchListener(params))
        }
        bubbleView = bubble
        bubbleLayoutParams = params
        windowManager.addView(bubble, params)
    }

    private fun removeBubble() {
        bubbleView?.let { view -> runCatching { windowManager.removeViewImmediate(view) } }
        bubbleView = null
        bubbleLayoutParams = null
    }

    private fun restoreFromBubble() {
        removeBubble()
        showFloatingWindow()
    }

    private inner class BubbleTouchListener(
        private val params: WindowManager.LayoutParams,
    ) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragged = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragged && hypot(dx.toDouble(), dy.toDouble()) > dp(6)) dragged = true
                    if (dragged) {
                        val metrics = screenMetrics()
                        val topInset = statusBarInsetPx()
                        params.x = (startX + dx.roundToInt())
                            .coerceIn(0, (metrics.widthPixels - params.width).coerceAtLeast(0))
                        params.y = (startY + dy.roundToInt())
                            .coerceIn(topInset, (metrics.heightPixels - params.height).coerceAtLeast(topInset))
                        windowManager.updateViewLayout(view, params)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragged && event.actionMasked == MotionEvent.ACTION_UP) {
                        view.performClick()
                    } else {
                        snapBubbleToNearestEdge(view)
                    }
                    return true
                }
            }
            return true
        }
    }

    private fun snapBubbleToNearestEdge(view: View) {
        val params = bubbleLayoutParams ?: return
        val metrics = screenMetrics()
        params.x = if (params.x + params.width / 2 < metrics.widthPixels / 2) {
            0
        } else {
            (metrics.widthPixels - params.width).coerceAtLeast(0)
        }
        val topInset = statusBarInsetPx()
        params.y = params.y.coerceIn(topInset, (metrics.heightPixels - params.height).coerceAtLeast(topInset))
        windowManager.updateViewLayout(view, params)
        preferences().edit {
            putInt(KEY_BUBBLE_X, params.x)
            putInt(KEY_BUBBLE_Y, params.y)
        }
    }

    private fun statusBarInsetPx(): Int {
        val metricsInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.windowInsets
                .getInsets(android.view.WindowInsets.Type.statusBars()).top
        } else {
            0
        }
        // statusBars() insets are 0 while the bar is hidden and don't exist
        // before API 30, so the framework dimen stays as the floor that keeps
        // the overlay below the status bar (2.2.3 fix).
        @Suppress("InternalInsetResource", "DiscouragedApi")
        val resourceId = overlayContext.resources.getIdentifier("status_bar_height", "dimen", "android")
        val resourceInset = if (resourceId > 0) {
            overlayContext.resources.getDimensionPixelSize(resourceId)
        } else {
            0
        }
        return maxOf(metricsInset, resourceInset)
    }

    private fun savedDimension(key: String, fallback: Int, min: Int, max: Int): Int {
        return preferences().getInt(key, fallback).coerceIn(min, max)
    }

    private fun preferences() = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)

    private fun dp(value: Int): Int = (value * overlayContext.resources.displayMetrics.density).roundToInt()

    private fun initializeWindowEnvironment(activity: MainActivity) {
        if (::overlayContext.isInitialized) return
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay
        } ?: getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val displayContext = createDisplayContext(display)
        // An Activity in system freeform mode carries that task's bounds and
        // compatibility transforms. The overlay's ViewRoot and geometry must
        // use the display's own configuration instead of the task's limits.
        overlayContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else {
            displayContext
        }
        windowManager = overlayContext.getSystemService(WindowManager::class.java)
    }

    private fun screenMetrics(): DisplayMetrics = DisplayMetrics().apply {
        setTo(overlayContext.resources.displayMetrics)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            widthPixels = bounds.width()
            heightPixels = bounds.height()
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(this)
        }
    }

    companion object {
        private const val TAG = "FloatingWindowService"
        private const val NOTIFICATION_CHANNEL_ID = "floating_window"
        private const val NOTIFICATION_ID = 1001
        private const val PREFERENCES_NAME = "pockref_floating_window"
        private const val KEY_MINIMAL_MODE = "minimal_mode"
        private const val KEY_WIDTH = "width"
        private const val KEY_HEIGHT = "height"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"
        private const val KEY_BUBBLE_X = "bubble_x"
        private const val KEY_BUBBLE_Y = "bubble_y"
        private const val BUBBLE_SIZE_DP = 56
        private const val MIN_WINDOW_WIDTH_DP = 180
        private const val MIN_WINDOW_HEIGHT_DP = 220
        private const val WINDOW_MARGIN_DP = 16
        private const val DEFAULT_WINDOW_WIDTH_FRACTION = 0.68f
        private const val DEFAULT_WINDOW_HEIGHT_FRACTION = 0.62f

        fun launch(
            activity: MainActivity,
            viewModel: PockRefViewModel,
            spenMode: SpenMode,
            onSpenEvent: (SpenButtonDetector.ButtonEvent) -> Unit,
        ) {
            FloatingWindowSession.attach(activity, viewModel, spenMode, onSpenEvent)
            ContextCompat.startForegroundService(
                activity,
                Intent(activity, FloatingWindowService::class.java),
            )
        }
    }
}

private class FloatingWindowTouchState {
    var downX = 0f
    var downY = 0f
    var dragging = false
    var cancelled = false
}

// Screen coordinates and a frozen window rectangle prevent feedback/jitter when
// the top or left edge moves underneath the finger during the same gesture.
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Modifier.floatingWindowHandleGesture(
    onDragStart: () -> Unit,
    onDrag: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onTap: () -> Unit = {},
): Modifier {
    val touch = remember { FloatingWindowTouchState() }
    val slop = LocalViewConfiguration.current.touchSlop
    return pointerInteropFilter { event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touch.downX = event.rawX
                touch.downY = event.rawY
                touch.dragging = false
                touch.cancelled = false
                onDragStart()
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                touch.cancelled = true
                onDragEnd()
            }
            MotionEvent.ACTION_MOVE -> if (!touch.cancelled) {
                val dx = event.rawX - touch.downX
                val dy = event.rawY - touch.downY
                if (hypot(dx.toDouble(), dy.toDouble()) > slop) touch.dragging = true
                if (touch.dragging) onDrag(dx, dy)
            }
            MotionEvent.ACTION_UP -> {
                onDragEnd()
                if (!touch.cancelled && !touch.dragging) onTap()
            }
        }
        true
    }
}

@Composable
private fun FloatingWindowFrame(
    minimalMode: Boolean,
    onToggleMinimalMode: () -> Unit,
    viewModel: PockRefViewModel,
    state: com.pockref.app.model.PockRefUiState,
    onDragStart: () -> Unit,
    onDrag: (FloatingWindowDragTarget, Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onRestoreFullScreen: () -> Unit,
    onMinimize: () -> Unit,
    onCloseFloatingWindow: () -> Unit,
) {
    var controlsExpanded by remember(minimalMode) { mutableStateOf(false) }
    var controlsBounds by remember { mutableStateOf(Rect.Zero) }
    val windowShape = RoundedCornerShape(28.dp)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(windowShape)
            .then(
                if (KeyWeaveWindow.highlighted.value) Modifier.border(3.dp, Color(0xFF329DFF), windowShape)
                else Modifier,
            )
            // Observe presses without consuming them. Canvas gestures retain
            // their original behavior while any press outside the control pill
            // returns its chrome to the compact One UI handle.
            .pointerInput(controlsExpanded, controlsBounds) {
                if (!controlsExpanded) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!controlsBounds.contains(down.position)) {
                        controlsExpanded = false
                    }
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize(),
        ) {
            PockRefApp(
                state = state,
                updateController = viewModel.appUpdateController,
                onAction = viewModel::onAction,
                imageLazyLoader = viewModel.imageLazyLoader,
                imageDecoder = viewModel.imageDecoder,
                coreRuntime = viewModel.coreCoordinator.runtime,
                errorsFlow = viewModel.errors,
                onStartLogExport = viewModel::startLogExport,
                exportInProgressFlow = viewModel.logExportInProgress,
                showFloatingWindowButton = false,
                minimalMode = minimalMode,
            )
        }

        // A native touch target keeps ownership during a stationary long hold
        // instead of allowing canvas/Compose long-press handlers to cancel it.
        val handleColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.62f).toArgb()
        AndroidView(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .size(width = 96.dp, height = 40.dp),
            factory = { context -> FloatingWindowMoveHandle(context) },
            update = { handle ->
                handle.handleColor = handleColor
                handle.onDragStart = onDragStart
                handle.onDrag = { dx, dy -> onDrag(FloatingWindowDragTarget.MOVE, dx, dy) }
                handle.onDragEnd = onDragEnd
                handle.onTap = { controlsExpanded = true }
            },
        )

        AnimatedVisibility(
            visible = controlsExpanded,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 44.dp),
            enter = fadeIn() + expandHorizontally(expandFrom = Alignment.CenterHorizontally),
            exit = fadeOut() + shrinkHorizontally(shrinkTowards = Alignment.CenterHorizontally),
        ) {
            Surface(
                modifier = Modifier.onGloballyPositioned { coordinates ->
                    controlsBounds = coordinates.boundsInRoot()
                },
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.widthIn(max = 196.dp).padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    val buttonModifier = Modifier.weight(1f).size(46.dp)
                    IconButton(modifier = buttonModifier, onClick = onToggleMinimalMode) {
                        Icon(
                            imageVector = if (minimalMode) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                            contentDescription = if (minimalMode) "退出极简模式" else "进入极简模式",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(
                        modifier = buttonModifier,
                        onClick = onMinimize,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Minimize,
                            contentDescription = "最小化悬浮窗",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(
                        modifier = buttonModifier,
                        onClick = onRestoreFullScreen,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInFull,
                            contentDescription = "恢复全屏",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(
                        modifier = buttonModifier,
                        onClick = onCloseFloatingWindow,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭悬浮窗",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        FloatingWindowDragTarget.entries.filter { it != FloatingWindowDragTarget.MOVE }.forEach { corner ->
            val alignment = when (corner) {
                FloatingWindowDragTarget.TOP_LEFT -> BiasAbsoluteAlignment(-1f, -1f)
                FloatingWindowDragTarget.TOP_RIGHT -> BiasAbsoluteAlignment(1f, -1f)
                FloatingWindowDragTarget.BOTTOM_LEFT -> BiasAbsoluteAlignment(-1f, 1f)
                else -> BiasAbsoluteAlignment(1f, 1f)
            }
            Box(Modifier.align(alignment).size(48.dp)) {
                // Invisible L-shaped targets overlay only the outer edge;
                // the canvas fills the window without any reserved frame.
                // Keep the inner corner clear for canvas controls and gestures.
                val gesture = Modifier.floatingWindowHandleGesture(
                    onDragStart = onDragStart,
                    onDrag = { dx, dy -> onDrag(corner, dx, dy) },
                    onDragEnd = onDragEnd,
                )
                Box(Modifier.align(alignment).size(width = 48.dp, height = 16.dp).then(gesture))
                Box(Modifier.align(alignment).size(width = 16.dp, height = 48.dp).then(gesture))
            }
        }
    }
}
