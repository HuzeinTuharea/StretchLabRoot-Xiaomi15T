package com.stretchlab.root

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.topjohnwu.superuser.ipc.RootService
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.roundToInt

class StretchActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        const val EXTRA_PACKAGE = "extra_package"
        const val EXTRA_WIDTH = "extra_width"
        const val EXTRA_HEIGHT = "extra_height"
        const val EXTRA_DPI = "extra_dpi"
        const val EXTRA_FULL_STRETCH = "extra_full_stretch"
        const val EXTRA_SENS_X = "extra_sens_x"
        const val EXTRA_SENS_Y = "extra_sens_y"
        const val EXTRA_RIGHT_HALF_ONLY = "extra_right_half_only"
        const val EXTRA_CROSSHAIR_ENABLED = "extra_crosshair_enabled"
        const val EXTRA_CROSSHAIR_SIZE = "extra_crosshair_size"
        const val EXTRA_CROSSHAIR_COLOR = "extra_crosshair_color"

        private const val KEY_LOCK_120HZ = "lock_120hz"
        private const val MAX_POINTERS = 10
    }

    private data class PointerState(
        var lastPhysX: Float,
        var lastPhysY: Float,
        var virtX: Float,
        var virtY: Float,
        val calibrate: Boolean
    )

    private lateinit var rootContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var viewCrosshairDot: View
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnControlPill: TextView

    private var targetPackage = "com.tencent.ig"
    private var virtWidth = 1704
    private var virtHeight = 1280
    private var virtDpi = 400
    private var fullStretch = true

    private var sensX = 1.0f
    private var sensY = 1.0f
    private var rightHalfOnly = true
    private var crosshairEnabled = false
    private var crosshairSizeDp = 4
    private var crosshairColor = MainActivity.COLOR_GREEN
    private var lock120Hz = true

    // Pre-allocated arrays to eliminate per-touch GC churn
    private val activePointers = HashMap<Int, PointerState>(MAX_POINTERS)
    private val tempProps = Array(MAX_POINTERS) { MotionEvent.PointerProperties() }
    private val tempCoords = Array(MAX_POINTERS) { MotionEvent.PointerCoords() }

    // Zero-backlog touch dispatcher (coalesces stale ACTION_MOVE)
    private val touchLock = ReentrantLock()
    private val touchCondition = touchLock.newCondition()
    private val discreteQueue = ArrayDeque<MotionEvent>()
    private var pendingMoveEvent: MotionEvent? = null
    @Volatile
    private var touchRunning = true
    private var touchThread: Thread? = null

    @Volatile
    private var rootService: IDisplayRootService? = null
    private var renderSurface: Surface? = null
    @Volatile
    private var activeDisplayId = -1
    private var isBound = false
    private var sessionStarted = false

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val tempHandler = Handler(Looper.getMainLooper())
    private val tempUpdater = object : Runnable {
        override fun run() {
            updateBatteryTempPill()
            tempHandler.postDelayed(this, 5000L)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            rootService = IDisplayRootService.Stub.asInterface(service)
            tryStartVirtualSession()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            rootService = null
            activeDisplayId = -1
            runOnUiThread {
                tvOverlayStatus.visibility = View.VISIBLE
                tvOverlayStatus.text = "RootService terputus."
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        targetPackage = intent.getStringExtra(EXTRA_PACKAGE) ?: "com.tencent.ig"
        virtWidth = intent.getIntExtra(EXTRA_WIDTH, 1704)
        virtHeight = intent.getIntExtra(EXTRA_HEIGHT, 1280)
        virtDpi = intent.getIntExtra(EXTRA_DPI, 400)
        fullStretch = intent.getBooleanExtra(EXTRA_FULL_STRETCH, true)

        sensX = intent.getFloatExtra(EXTRA_SENS_X, 1.0f)
        sensY = intent.getFloatExtra(EXTRA_SENS_Y, 1.0f)
        rightHalfOnly = intent.getBooleanExtra(EXTRA_RIGHT_HALF_ONLY, true)
        crosshairEnabled = intent.getBooleanExtra(EXTRA_CROSSHAIR_ENABLED, false)
        crosshairSizeDp = intent.getIntExtra(EXTRA_CROSSHAIR_SIZE, 4).coerceIn(2, 12)
        crosshairColor = intent.getIntExtra(EXTRA_CROSSHAIR_COLOR, MainActivity.COLOR_GREEN)
        lock120Hz = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCK_120HZ, true)

        setupFullscreenWindow()
        setContentView(R.layout.activity_stretch)

        rootContainer = findViewById(R.id.rootContainer)
        surfaceView = findViewById(R.id.surfaceView)
        viewCrosshairDot = findViewById(R.id.viewCrosshairDot)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnControlPill = findViewById(R.id.btnControlPill)

        applyCrosshairStyle()
        startTouchDispatcher()

        surfaceView.holder.addCallback(this)
        surfaceView.holder.setFixedSize(virtWidth, virtHeight)
        surfaceView.setOnTouchListener { view, event ->
            handleTouchInjection(view, event)
            true
        }

        btnControlPill.setOnClickListener {
            showControlDialog()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val svc = rootService
                if (svc != null && activeDisplayId > 0) {
                    try {
                        svc.injectBackKey(activeDisplayId)
                    } catch (_: Throwable) {
                    }
                } else {
                    showControlDialog()
                }
            }
        })

        rootContainer.post {
            applySurfaceSizing()
            requestHighestRefreshMode()
        }

        tempHandler.post(tempUpdater)

        tvOverlayStatus.text = "Menghubungkan RootService (KernelSU)..."
        val svcIntent = Intent(this, DisplayRootService::class.java)
        RootService.bind(svcIntent, serviceConnection)
        isBound = true
    }

    private fun startTouchDispatcher() {
        touchRunning = true
        touchThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {
            }

            while (touchRunning) {
                var eventToSend: MotionEvent? = null
                touchLock.lock()
                try {
                    while (touchRunning && discreteQueue.isEmpty() && pendingMoveEvent == null) {
                        try {
                            touchCondition.await()
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    if (!touchRunning) break
                    eventToSend = if (discreteQueue.isNotEmpty()) {
                        discreteQueue.removeFirst()
                    } else {
                        val m = pendingMoveEvent
                        pendingMoveEvent = null
                        m
                    }
                } finally {
                    touchLock.unlock()
                }

                if (eventToSend != null) {
                    val svc = rootService
                    val id = activeDisplayId
                    try {
                        if (svc != null && id > 0) {
                            svc.injectMotionEvent(eventToSend, id)
                        }
                    } catch (_: Throwable) {
                    } finally {
                        try {
                            eventToSend.recycle()
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }, "StretchTouchInjector").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun stopTouchDispatcher() {
        touchLock.lock()
        try {
            touchRunning = false
            while (discreteQueue.isNotEmpty()) {
                try {
                    discreteQueue.removeFirst().recycle()
                } catch (_: Throwable) {
                }
            }
            try {
                pendingMoveEvent?.recycle()
            } catch (_: Throwable) {
            }
            pendingMoveEvent = null
            touchCondition.signalAll()
        } finally {
            touchLock.unlock()
        }
        touchThread?.interrupt()
        touchThread = null
    }

    private fun enqueueTouchEvent(remapped: MotionEvent, actionMasked: Int) {
        touchLock.lock()
        try {
            if (!touchRunning) {
                remapped.recycle()
                return
            }
            if (actionMasked == MotionEvent.ACTION_MOVE) {
                pendingMoveEvent?.recycle()
                pendingMoveEvent = remapped
            } else {
                pendingMoveEvent?.let {
                    discreteQueue.addLast(it)
                    pendingMoveEvent = null
                }
                discreteQueue.addLast(remapped)
            }
            touchCondition.signal()
        } finally {
            touchLock.unlock()
        }
    }

    private fun updateBatteryTempPill() {
        try {
            val batt = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempTenths = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            if (tempTenths > 0) {
                val tempC = tempTenths / 10f
                btnControlPill.text = String.format(Locale.US, "• MENU • %.1f°C", tempC)
                btnControlPill.setTextColor(
                    when {
                        tempC >= 42.0f -> 0xFFF87171.toInt()
                        tempC >= 39.5f -> 0xFFFACC15.toInt()
                        else -> 0xFFE2E8F0.toInt()
                    }
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt().coerceAtLeast(1)
    }

    private fun applyCrosshairStyle() {
        if (!crosshairEnabled) {
            viewCrosshairDot.visibility = View.GONE
            return
        }
        val sizePx = dpToPx(crosshairSizeDp)
        val lp = viewCrosshairDot.layoutParams as FrameLayout.LayoutParams
        lp.width = sizePx
        lp.height = sizePx
        lp.gravity = Gravity.CENTER
        viewCrosshairDot.layoutParams = lp

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(crosshairColor)
            setStroke(dpToPx(1), 0xCC000000.toInt())
        }
        viewCrosshairDot.background = bg
        viewCrosshairDot.visibility = View.VISIBLE
    }

    private fun saveLivePrefs() {
        getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat(MainActivity.KEY_SENS_X, sensX)
            .putFloat(MainActivity.KEY_SENS_Y, sensY)
            .putBoolean(MainActivity.KEY_RIGHT_HALF, rightHalfOnly)
            .putBoolean(MainActivity.KEY_CROSSHAIR_ON, crosshairEnabled)
            .putInt(MainActivity.KEY_CROSSHAIR_SIZE, crosshairSizeDp)
            .putInt(MainActivity.KEY_CROSSHAIR_COLOR, crosshairColor)
            .putBoolean(KEY_LOCK_120HZ, lock120Hz)
            .apply()
    }

    private fun setupFullscreenWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = window.attributes
        lp.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.attributes = lp
        hideSystemBars()
    }

    private fun requestHighestRefreshMode() {
        try {
            val targetDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            }
            val bestMode = targetDisplay?.supportedModes?.maxByOrNull { it.refreshRate }
            if (bestMode != null) {
                val lp = window.attributes
                if (lp.preferredDisplayModeId != bestMode.modeId) {
                    lp.preferredDisplayModeId = bestMode.modeId
                    window.attributes = lp
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            requestHighestRefreshMode()
        }
    }

    private fun applySurfaceSizing() {
        val containerW = rootContainer.width
        val containerH = rootContainer.height
        if (containerW <= 0 || containerH <= 0) return

        val params = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (fullStretch) {
            params.width = FrameLayout.LayoutParams.MATCH_PARENT
            params.height = FrameLayout.LayoutParams.MATCH_PARENT
        } else {
            val targetRatio = virtWidth.toFloat() / virtHeight.toFloat()
            val containerRatio = containerW.toFloat() / containerH.toFloat()
            if (containerRatio > targetRatio) {
                params.height = containerH
                params.width = (containerH * targetRatio).toInt()
            } else {
                params.width = containerW
                params.height = (containerW / targetRatio).toInt()
            }
            params.gravity = Gravity.CENTER
        }
        surfaceView.layoutParams = params
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        holder.setFixedSize(virtWidth, virtHeight)
        val surface = holder.surface
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                surface.setFrameRate(120f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            } catch (_: Throwable) {
            }
        }
        renderSurface = surface

        if (sessionStarted && activeDisplayId > 0) {
            val svc = rootService
            bgExecutor.execute {
                try {
                    svc?.updateSurface(surface)
                } catch (_: Throwable) {
                }
            }
        } else {
            tryStartVirtualSession()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Fixed size already applied in surfaceCreated
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        renderSurface = null
        if (!isFinishing) {
            val svc = rootService
            bgExecutor.execute {
                try {
                    svc?.updateSurface(null)
                } catch (_: Throwable) {
                }
            }
        }
    }

    @Synchronized
    private fun tryStartVirtualSession() {
        val svc = rootService ?: return
        val surface = renderSurface ?: return
        if (sessionStarted || !surface.isValid) return
        sessionStarted = true

        runOnUiThread {
            tvOverlayStatus.text = "Membuat Virtual Display ${virtWidth}x${virtHeight} @ ${virtDpi}dpi..."
        }

        bgExecutor.execute {
            try {
                if (lock120Hz) {
                    svc.setRefreshRateLock(true)
                }

                val id = svc.createVirtualDisplay(surface, virtWidth, virtHeight, virtDpi)
                if (id <= 0) {
                    val err = svc.lastError ?: "Unknown error"
                    sessionStarted = false
                    runOnUiThread {
                        tvOverlayStatus.visibility = View.VISIBLE
                        tvOverlayStatus.text = "GAGAL MEMBUAT VIRTUAL DISPLAY:\n\n$err"
                    }
                    return@execute
                }

                activeDisplayId = id
                runOnUiThread {
                    tvOverlayStatus.text = "Display #$id aktif! Meluncurkan $targetPackage..."
                }

                val launched = svc.launchPackage(targetPackage, id)
                runOnUiThread {
                    if (launched) {
                        tvOverlayStatus.visibility = View.GONE
                    } else {
                        val err = svc.lastError ?: "Cek apakah package $targetPackage terinstall."
                        tvOverlayStatus.visibility = View.VISIBLE
                        tvOverlayStatus.text = "Display #$id aktif, tapi gagal launch $targetPackage:\n$err\n\nTap tombol menu di atas untuk coba lagi."
                    }
                }
            } catch (t: Throwable) {
                sessionStarted = false
                runOnUiThread {
                    tvOverlayStatus.visibility = View.VISIBLE
                    tvOverlayStatus.text = "Exception: ${t.javaClass.simpleName}: ${t.message}"
                }
            }
        }
    }

    private fun handleTouchInjection(view: View, src: MotionEvent) {
        val displayId = activeDisplayId
        if (displayId <= 0 || rootService == null) return

        val viewW = view.width.toFloat()
        val viewH = view.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val count = src.pointerCount
        if (count <= 0 || count > MAX_POINTERS) return

        val baseScaleX = virtWidth.toFloat() / viewW
        val baseScaleY = virtHeight.toFloat() / viewH
        val maxVirtX = (virtWidth - 1).toFloat()
        val maxVirtY = (virtHeight - 1).toFloat()

        val actionMasked = src.actionMasked
        val actionIndex = src.actionIndex

        if (actionMasked == MotionEvent.ACTION_DOWN) {
            activePointers.clear()
            val pid = src.getPointerId(0)
            val px = src.getX(0)
            val py = src.getY(0)
            val shouldCal = !rightHalfOnly || px >= viewW * 0.45f
            activePointers[pid] = PointerState(
                px, py,
                (px * baseScaleX).coerceIn(0f, maxVirtX),
                (py * baseScaleY).coerceIn(0f, maxVirtY),
                shouldCal
            )
        } else if (actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val pid = src.getPointerId(actionIndex)
            val px = src.getX(actionIndex)
            val py = src.getY(actionIndex)
            val shouldCal = !rightHalfOnly || px >= viewW * 0.45f
            activePointers[pid] = PointerState(
                px, py,
                (px * baseScaleX).coerceIn(0f, maxVirtX),
                (py * baseScaleY).coerceIn(0f, maxVirtY),
                shouldCal
            )
        }

        val useSensScaling = sensX != 1.0f || sensY != 1.0f

        for (i in 0 until count) {
            val prop = tempProps[i]
            val coord = tempCoords[i]
            src.getPointerProperties(i, prop)
            src.getPointerCoords(i, coord)

            val pid = prop.id
            val px = coord.x
            val py = coord.y

            var state = activePointers[pid]
            if (state == null) {
                val shouldCal = !rightHalfOnly || px >= viewW * 0.45f
                state = PointerState(
                    px, py,
                    (px * baseScaleX).coerceIn(0f, maxVirtX),
                    (py * baseScaleY).coerceIn(0f, maxVirtY),
                    shouldCal
                )
                activePointers[pid] = state
            } else {
                if (state.calibrate && useSensScaling) {
                    val dx = px - state.lastPhysX
                    val dy = py - state.lastPhysY
                    state.virtX = (state.virtX + dx * baseScaleX * sensX).coerceIn(0f, maxVirtX)
                    state.virtY = (state.virtY + dy * baseScaleY * sensY).coerceIn(0f, maxVirtY)
                } else {
                    state.virtX = (px * baseScaleX).coerceIn(0f, maxVirtX)
                    state.virtY = (py * baseScaleY).coerceIn(0f, maxVirtY)
                }
                state.lastPhysX = px
                state.lastPhysY = py
            }

            coord.x = state.virtX
            coord.y = state.virtY
            coord.touchMajor *= baseScaleX
            coord.touchMinor *= baseScaleY
        }

        val remapped = MotionEvent.obtain(
            src.downTime,
            src.eventTime,
            src.action,
            count,
            tempProps,
            tempCoords,
            src.metaState,
            src.buttonState,
            1.0f,
            1.0f,
            src.deviceId,
            src.edgeFlags,
            InputDevice.SOURCE_TOUCHSCREEN,
            src.flags
        )

        enqueueTouchEvent(remapped, actionMasked)

        if (actionMasked == MotionEvent.ACTION_POINTER_UP) {
            activePointers.remove(src.getPointerId(actionIndex))
        } else if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
            activePointers.clear()
        }
    }

    private fun showControlDialog() {
        val items = arrayOf(
            "Kalibrasi Recoil X/Y, 120Hz & Crosshair (Live)",
            "Launch / Fokus Ulang Game ($targetPackage)",
            "Kirim Tombol Back ke Game",
            "Tutup Sesi & Hancurkan Virtual Display"
        )
        AlertDialog.Builder(this)
            .setTitle("StretchLab (${virtWidth}x${virtHeight} | X:${String.format(Locale.US, "%.2f", sensX)} Y:${String.format(Locale.US, "%.2f", sensY)})")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showLiveCalibrationDialog()
                    1 -> {
                        val svc = rootService
                        if (svc != null && activeDisplayId > 0) {
                            bgExecutor.execute {
                                val ok = svc.launchPackage(targetPackage, activeDisplayId)
                                runOnUiThread {
                                    if (ok) {
                                        tvOverlayStatus.visibility = View.GONE
                                    } else {
                                        Toast.makeText(this, "Gagal launch $targetPackage", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    }
                    2 -> {
                        val svc = rootService
                        if (svc != null && activeDisplayId > 0) {
                            try {
                                svc.injectBackKey(activeDisplayId)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    3 -> cleanupAndExit()
                }
            }
            .setNegativeButton("Lanjut Main") { _, _ -> hideSystemBars() }
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun showLiveCalibrationDialog() {
        val pad = dpToPx(16)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dpToPx(10), pad, dpToPx(10))
        }

        val tvX = TextView(this).apply {
            text = String.format(Locale.US, "Sensitivitas X (Horizontal): %.2fx", sensX)
            setTextColor(0xFFFFFFFF.toInt())
        }
        val sbX = SeekBar(this).apply {
            max = 170
            progress = ((sensX - 0.30f) * 100f).roundToInt().coerceIn(0, 170)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    sensX = 0.30f + (p / 100f)
                    tvX.text = String.format(Locale.US, "Sensitivitas X (Horizontal): %.2fx", sensX)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val tvY = TextView(this).apply {
            text = String.format(Locale.US, "Sensitivitas Y (Vertikal / Recoil): %.2fx", sensY)
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, dpToPx(8), 0, 0)
        }
        val sbY = SeekBar(this).apply {
            max = 170
            progress = ((sensY - 0.30f) * 100f).roundToInt().coerceIn(0, 170)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    sensY = 0.30f + (p / 100f)
                    tvY.text = String.format(Locale.US, "Sensitivitas Y (Vertikal / Recoil): %.2fx", sensY)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpToPx(6), 0, dpToPx(6))
        }
        val btnAuto = Button(this).apply {
            text = "Auto 1:1 X/Y"
            setOnClickListener {
                val viewW = surfaceView.width.toFloat().coerceAtLeast(1f)
                val viewH = surfaceView.height.toFloat().coerceAtLeast(1f)
                val ratioY = ((virtWidth / viewW) / (virtHeight / viewH)).coerceIn(0.30f, 2.00f)
                sensX = 1.00f
                sensY = ratioY
                sbX.progress = ((sensX - 0.30f) * 100f).roundToInt().coerceIn(0, 170)
                sbY.progress = ((sensY - 0.30f) * 100f).roundToInt().coerceIn(0, 170)
            }
        }
        val btnReset = Button(this).apply {
            text = "Reset 1.00x"
            setOnClickListener {
                sensX = 1.00f
                sensY = 1.00f
                sbX.progress = 70
                sbY.progress = 70
            }
        }
        quickRow.addView(btnAuto, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        quickRow.addView(btnReset, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val cbLock120 = CheckBox(this).apply {
            text = "Kunci Refresh Rate 120Hz HyperOS (Root)"
            isChecked = lock120Hz
            setTextColor(0xFF4ADE80.toInt())
            setOnCheckedChangeListener { _, checked ->
                lock120Hz = checked
                val svc = rootService
                bgExecutor.execute {
                    try {
                        svc?.setRefreshRateLock(checked)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        val cbRightOnly = CheckBox(this).apply {
            text = "Hanya Area Kanan (Jaga Joystick Kiri 1:1)"
            isChecked = rightHalfOnly
            setTextColor(0xFFE2E8F0.toInt())
            setOnCheckedChangeListener { _, checked -> rightHalfOnly = checked }
        }

        val cbCrosshair = CheckBox(this).apply {
            text = "Tampilkan Crosshair Dot Tengah"
            isChecked = crosshairEnabled
            setTextColor(0xFFE2E8F0.toInt())
            setOnCheckedChangeListener { _, checked ->
                crosshairEnabled = checked
                applyCrosshairStyle()
            }
        }

        val tvSize = TextView(this).apply {
            text = "Ukuran Crosshair Dot: $crosshairSizeDp dp"
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, dpToPx(6), 0, 0)
        }
        val sbSize = SeekBar(this).apply {
            max = 10
            progress = (crosshairSizeDp - 2).coerceIn(0, 10)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    crosshairSizeDp = p + 2
                    tvSize.text = "Ukuran Crosshair Dot: $crosshairSizeDp dp"
                    applyCrosshairStyle()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpToPx(6), 0, 0)
        }
        val colorChoices = listOf(
            "Hj" to MainActivity.COLOR_GREEN,
            "Mr" to MainActivity.COLOR_RED,
            "Cy" to MainActivity.COLOR_CYAN,
            "Kn" to MainActivity.COLOR_YELLOW,
            "Pt" to MainActivity.COLOR_WHITE
        )
        for ((label, col) in colorChoices) {
            val b = Button(this).apply {
                text = label
                setTextColor(col)
                setOnClickListener {
                    crosshairColor = col
                    crosshairEnabled = true
                    cbCrosshair.isChecked = true
                    applyCrosshairStyle()
                }
            }
            colorRow.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        container.addView(tvX)
        container.addView(sbX)
        container.addView(tvY)
        container.addView(sbY)
        container.addView(quickRow)
        container.addView(cbLock120)
        container.addView(cbRightOnly)
        container.addView(cbCrosshair)
        container.addView(tvSize)
        container.addView(sbSize)
        container.addView(colorRow)

        val scroll = ScrollView(this).apply { addView(container) }

        AlertDialog.Builder(this)
            .setTitle("Kalibrasi Recoil, 120Hz & Crosshair")
            .setView(scroll)
            .setPositiveButton("Simpan & Lanjut Main") { _, _ ->
                saveLivePrefs()
                activePointers.clear()
                hideSystemBars()
            }
            .setOnDismissListener {
                saveLivePrefs()
                hideSystemBars()
            }
            .show()
    }

    private fun cleanupAndExit() {
        val svc = rootService
        bgExecutor.execute {
            try {
                svc?.destroyVirtualDisplay()
            } catch (_: Throwable) {
            }
            runOnUiThread {
                finish()
            }
        }
    }

    override fun onDestroy() {
        tempHandler.removeCallbacksAndMessages(null)
        stopTouchDispatcher()
        try {
            rootService?.destroyVirtualDisplay()
        } catch (_: Throwable) {
        }
        if (isBound) {
            try {
                RootService.unbind(serviceConnection)
            } catch (_: Throwable) {
            }
            isBound = false
        }
        renderSurface = null
        bgExecutor.shutdownNow()
        super.onDestroy()
    }
}
