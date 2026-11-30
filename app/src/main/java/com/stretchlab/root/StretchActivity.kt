package com.stretchlab.root

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.topjohnwu.superuser.ipc.RootService
import java.util.concurrent.Executors

class StretchActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {

    companion object {
        const val EXTRA_PACKAGE = "extra_package"
        const val EXTRA_WIDTH = "extra_width"
        const val EXTRA_HEIGHT = "extra_height"
        const val EXTRA_DPI = "extra_dpi"
        const val EXTRA_FULL_STRETCH = "extra_full_stretch"
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnControlPill: TextView

    private var targetPackage = "com.tencent.ig"
    private var virtWidth = 1704
    private var virtHeight = 1280
    private var virtDpi = 400
    private var fullStretch = true

    private var rootService: IDisplayRootService? = null
    private var renderSurface: Surface? = null
    private var activeDisplayId = -1
    private var isBound = false
    private var sessionStarted = false

    private val bgExecutor = Executors.newSingleThreadExecutor()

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

        setupFullscreenWindow()
        setContentView(R.layout.activity_stretch)

        rootContainer = findViewById(R.id.rootContainer)
        textureView = findViewById(R.id.textureView)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnControlPill = findViewById(R.id.btnControlPill)

        textureView.surfaceTextureListener = this
        textureView.setOnTouchListener { view, event ->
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
            applyTextureSizing()
        }

        tvOverlayStatus.text = "Menghubungkan RootService (KernelSU)..."
        val svcIntent = Intent(this, DisplayRootService::class.java)
        RootService.bind(svcIntent, serviceConnection)
        isBound = true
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

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun applyTextureSizing() {
        val containerW = rootContainer.width
        val containerH = rootContainer.height
        if (containerW <= 0 || containerH <= 0) return

        val params = textureView.layoutParams as FrameLayout.LayoutParams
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
        textureView.layoutParams = params
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        st.setDefaultBufferSize(virtWidth, virtHeight)
        renderSurface?.release()
        renderSurface = Surface(st)
        tryStartVirtualSession()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
        st.setDefaultBufferSize(virtWidth, virtHeight)
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        renderSurface?.release()
        renderSurface = null
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
        // Frame rendered natively by GPU SurfaceFlinger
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
        val svc = rootService ?: return
        val displayId = activeDisplayId
        if (displayId <= 0) return

        val viewW = view.width.toFloat()
        val viewH = view.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val scaleX = virtWidth.toFloat() / viewW
        val scaleY = virtHeight.toFloat() / viewH
        val count = src.pointerCount

        val props = Array(count) { i ->
            MotionEvent.PointerProperties().also { src.getPointerProperties(i, it) }
        }
        val coords = Array(count) { i ->
            MotionEvent.PointerCoords().also {
                src.getPointerCoords(i, it)
                it.x = (it.x * scaleX).coerceIn(0f, (virtWidth - 1).toFloat())
                it.y = (it.y * scaleY).coerceIn(0f, (virtHeight - 1).toFloat())
                it.touchMajor *= scaleX
                it.touchMinor *= scaleY
            }
        }

        val remapped = MotionEvent.obtain(
            src.downTime,
            src.eventTime,
            src.action,
            count,
            props,
            coords,
            src.metaState,
            src.buttonState,
            1.0f,
            1.0f,
            src.deviceId,
            src.edgeFlags,
            InputDevice.SOURCE_TOUCHSCREEN,
            src.flags
        )

        try {
            svc.injectMotionEvent(remapped, displayId)
        } catch (_: Throwable) {
        } finally {
            remapped.recycle()
        }
    }

    private fun showControlDialog() {
        val items = arrayOf(
            "Launch / Fokus Ulang Game ($targetPackage)",
            "Kirim Tombol Back ke Game",
            "Tutup Sesi & Hancurkan Virtual Display"
        )
        AlertDialog.Builder(this)
            .setTitle("StretchLab (${virtWidth}x${virtHeight} | ID: $activeDisplayId)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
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
                    1 -> {
                        val svc = rootService
                        if (svc != null && activeDisplayId > 0) {
                            try {
                                svc.injectBackKey(activeDisplayId)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    2 -> {
                        cleanupAndExit()
                    }
                }
            }
            .setNegativeButton("Lanjut Main") { _, _ -> hideSystemBars() }
            .setOnDismissListener { hideSystemBars() }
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
        renderSurface?.release()
        renderSurface = null
        bgExecutor.shutdownNow()
        super.onDestroy()
    }
}
