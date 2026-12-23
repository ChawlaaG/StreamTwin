package com.streamtwin.service

import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.*
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.streamtwin.ClipPermissionActivity
import com.streamtwin.R
import com.streamtwin.data.clip.ClipRepository
import com.streamtwin.data.local.StreamDataStore
import com.streamtwin.data.repository.TwitchRepository
import com.streamtwin.ui.theme.*
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import javax.inject.Inject
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class OverlayMode { STREAM, CLIP }

class MyLifecycleOwner : SavedStateRegistryOwner, LifecycleOwner, ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    fun start() {
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun stop() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
    }
}

@AndroidEntryPoint
class FloatingOverlayService : Service() {

    @Inject lateinit var repository: TwitchRepository
    @Inject lateinit var dataStore: StreamDataStore
    @Inject lateinit var clipRepository: ClipRepository

    private lateinit var windowManager: WindowManager
    private lateinit var composeView: ComposeView
    private lateinit var params: WindowManager.LayoutParams
    private var isViewAdded = false

    private val currentModeState = mutableStateOf(savedMode)
    private var currentMode: OverlayMode
        get() = currentModeState.value
        set(value) {
            currentModeState.value = value
            savedMode = value
            getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE)
                .edit().putString("saved_mode", value.name).apply()
        }

    private var preExpandX: Int? = null
    private var preExpandY: Int? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var edgeSnapAnimator: ValueAnimator? = null
    private var lastKnownSafeBounds: Rect? = null

    private val isExpandedState = mutableStateOf(false)
    private var isExpanded: Boolean
        get() = isExpandedState.value
        set(value) { isExpandedState.value = value }

    private val showEndStreamConfirm = mutableStateOf(false)
    private val maxPanelHeightDpState = mutableStateOf(420.dp)
    private val lastInteractionMs = mutableStateOf(System.currentTimeMillis())
    private val showSavingFlash = mutableStateOf(false)
    private var isProcessingClick = false

    private val touchSlop: Int by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    // ── Drag-to-dismiss (Messenger-style native overlay) ───────────────────
    private var dismissView: FrameLayout? = null
    private var dismissContentColumn: LinearLayout? = null
    private var dismissCircleView: FrameLayout? = null
    private var dismissCircleDrawable: GradientDrawable? = null
    private var dismissLabelView: TextView? = null
    private var isDismissViewShown = false
    private var wasOverDismissZone = false

    private val lifecycleOwner = MyLifecycleOwner()
    private val overlayScope = CoroutineScope(Dispatchers.Main + Job())
    private var queuedClipSave = false
    private val liveClipDuration = kotlinx.coroutines.flow.MutableStateFlow(0)
    private val liveClipIncludeMic = kotlinx.coroutines.flow.MutableStateFlow<Boolean?>(null)

    private var displayManager: DisplayManager? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                Handler(Looper.getMainLooper()).post { handleBoundsChanged() }
            }
        }
    }

    companion object {
        const val TAG = "FloatingOverlay"
        const val OVERLAY_NOTIF_ID = 1003
        private const val BUBBLE_SIZE_DP = 64f
        private const val PANEL_WIDTH_DP = 280f
        private const val PANEL_DEFAULT_HEIGHT_DP = 420f
        private const val CONFIRM_WIDTH_DP = 250f
        private const val CONFIRM_HEIGHT_DP = 132f
        private const val EDGE_MARGIN_DP = 8f

        @Volatile var savedMode: OverlayMode = OverlayMode.STREAM

        fun stop(context: Context) {
            savedMode = OverlayMode.STREAM
            context.getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE)
                .edit().putString("saved_mode", OverlayMode.STREAM.name).apply()
            context.stopService(Intent(context, FloatingOverlayService::class.java))
        }
    }

    private fun wakeUp() {
        lastInteractionMs.value = System.currentTimeMillis()
    }

    private fun dpToPx(dp: Float): Int = (dp * resources.displayMetrics.density).roundToInt()

    private fun getFullScreenBounds(): Rect {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect(windowManager.currentWindowMetrics.bounds)
        } else {
            val size = Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay?.getRealSize(size)
            if (size.x > 0 && size.y > 0) {
                Rect(0, 0, size.x, size.y)
            } else {
                val dm = resources.displayMetrics
                Rect(0, 0, dm.widthPixels, dm.heightPixels)
            }
        }
    }

    private fun getSafeScreenBounds(): Rect {
        val full = getFullScreenBounds()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = windowManager.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
            )
            Rect(
                full.left + insets.left,
                full.top + insets.top,
                full.right - insets.right,
                full.bottom - insets.bottom
            )
        } else {
            val statusBarResId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBar = if (statusBarResId > 0) resources.getDimensionPixelSize(statusBarResId) else 0
            val navBarResId = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            val navBar = if (navBarResId > 0) resources.getDimensionPixelSize(navBarResId) else 0
            val isPortrait = full.height() >= full.width()
            Rect(
                full.left,
                full.top + statusBar,
                full.right - if (!isPortrait) navBar else 0,
                full.bottom - if (isPortrait) navBar else 0
            )
        }
    }

    private fun getActiveOverlaySizePx(): Pair<Int, Int> {
        return when {
            showEndStreamConfirm.value -> dpToPx(CONFIRM_WIDTH_DP) to dpToPx(CONFIRM_HEIGHT_DP)
            isExpanded -> dpToPx(PANEL_WIDTH_DP) to dpToPx(maxPanelHeightDpState.value.value)
            else -> dpToPx(BUBBLE_SIZE_DP) to dpToPx(BUBBLE_SIZE_DP)
        }
    }

    private fun updateDynamicPanelMaxHeight(safe: Rect) {
        val density = resources.displayMetrics.density
        val safeHeightDp = ((safe.height() - dpToPx(16f)) / density).coerceAtLeast(220f)
        maxPanelHeightDpState.value = minOf(PANEL_DEFAULT_HEIGHT_DP, safeHeightDp).dp
    }

    private fun clampParamsToSafeBounds(safe: Rect = getSafeScreenBounds()) {
        if (!::params.isInitialized) return
        updateDynamicPanelMaxHeight(safe)
        val (viewW, viewH) = getActiveOverlaySizePx()
        val maxX = (safe.right - viewW).coerceAtLeast(safe.left)
        val maxY = (safe.bottom - viewH).coerceAtLeast(safe.top)
        params.x = params.x.coerceIn(safe.left, maxX)
        params.y = params.y.coerceIn(safe.top, maxY)
    }

    private fun safeAddView(view: View, layoutParams: WindowManager.LayoutParams): Boolean {
        return try {
            if (!view.isAttachedToWindow && view.parent == null) {
                windowManager.addView(view, layoutParams)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "safeAddView failed", e)
            false
        }
    }

    private fun safeUpdateViewLayout(view: View, layoutParams: WindowManager.LayoutParams) {
        try {
            if (view.isAttachedToWindow && view.parent != null) {
                windowManager.updateViewLayout(view, layoutParams)
            }
        } catch (e: Exception) {
            Log.e(TAG, "safeUpdateViewLayout failed", e)
        }
    }

    private fun safeRemoveView(view: View?) {
        if (view == null) return
        try {
            if (view.isAttachedToWindow || view.parent != null) {
                windowManager.removeViewImmediate(view)
            }
        } catch (e: Exception) {
            runCatching {
                if (view.parent != null) windowManager.removeView(view)
            }
        }
    }

    private fun handleBoundsChanged() {
        if (!isViewAdded || !::params.isInitialized) return
        val newSafe = getSafeScreenBounds()
        val oldSafe = lastKnownSafeBounds
        updateDynamicPanelMaxHeight(newSafe)

        if (oldSafe != null && oldSafe.width() > 0 && oldSafe.height() > 0) {
            val (viewW, viewH) = getActiveOverlaySizePx()
            val oldMaxX = (oldSafe.right - viewW).coerceAtLeast(oldSafe.left)
            val oldMaxY = (oldSafe.bottom - viewH).coerceAtLeast(oldSafe.top)
            val xFraction = if (oldMaxX > oldSafe.left) {
                (params.x - oldSafe.left).toFloat() / (oldMaxX - oldSafe.left).toFloat()
            } else 0f
            val yFraction = if (oldMaxY > oldSafe.top) {
                (params.y - oldSafe.top).toFloat() / (oldMaxY - oldSafe.top).toFloat()
            } else 0f

            val newMaxX = (newSafe.right - viewW).coerceAtLeast(newSafe.left)
            val newMaxY = (newSafe.bottom - viewH).coerceAtLeast(newSafe.top)
            params.x = newSafe.left + (xFraction * (newMaxX - newSafe.left)).roundToInt()
            params.y = newSafe.top + (yFraction * (newMaxY - newSafe.top)).roundToInt()
        }

        clampParamsToSafeBounds(newSafe)
        lastKnownSafeBounds = newSafe

        if (!isExpanded && !showEndStreamConfirm.value) {
            snapBubbleToNearestEdge(animate = false)
        } else if (::composeView.isInitialized) {
            safeUpdateViewLayout(composeView, params)
        }
        if (isDismissViewShown) {
            hideDismissTarget()
        }
    }

    private fun snapBubbleToNearestEdge(animate: Boolean = true) {
        if (!isViewAdded || !::params.isInitialized || !::composeView.isInitialized) return
        val safe = getSafeScreenBounds()
        val bubbleW = dpToPx(BUBBLE_SIZE_DP)
        val marginPx = dpToPx(EDGE_MARGIN_DP)
        val leftX = (safe.left + marginPx).coerceAtMost((safe.right - bubbleW).coerceAtLeast(safe.left))
        val rightX = (safe.right - bubbleW - marginPx).coerceAtLeast(safe.left)
        val centerX = params.x + bubbleW / 2
        val targetX = if (centerX < (safe.left + safe.right) / 2) leftX else rightX

        clampParamsToSafeBounds(safe)
        val clampedY = params.y

        edgeSnapAnimator?.cancel()
        if (!animate) {
            params.x = targetX
            params.y = clampedY
            safeUpdateViewLayout(composeView, params)
            return
        }

        val startX = params.x
        edgeSnapAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                params.x = anim.animatedValue as Int
                params.y = clampedY
                if (isViewAdded && ::composeView.isInitialized) {
                    safeUpdateViewLayout(composeView, params)
                }
            }
            start()
        }
    }

    /** Shows a lightweight native bottom-center X dismiss target above system navigation bar insets. */
    private fun showDismissTarget() {
        if (isDismissViewShown) return
        try {
            val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

            val full = getFullScreenBounds()
            val safe = getSafeScreenBounds()
            val bottomInsetPx = (full.bottom - safe.bottom).coerceAtLeast(0)

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                dpToPx(148f) + bottomInsetPx,
                layoutFlag,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            val scrim = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0x59000000)
            )
            val root = FrameLayout(this).apply {
                background = scrim
            }

            val label = TextView(this).apply {
                text = "Drag here to close"
                setTextColor(0xD9FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            }

            val circleSizePx = dpToPx(64f)
            val circleBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x33FFFFFF)
                setStroke(dpToPx(1f), 0x73FFFFFF)
            }
            val icon = ImageView(this).apply {
                setImageResource(R.drawable.ic_close)
            }
            val iconSizePx = dpToPx(26f)
            val circle = FrameLayout(this).apply {
                background = circleBg
                addView(
                    icon,
                    FrameLayout.LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER)
                )
            }

            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(
                    label,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dpToPx(10f) }
                )
                addView(circle, LinearLayout.LayoutParams(circleSizePx, circleSizePx))
                translationY = dpToPx(44f).toFloat()
                alpha = 0f
            }

            root.addView(
                column,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                ).apply {
                    bottomMargin = bottomInsetPx + dpToPx(24f)
                }
            )

            if (safeAddView(root, lp)) {
                dismissView = root
                dismissContentColumn = column
                dismissCircleView = circle
                dismissCircleDrawable = circleBg
                dismissLabelView = label
                isDismissViewShown = true
                wasOverDismissZone = false

                column.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show dismiss target", e)
        }
    }

    private fun updateDismissTargetHover(active: Boolean) {
        dismissLabelView?.text = if (active) "Release to close" else "Drag here to close"
        dismissCircleDrawable?.apply {
            setColor(if (active) 0xF2E53935.toInt() else 0x33FFFFFF)
            setStroke(
                dpToPx(if (active) 2f else 1f),
                if (active) 0xFFFF5252.toInt() else 0x73FFFFFF
            )
        }
        dismissCircleView?.animate()?.cancel()
        dismissCircleView?.animate()
            ?.scaleX(if (active) 1.22f else 1f)
            ?.scaleY(if (active) 1.22f else 1f)
            ?.setDuration(130L)
            ?.start()
    }

    private fun hideDismissTarget() {
        if (!isDismissViewShown && dismissView == null) return
        dismissContentColumn?.animate()?.cancel()
        dismissCircleView?.animate()?.cancel()
        safeRemoveView(dismissView)
        dismissView = null
        dismissContentColumn = null
        dismissCircleView = null
        dismissCircleDrawable = null
        dismissLabelView = null
        isDismissViewShown = false
        wasOverDismissZone = false
    }

    /**
     * Evaluates hit-testing using full window bounds + bottom system bar inset in the exact
     * same `FLAG_LAYOUT_IN_SCREEN` coordinate space as `params.x` / `params.y` and the 64dp bubble.
     */
    private fun isOverDismissTarget(): Boolean {
        val full = getFullScreenBounds()
        val safe = getSafeScreenBounds()
        val density = resources.displayMetrics.density
        val bottomInsetPx = (full.bottom - safe.bottom).coerceAtLeast(0)
        val bubbleHalfPx = (BUBBLE_SIZE_DP * density) / 2f

        val bubbleCx = params.x + bubbleHalfPx
        val bubbleCy = params.y + bubbleHalfPx

        // Matches DismissTargetView: 64dp circle centered 24dp (+ 32dp half-circle = 56dp) above bottomInset
        val zoneCx = full.width() / 2f
        val zoneCy = full.bottom - bottomInsetPx - (56f * density)
        val zoneR = 54f * density

        val dx = bubbleCx - zoneCx
        val dy = bubbleCy - zoneCy
        return (dx * dx + dy * dy) <= (zoneR * zoneR)
    }

    private fun openClipStarter() {
        val intent = Intent(this, ClipPermissionActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open ClipPermissionActivity", e)
            Toast.makeText(this, "Open StreamTwin to start clip mode", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE)
        val savedModeStr = prefs.getString("saved_mode", OverlayMode.STREAM.name)
        savedMode = if (savedModeStr == "CLIP") OverlayMode.CLIP else OverlayMode.STREAM
        currentModeState.value = savedMode

        startForegroundService()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        setupOverlayWithRetry()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handleBoundsChanged()
    }

    private fun setupOverlayWithRetry() {
        if (isViewAdded) return
        try {
            setupOverlay()
        } catch (_: Exception) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isViewAdded) runCatching { setupOverlay() }
            }, 500)
        }
    }

    private fun startForegroundService() {
        val channelId = "OverlayServiceChannel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId, "Overlay Service",
                android.app.NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(channel)
        }

        val notification = androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setContentTitle("StreamTwin Overlay")
            .setContentText("Overlay is active")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(OVERLAY_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(OVERLAY_NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            runCatching { startForeground(OVERLAY_NOTIF_ID, notification) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val modeStr = intent?.getStringExtra("OVERLAY_MODE")
        if (modeStr != null) {
            currentMode = if (modeStr == "CLIP") OverlayMode.CLIP else OverlayMode.STREAM
        }
        val clipDur = intent?.getIntExtra("CLIP_DURATION", 0) ?: 0
        if (clipDur > 0) liveClipDuration.value = clipDur
        if (intent?.hasExtra("CLIP_MUTE") == true) {
            liveClipIncludeMic.value = !intent.getBooleanExtra("CLIP_MUTE", false)
        }

        if (intent?.action == "STOP_OVERLAY") {
            savedMode = OverlayMode.STREAM
            getSharedPreferences("overlay_prefs", Context.MODE_PRIVATE)
                .edit().putString("saved_mode", OverlayMode.STREAM.name).apply()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!isViewAdded) setupOverlayWithRetry()
        if (isViewAdded) ensureViewAttached()

        return START_STICKY
    }

    private fun setupOverlay() {
        if (isViewAdded) return

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val safe = getSafeScreenBounds()
        lastKnownSafeBounds = safe
        updateDynamicPanelMaxHeight(safe)

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = safe.left + dpToPx(EDGE_MARGIN_DP)
            y = safe.top + dpToPx(120f)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        clampParamsToSafeBounds(safe)

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay Permission Missing", Toast.LENGTH_LONG).show()
            return
        }

        lifecycleOwner.start()

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!isExpanded && !showEndStreamConfirm.value) {
                    val isLive = StreamStateManager.isLive.value
                    if (currentMode == OverlayMode.CLIP && !ClipModeService.isRunning && !clipRepository.isClipModeActive.value) {
                        openClipStarter()
                    } else if (currentMode == OverlayMode.CLIP || isLive) {
                        expandOverlayPanel()
                    } else if (currentMode == OverlayMode.STREAM) {
                        startService(Intent(this@FloatingOverlayService, StreamingService::class.java).apply {
                            action = "START_STREAM_NOW"
                        })
                    }
                    wakeUp()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!isExpanded && !showEndStreamConfirm.value) {
                    if (isProcessingClick) return true
                    isProcessingClick = true
                    wakeUp()
                    if (currentMode == OverlayMode.CLIP) {
                        showSavingFlash.value = true
                        overlayScope.launch {
                            delay(1000)
                            showSavingFlash.value = false
                        }
                        ensureViewAttached()
                        val intent = Intent(this@FloatingOverlayService, ClipModeService::class.java).apply {
                            action = ClipModeService.ACTION_SAVE_CLIP
                        }
                        ContextCompat.startForegroundService(this@FloatingOverlayService, intent)
                    } else {
                        startService(Intent(this@FloatingOverlayService, StreamingService::class.java).apply {
                            action = "CREATE_CLIP"
                        })
                    }
                    Handler(Looper.getMainLooper()).postDelayed({ isProcessingClick = false }, 500)
                    ensureViewAttached()
                }
                return true
            }
        })

        val contextThemeWrapper = ContextThemeWrapper(this, R.style.Theme_StreamTwin)
        composeView = ComposeView(contextThemeWrapper).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setViewTreeViewModelStoreOwner(lifecycleOwner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)

            var initialRawX = 0f
            var initialRawY = 0f
            var lastRawX = 0f
            var lastRawY = 0f
            var isDragging = false

            setOnTouchListener { v, event ->
                // Let Compose handle internal interactions when expanded or showing end-stream confirmation
                if (isExpanded || showEndStreamConfirm.value) return@setOnTouchListener false

                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        edgeSnapAnimator?.cancel()
                        initialRawX = event.rawX
                        initialRawY = event.rawY
                        lastRawX = event.rawX
                        lastRawY = event.rawY
                        isDragging = false
                        gestureDetector.onTouchEvent(event)
                        return@setOnTouchListener true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val totalDx = event.rawX - initialRawX
                        val totalDy = event.rawY - initialRawY

                        if (!isDragging) {
                            if (hypot(totalDx.toDouble(), totalDy.toDouble()) > touchSlop) {
                                isDragging = true
                                // Cancel GestureDetector cleanly with a fresh, recycled ACTION_CANCEL event
                                val cancelEvent = MotionEvent.obtain(
                                    event.downTime,
                                    event.eventTime,
                                    MotionEvent.ACTION_CANCEL,
                                    event.x,
                                    event.y,
                                    0
                                )
                                try {
                                    gestureDetector.onTouchEvent(cancelEvent)
                                } finally {
                                    cancelEvent.recycle()
                                }

                                showDismissTarget()
                                lastRawX = event.rawX
                                lastRawY = event.rawY
                            } else {
                                gestureDetector.onTouchEvent(event)
                            }
                        }

                        if (isDragging) {
                            val stepDx = event.rawX - lastRawX
                            val stepDy = event.rawY - lastRawY
                            lastRawX = event.rawX
                            lastRawY = event.rawY

                            params.x += stepDx.roundToInt()
                            params.y += stepDy.roundToInt()
                            clampParamsToSafeBounds()
                            wakeUp()

                            val nowOver = isDismissViewShown && isOverDismissTarget()
                            if (nowOver != wasOverDismissZone) {
                                if (nowOver) {
                                    runCatching { v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                                }
                                wasOverDismissZone = nowOver
                                updateDismissTargetHover(nowOver)
                            }

                            safeUpdateViewLayout(v, params)
                        }
                        return@setOnTouchListener true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!isDragging) {
                            gestureDetector.onTouchEvent(event)
                            return@setOnTouchListener true
                        }

                        val releasedOverDismiss = isDismissViewShown && isOverDismissTarget()
                        hideDismissTarget()

                        if (releasedOverDismiss) {
                            if (StreamStateManager.isLive.value) {
                                // Never silently orphan an active live stream: show 1-tap confirmation
                                showEndStreamConfirm.value = true
                                clampParamsToSafeBounds()
                                safeUpdateViewLayout(v, params)
                            } else {
                                if (ClipModeService.isRunning) {
                                    runCatching {
                                        ContextCompat.startForegroundService(
                                            this@FloatingOverlayService,
                                            Intent(this@FloatingOverlayService, ClipModeService::class.java).apply {
                                                action = ClipModeService.ACTION_STOP
                                            }
                                        )
                                    }
                                }
                                stop(this@FloatingOverlayService)
                            }
                        } else {
                            snapBubbleToNearestEdge(animate = true)
                        }
                        isDragging = false
                        return@setOnTouchListener true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        if (!isDragging) gestureDetector.onTouchEvent(event)
                        hideDismissTarget()
                        if (isDragging) snapBubbleToNearestEdge(animate = true)
                        isDragging = false
                        return@setOnTouchListener true
                    }
                }
                false
            }

            setContent {
                StreamTwinTheme {
                    val mode by currentModeState
                    val expanded by isExpandedState
                    val confirmEnd by showEndStreamConfirm
                    val maxPanelHeightDp by maxPanelHeightDpState
                    val lastInteraction by lastInteractionMs
                    val savingFlash by showSavingFlash
                    val clipDurationFromStore by dataStore.clipDurationFlow.collectAsState(initial = 60)
                    val clipDurationLive by liveClipDuration.collectAsState()
                    val clipDuration = if (clipDurationLive > 0) clipDurationLive else clipDurationFromStore

                    val clipIncludeMicFromStore by dataStore.clipIncludeMicFlow.collectAsState(initial = true)
                    val liveIncludeMic by liveClipIncludeMic.collectAsState()
                    val clipIncludeMic = liveIncludeMic ?: clipIncludeMicFromStore

                    val overlayClipActive by clipRepository.isClipModeActive.collectAsState(initial = false)
                    val overlayClipReady by clipRepository.clipReady.collectAsState(initial = false)

                    if (confirmEnd) {
                        EndLiveConfirmCard(
                            onKeepStreaming = {
                                showEndStreamConfirm.value = false
                                snapBubbleToNearestEdge(animate = true)
                            },
                            onEndStream = {
                                showEndStreamConfirm.value = false
                                startService(
                                    Intent(this@FloatingOverlayService, StreamingService::class.java).apply {
                                        action = "STOP_STREAM"
                                    }
                                )
                                stop(this@FloatingOverlayService)
                            }
                        )
                    } else {
                        LiveOverlayPanel(
                            isExpanded = expanded,
                            maxPanelHeightDp = maxPanelHeightDp,
                            lastInteractionMs = lastInteraction,
                            savingFlash = savingFlash,
                            onInteraction = { wakeUp() },
                            onDrag = { dx, dy ->
                                params.x += dx.roundToInt()
                                params.y += dy.roundToInt()
                                clampParamsToSafeBounds()
                                wakeUp()
                                safeUpdateViewLayout(this, params)
                            },
                            onFocusChange = { focused ->
                                params.flags = if (focused) {
                                    params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                                } else {
                                    params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                }
                                safeUpdateViewLayout(this, params)
                            },
                            onExpandToggled = { shouldExpand ->
                                if (shouldExpand) {
                                    expandOverlayPanel()
                                } else {
                                    collapseOverlayPanel()
                                }
                            },
                            onStartStream = {
                                if (currentMode != OverlayMode.CLIP) {
                                    startService(Intent(this@FloatingOverlayService, StreamingService::class.java).apply {
                                        action = "START_STREAM_NOW"
                                    })
                                }
                            },
                            onStopStream = {
                                if (currentMode != OverlayMode.CLIP) {
                                    startService(Intent(this@FloatingOverlayService, StreamingService::class.java).apply {
                                        action = "STOP_STREAM"
                                    })
                                }
                            },
                            onAction = { action, value ->
                                wakeUp()
                                when (action) {
                                    "SAVE_CLIP" -> {
                                        showSavingFlash.value = true
                                        overlayScope.launch {
                                            delay(1000)
                                            showSavingFlash.value = false
                                        }
                                        ensureViewAttached()
                                        val intent = Intent(this@FloatingOverlayService, ClipModeService::class.java).apply {
                                            this.action = ClipModeService.ACTION_SAVE_CLIP
                                        }
                                        ContextCompat.startForegroundService(this@FloatingOverlayService, intent)
                                    }
                                    "STOP_CLIP_MODE" -> {
                                        val intent = Intent(this@FloatingOverlayService, ClipModeService::class.java).apply {
                                            this.action = ClipModeService.ACTION_STOP
                                        }
                                        ContextCompat.startForegroundService(this@FloatingOverlayService, intent)
                                    }
                                    "SET_CLIP_MUTE" -> {
                                        val isMuted = value == 1f
                                        val intent = Intent(this@FloatingOverlayService, ClipModeService::class.java).apply {
                                            this.action = ClipModeService.ACTION_SET_MUTE
                                            putExtra(ClipModeService.EXTRA_MUTE, isMuted)
                                        }
                                        ContextCompat.startForegroundService(this@FloatingOverlayService, intent)
                                    }
                                    else -> {
                                        val intent = Intent(this@FloatingOverlayService, StreamingService::class.java).apply {
                                            this.action = action
                                            if (value != null) {
                                                putExtra("VOLUME", value)
                                            }
                                        }
                                        startService(intent)
                                    }
                                }
                            },
                            clipActive = overlayClipActive,
                            clipReady = overlayClipReady,
                            mode = mode,
                            clipDuration = clipDuration,
                            onSetClipDuration = { dur ->
                                wakeUp()
                                liveClipDuration.value = dur
                                overlayScope.launch { dataStore.saveClipDuration(dur) }
                                ContextCompat.startForegroundService(
                                    this@FloatingOverlayService,
                                    Intent(this@FloatingOverlayService, ClipModeService::class.java).apply {
                                        action = ClipModeService.ACTION_UPDATE_DURATION
                                        putExtra(ClipModeService.EXTRA_CLIP_DURATION, dur)
                                    }
                                )
                            },
                            clipIncludeMic = clipIncludeMic,
                            onSetClipIncludeMic = { include ->
                                wakeUp()
                                liveClipIncludeMic.value = include
                                overlayScope.launch { dataStore.saveClipIncludeMic(include) }
                                ContextCompat.startForegroundService(
                                    this@FloatingOverlayService,
                                    Intent(this@FloatingOverlayService, ClipModeService::class.java).apply {
                                        action = ClipModeService.ACTION_SET_MUTE
                                        putExtra(ClipModeService.EXTRA_MUTE, !include)
                                    }
                                )
                            }
                        )
                    }
                }
            }
        }

        isViewAdded = safeAddView(composeView, params)

        overlayScope.launch {
            while (true) {
                delay(5_000)
                runCatching { ensureViewAttached() }
            }
        }

        overlayScope.launch {
            runCatching {
                clipRepository.clipReady.collect { ready ->
                    if (ready && (queuedClipSave || clipRepository.queuedSave.value)) {
                        queuedClipSave = false
                        clipRepository.setQueuedSave(false)
                        val intent = Intent(this@FloatingOverlayService, ClipModeService::class.java).apply {
                            this.action = ClipModeService.ACTION_SAVE_CLIP
                        }
                        ContextCompat.startForegroundService(this@FloatingOverlayService, intent)
                        Handler(Looper.getMainLooper()).post {
                            Toast.makeText(this@FloatingOverlayService, "Saving queued clip…", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        Handler(Looper.getMainLooper()).postDelayed({
            if (isViewAdded && ::composeView.isInitialized) {
                safeUpdateViewLayout(composeView, params)
            }
        }, 300)

        acquireWakeLock()
    }

    private fun expandOverlayPanel() {
        edgeSnapAnimator?.cancel()
        preExpandX = params.x
        preExpandY = params.y
        isExpanded = true
        val safe = getSafeScreenBounds()
        updateDynamicPanelMaxHeight(safe)
        clampParamsToSafeBounds(safe)
        wakeUp()
        if (::composeView.isInitialized) {
            safeUpdateViewLayout(composeView, params)
        }
    }

    private fun collapseOverlayPanel() {
        isExpanded = false
        preExpandX?.let { params.x = it }
        preExpandY?.let { params.y = it }
        preExpandX = null
        preExpandY = null
        snapBubbleToNearestEdge(animate = false)
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamTwin:OverlayWakeLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(24 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
    }

    private fun ensureViewAttached() {
        if (!::composeView.isInitialized || !::params.isInitialized) return
        if (!isViewAdded || !composeView.isAttachedToWindow || composeView.parent == null) {
            safeRemoveView(composeView)
            isViewAdded = safeAddView(composeView, params)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        edgeSnapAnimator?.cancel()
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        if (isViewAdded && ::composeView.isInitialized) {
            safeRemoveView(composeView)
            isViewAdded = false
        }
        hideDismissTarget()
        releaseWakeLock()
        lifecycleOwner.stop()
        overlayScope.cancel()
    }
}

@Composable
private fun EndLiveConfirmCard(
    onKeepStreaming: () -> Unit,
    onEndStream: () -> Unit
) {
    Surface(
        modifier = Modifier
            .width(250.dp)
            .wrapContentHeight(),
        shape = RoundedCornerShape(18.dp),
        color = SurfaceContainerHighest.copy(alpha = 0.96f),
        border = androidx.compose.foundation.BorderStroke(1.dp, ErrorRed.copy(alpha = 0.6f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "End Live Stream?",
                fontFamily = Manrope,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 15.sp,
                color = OnSurface
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Your live broadcast is still running.",
                fontFamily = Inter,
                fontSize = 12.sp,
                color = OnSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onKeepStreaming,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        "Keep",
                        fontFamily = Inter,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = OnSurface,
                        maxLines = 1
                    )
                }
                Button(
                    onClick = onEndStream,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ErrorRed)
                ) {
                    Text(
                        "End Stream",
                        fontFamily = Inter,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = Color.White,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
fun LiveOverlayPanel(
    isExpanded: Boolean,
    maxPanelHeightDp: Dp = 420.dp,
    lastInteractionMs: Long,
    savingFlash: Boolean,
    onInteraction: () -> Unit,
    onDrag: (Float, Float) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    onExpandToggled: (Boolean) -> Unit,
    onStartStream: () -> Unit,
    onStopStream: () -> Unit,
    onAction: (String, Float?) -> Unit,
    clipActive: Boolean = false,
    clipReady: Boolean = false,
    mode: OverlayMode = OverlayMode.STREAM,
    clipDuration: Int = 60,
    onSetClipDuration: (Int) -> Unit = {},
    clipIncludeMic: Boolean = true,
    onSetClipIncludeMic: (Boolean) -> Unit = {}
) {
    val isLive by StreamStateManager.isLive.collectAsState()
    val streamTime by StreamStateManager.streamDuration.collectAsState()
    val micVolume by StreamStateManager.micVolume.collectAsState()
    val gameVolume by StreamStateManager.gameVolume.collectAsState()
    val streamMicMuted by StreamStateManager.isMicMuted.collectAsState()
    val isPrivacyMode by StreamStateManager.isPrivacyMode.collectAsState()

    val messages = remember { mutableStateListOf<ChatMessage>() }
    LaunchedEffect(Unit) {
        ChatStateManager.messages.collect { msg ->
            messages.add(msg)
            if (messages.size > 50) messages.removeAt(0)
        }
    }

    Box(contentAlignment = Alignment.Center) {
        val effectiveMute = if (mode == OverlayMode.CLIP) !clipIncludeMic else streamMicMuted
        var isTouchingExpanded by remember { mutableStateOf(false) }

        var isIdle by remember { mutableStateOf(false) }
        LaunchedEffect(isExpanded, lastInteractionMs) {
            while (true) {
                delay(2000)
                isIdle = !isExpanded && (System.currentTimeMillis() - lastInteractionMs > 5_000L)
            }
        }

        // Sensible 12s idle collapse timeout while expanded, paused while touching/interacting
        LaunchedEffect(isExpanded, lastInteractionMs, isTouchingExpanded) {
            if (isExpanded && !isTouchingExpanded) {
                delay(12_000L)
                if (!isTouchingExpanded && System.currentTimeMillis() - lastInteractionMs >= 12_000L) {
                    onExpandToggled(false)
                }
            }
        }

        val idleAlpha by animateFloatAsState(
            targetValue = if (isIdle) 0.35f else 1.0f,
            animationSpec = tween(800),
            label = "idleAlpha"
        )
        val idleScale by animateFloatAsState(
            targetValue = if (isIdle) 0.75f else 1.0f,
            animationSpec = tween(800, easing = FastOutSlowInEasing),
            label = "idleScale"
        )

        val formatTime = { time: Long ->
            val h = java.util.concurrent.TimeUnit.MILLISECONDS.toHours(time)
            val m = java.util.concurrent.TimeUnit.MILLISECONDS.toMinutes(time) % 60
            val s = java.util.concurrent.TimeUnit.MILLISECONDS.toSeconds(time) % 60
            if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
        }

        LaunchedEffect(isExpanded) {
            onFocusChange(isExpanded)
        }

        val listState = rememberLazyListState()
        LaunchedEffect(messages.size) {
            if (messages.isNotEmpty() && isExpanded) {
                listState.scrollToItem(messages.size - 1)
            }
        }

        // ---- Bubble (collapsed state) ----
        AnimatedVisibility(
            visible = !isExpanded,
            enter = scaleIn(tween(150)) + fadeIn(tween(150)),
            exit = scaleOut(tween(120)) + fadeOut(tween(120))
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .alpha(idleAlpha)
                    .scale(idleScale)
                    .background(Color.Transparent),
                contentAlignment = Alignment.Center
            ) {
                if (mode == OverlayMode.CLIP && !clipReady) {
                    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
                    val pulseScale by infiniteTransition.animateFloat(
                        initialValue = 1.0f,
                        targetValue = 1.3f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(2000),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "pulseScale"
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .scale(pulseScale)
                            .border(2.dp, Primary.copy(alpha = 0.3f), CircleShape)
                    )
                }

                val bubbleBorderColor = if (isPrivacyMode && mode == OverlayMode.STREAM) {
                    StandbyAmber
                } else {
                    OutlineVariant.copy(alpha = 0.5f)
                }
                val bubbleBgColor = when {
                    savingFlash -> Color.White
                    isPrivacyMode && mode == OverlayMode.STREAM -> Color(0xFF2B2110).copy(alpha = 0.92f)
                    else -> SurfaceContainerHighest.copy(alpha = 0.85f)
                }

                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(bubbleBgColor)
                        .border(if (isPrivacyMode) 2.dp else 1.dp, bubbleBorderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    if (mode == OverlayMode.CLIP) {
                        Icon(Icons.Filled.ContentCut, contentDescription = null, tint = Primary, modifier = Modifier.size(24.dp))
                    } else if (isPrivacyMode) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.VisibilityOff, contentDescription = "Privacy Mode", tint = StandbyAmber, modifier = Modifier.size(20.dp))
                            Text("PRIV", fontFamily = JetBrainsMono, fontSize = 8.sp, color = StandbyAmber, fontWeight = FontWeight.Bold)
                        }
                    } else if (isLive) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(modifier = Modifier.size(8.dp).background(LiveGreen, CircleShape))
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(formatTime(streamTime), fontFamily = JetBrainsMono, fontSize = 10.sp, color = OnSurface, fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Icon(Icons.Filled.PlayArrow, contentDescription = "Go Live", tint = Primary, modifier = Modifier.size(24.dp))
                    }
                }

                if (mode == OverlayMode.CLIP) {
                    val statusColor = when {
                        clipReady -> LiveGreen
                        clipActive -> StandbyAmber
                        else -> OnSurface.copy(alpha = 0.3f)
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 4.dp, y = (-4).dp)
                            .size(12.dp)
                            .background(statusColor, CircleShape)
                            .border(1.dp, OutlineVariant.copy(alpha = 0.5f), CircleShape)
                    )
                }
            }
        }

        // ---- Expanded Dashboard ----
        AnimatedVisibility(
            visible = isExpanded,
            enter = slideInVertically(tween(180, easing = FastOutSlowInEasing)) { it / 3 } + fadeIn(tween(180)),
            exit = slideOutVertically(tween(140)) { it / 4 } + fadeOut(tween(140))
        ) {
            Box(
                modifier = Modifier
                    .width(280.dp)
                    .height(maxPanelHeightDp)
                    .background(SurfaceContainerHighest.copy(alpha = 0.94f), RoundedCornerShape(20.dp))
                    .border(
                        width = if (isPrivacyMode && mode == OverlayMode.STREAM) 1.5.dp else 1.dp,
                        color = if (isPrivacyMode && mode == OverlayMode.STREAM) StandbyAmber.copy(alpha = 0.7f) else OutlineVariant.copy(alpha = 0.5f),
                        shape = RoundedCornerShape(20.dp)
                    )
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                isTouchingExpanded = event.changes.any { it.pressed }
                                onInteraction()
                            }
                        }
                    }
                    .padding(16.dp)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    onDrag(dragAmount.x, dragAmount.y)
                                }
                            },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (mode == OverlayMode.CLIP) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(modifier = Modifier.size(8.dp).background(if (clipReady) LiveGreen else Primary, CircleShape))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    if (clipReady) "READY" else "BUFFERING ${clipDuration}s",
                                    color = if (clipReady) LiveGreen else Primary,
                                    fontFamily = Manrope,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 12.sp,
                                    letterSpacing = 0.1f.em
                                )
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .background(if (isPrivacyMode) StandbyAmber else LiveGreen, CircleShape)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    if (isPrivacyMode) "PRIVACY" else "LIVE",
                                    fontFamily = Inter,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 14.sp,
                                    color = if (isPrivacyMode) StandbyAmber else LiveGreen
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(formatTime(streamTime), fontFamily = JetBrainsMono, fontSize = 14.sp, color = OnSurface)
                            }
                        }

                        IconButton(onClick = { onExpandToggled(false) }, modifier = Modifier.size(24.dp)) {
                            Icon(Icons.Default.Close, contentDescription = "Collapse", tint = OnSurfaceVariant)
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = OutlineVariant.copy(alpha = 0.3f))
                    Spacer(modifier = Modifier.height(8.dp))

                    if (mode == OverlayMode.CLIP) {
                        Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            Text("CLIP DURATION", color = OnSurfaceVariant, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                listOf(15, 30, 60, 120).forEach { dur ->
                                    val selected = clipDuration == dur
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(horizontal = 4.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (selected) Primary else SurfaceContainerLow)
                                            .clickable { onSetClipDuration(dur) }
                                            .padding(vertical = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("${dur}s", color = if (selected) OnPrimary else OnSurface, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.weight(1f))
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Icons.Outlined.ContentCut, contentDescription = null, tint = Primary, modifier = Modifier.size(32.dp))
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text("BUFFERING", color = Primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    } else {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                                items(messages) { msg ->
                                    val color = when (msg.platform) {
                                        "TWITCH" -> TwitchPurple
                                        "YOUTUBE" -> YouTubeRed
                                        "KICK" -> KickGreen
                                        else -> Primary
                                    }
                                    Row(modifier = Modifier.padding(vertical = 4.dp).fillMaxWidth()) {
                                        Text(msg.sender, color = color, fontFamily = Inter, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(msg.message, color = OnSurface, fontFamily = Inter, fontSize = 12.sp)
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Mic, contentDescription = "Mic Vol", tint = OnSurfaceVariant, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Slider(
                                value = micVolume,
                                onValueChange = {
                                    onInteraction()
                                    onAction("SET_MIC_VOLUME", it)
                                },
                                modifier = Modifier.weight(1f).height(24.dp),
                                colors = SliderDefaults.colors(thumbColor = Primary, activeTrackColor = Primary)
                            )
                        }
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.VolumeUp, contentDescription = "Game Vol", tint = OnSurfaceVariant, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Slider(
                                value = gameVolume,
                                onValueChange = {
                                    onInteraction()
                                    onAction("SET_INTERNAL_VOLUME", it)
                                },
                                modifier = Modifier.weight(1f).height(24.dp),
                                colors = SliderDefaults.colors(thumbColor = Primary, activeTrackColor = Primary)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = OutlineVariant.copy(alpha = 0.3f))
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        if (mode == OverlayMode.CLIP) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.clickable { onSetClipIncludeMic(!clipIncludeMic) }
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .background(if (effectiveMute) ErrorRed.copy(alpha = 0.2f) else SurfaceContainerLow, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(if (effectiveMute) Icons.Default.MicOff else Icons.Default.Mic, contentDescription = "Mic", tint = if (effectiveMute) ErrorRed else OnSurface)
                                }
                                Text(if (effectiveMute) "Unmute" else "Mute", color = OnSurfaceVariant, fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Button(
                                onClick = { onAction("SAVE_CLIP", null) },
                                enabled = clipReady,
                                modifier = Modifier.weight(1f).height(48.dp),
                                shape = RoundedCornerShape(24.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Primary, contentColor = OnPrimary)
                            ) {
                                Icon(Icons.Outlined.ContentCut, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("CLIP IT", fontFamily = Inter, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            IconButton(
                                onClick = {
                                    onAction("STOP_CLIP_MODE", null)
                                    onExpandToggled(false)
                                },
                                modifier = Modifier.size(48.dp).background(SurfaceContainerLow, CircleShape)
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = "Stop", tint = ErrorRed)
                            }
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.clickable {
                                    val nextMuted = !streamMicMuted
                                    onAction(if (nextMuted) "MUTE_AUDIO" else "UNMUTE_AUDIO", null)
                                }
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .background(if (streamMicMuted) ErrorRed.copy(alpha = 0.2f) else SurfaceContainerLow, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(if (streamMicMuted) Icons.Default.MicOff else Icons.Default.Mic, contentDescription = "Mic", tint = if (streamMicMuted) ErrorRed else OnSurface)
                                }
                                Text(if (streamMicMuted) "Unmute" else "Mute", color = OnSurfaceVariant, fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
                            }

                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.clickable {
                                    val nextPrivacy = !isPrivacyMode
                                    onAction(if (nextPrivacy) "ENABLE_PRIVACY" else "DISABLE_PRIVACY", null)
                                }
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .background(if (isPrivacyMode) StandbyAmber.copy(alpha = 0.24f) else SurfaceContainerLow, CircleShape)
                                        .border(if (isPrivacyMode) 1.dp else 0.dp, if (isPrivacyMode) StandbyAmber else Color.Transparent, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(if (isPrivacyMode) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = "Privacy", tint = if (isPrivacyMode) StandbyAmber else OnSurface)
                                }
                                Text(if (isPrivacyMode) "Privacy On" else "Privacy", color = if (isPrivacyMode) StandbyAmber else OnSurfaceVariant, fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
                            }

                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.clickable {
                                    onExpandToggled(false)
                                    onStopStream()
                                }
                            ) {
                                Box(
                                    modifier = Modifier.size(44.dp).background(ErrorRed.copy(alpha = 0.2f), CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.Stop, contentDescription = "Stop", tint = ErrorRed)
                                }
                                Text("End", color = OnSurfaceVariant, fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
