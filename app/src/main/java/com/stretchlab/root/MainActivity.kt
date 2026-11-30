package com.stretchlab.root

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.chip.Chip
import com.google.android.material.switchmaterial.SwitchMaterial
import com.topjohnwu.superuser.Shell
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS_NAME = "stretchlab_prefs"
        const val KEY_PKG = "pkg"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_DPI = "dpi"
        const val KEY_STRETCH = "full_stretch"
        const val KEY_SENS_X = "sens_x"
        const val KEY_SENS_Y = "sens_y"
        const val KEY_RIGHT_HALF = "right_half_only"
        const val KEY_CROSSHAIR_ON = "crosshair_enabled"
        const val KEY_CROSSHAIR_SIZE = "crosshair_size"
        const val KEY_CROSSHAIR_COLOR = "crosshair_color"

        const val COLOR_GREEN = 0xFF00FF66.toInt()
        const val COLOR_RED = 0xFFFF3B30.toInt()
        const val COLOR_CYAN = 0xFF00E5FF.toInt()
        const val COLOR_YELLOW = 0xFFFFD60A.toInt()
        const val COLOR_WHITE = 0xFFFFFFFF.toInt()
    }

    private lateinit var tvRootStatus: TextView
    private lateinit var tvDeviceInfo: TextView
    private lateinit var etPackage: EditText
    private lateinit var etWidth: EditText
    private lateinit var etHeight: EditText
    private lateinit var etDpi: EditText
    private lateinit var switchStretch: SwitchMaterial

    private lateinit var btnAutoSyncXY: Button
    private lateinit var btnResetXY: Button
    private lateinit var tvSensXValue: TextView
    private lateinit var sbSensX: SeekBar
    private lateinit var tvSensYValue: TextView
    private lateinit var sbSensY: SeekBar
    private lateinit var switchRightHalfOnly: SwitchMaterial

    private lateinit var switchCrosshair: SwitchMaterial
    private lateinit var tvCrosshairSizeValue: TextView
    private lateinit var sbCrosshairSize: SeekBar
    private lateinit var btnLaunch: Button

    private var hasRoot = false
    private var selectedCrosshairColor = COLOR_GREEN

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvRootStatus = findViewById(R.id.tvRootStatus)
        tvDeviceInfo = findViewById(R.id.tvDeviceInfo)
        etPackage = findViewById(R.id.etPackage)
        etWidth = findViewById(R.id.etWidth)
        etHeight = findViewById(R.id.etHeight)
        etDpi = findViewById(R.id.etDpi)
        switchStretch = findViewById(R.id.switchStretch)

        btnAutoSyncXY = findViewById(R.id.btnAutoSyncXY)
        btnResetXY = findViewById(R.id.btnResetXY)
        tvSensXValue = findViewById(R.id.tvSensXValue)
        sbSensX = findViewById(R.id.sbSensX)
        tvSensYValue = findViewById(R.id.tvSensYValue)
        sbSensY = findViewById(R.id.sbSensY)
        switchRightHalfOnly = findViewById(R.id.switchRightHalfOnly)

        switchCrosshair = findViewById(R.id.switchCrosshair)
        tvCrosshairSizeValue = findViewById(R.id.tvCrosshairSizeValue)
        sbCrosshairSize = findViewById(R.id.sbCrosshairSize)
        btnLaunch = findViewById(R.id.btnLaunch)

        showDeviceMetrics()
        setupGameChips()
        setupPresets()
        setupCalibrationControls()
        setupCrosshairControls()
        loadSavedPrefs()
        checkRootAccess()

        btnLaunch.setOnClickListener {
            if (!hasRoot) {
                Toast.makeText(
                    this,
                    "Akses root belum aktif. Buka KernelSU Manager -> Superuser -> izinkan StretchLab Root.",
                    Toast.LENGTH_LONG
                ).show()
                checkRootAccess()
                return@setOnClickListener
            }

            val pkg = etPackage.text.toString().trim()
            val w = etWidth.text.toString().toIntOrNull() ?: 1704
            val h = etHeight.text.toString().toIntOrNull() ?: 1280
            val dpi = etDpi.text.toString().toIntOrNull() ?: 400

            if (pkg.isEmpty()) {
                Toast.makeText(this, "Package name tidak boleh kosong.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (w < 480 || h < 480 || dpi < 120) {
                Toast.makeText(this, "Resolusi/DPI tidak valid.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val sensX = progressToSens(sbSensX.progress)
            val sensY = progressToSens(sbSensY.progress)
            val rightHalf = switchRightHalfOnly.isChecked
            val chOn = switchCrosshair.isChecked
            val chSize = sbCrosshairSize.progress + 2

            savePrefs(pkg, w, h, dpi, switchStretch.isChecked, sensX, sensY, rightHalf, chOn, chSize, selectedCrosshairColor)

            val intent = Intent(this, StretchActivity::class.java).apply {
                putExtra(StretchActivity.EXTRA_PACKAGE, pkg)
                putExtra(StretchActivity.EXTRA_WIDTH, w)
                putExtra(StretchActivity.EXTRA_HEIGHT, h)
                putExtra(StretchActivity.EXTRA_DPI, dpi)
                putExtra(StretchActivity.EXTRA_FULL_STRETCH, switchStretch.isChecked)
                putExtra(StretchActivity.EXTRA_SENS_X, sensX)
                putExtra(StretchActivity.EXTRA_SENS_Y, sensY)
                putExtra(StretchActivity.EXTRA_RIGHT_HALF_ONLY, rightHalf)
                putExtra(StretchActivity.EXTRA_CROSSHAIR_ENABLED, chOn)
                putExtra(StretchActivity.EXTRA_CROSSHAIR_SIZE, chSize)
                putExtra(StretchActivity.EXTRA_CROSSHAIR_COLOR, selectedCrosshairColor)
            }
            startActivity(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        loadSavedPrefs()
    }

    private fun progressToSens(progress: Int): Float = 0.30f + (progress / 100f)

    private fun sensToProgress(sens: Float): Int =
        ((sens - 0.30f) * 100f).roundToInt().coerceIn(0, 170)

    private fun updateSensLabels() {
        val sx = progressToSens(sbSensX.progress)
        val sy = progressToSens(sbSensY.progress)
        tvSensXValue.text = String.format(Locale.US, "Sensitivitas X (Horizontal): %.2fx", sx)
        tvSensYValue.text = String.format(Locale.US, "Sensitivitas Y (Vertikal / Recoil): %.2fx", sy)
    }

    private fun setupCalibrationControls() {
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSensLabels()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }
        sbSensX.setOnSeekBarChangeListener(listener)
        sbSensY.setOnSeekBarChangeListener(listener)

        btnAutoSyncXY.setOnClickListener {
            val dm = resources.displayMetrics
            val physLong = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
            val physShort = minOf(dm.widthPixels, dm.heightPixels).toFloat()
            val virtW = (etWidth.text.toString().toIntOrNull() ?: 1704).toFloat()
            val virtH = (etHeight.text.toString().toIntOrNull() ?: 1280).toFloat()

            val ratioY = ((virtW / physLong) / (virtH / physShort)).coerceIn(0.30f, 2.00f)
            sbSensX.progress = sensToProgress(1.00f)
            sbSensY.progress = sensToProgress(ratioY)
            updateSensLabels()
            Toast.makeText(
                this,
                String.format(Locale.US, "Auto 1:1 aktif: X = 1.00x, Y = %.2fx", ratioY),
                Toast.LENGTH_SHORT
            ).show()
        }

        btnResetXY.setOnClickListener {
            sbSensX.progress = sensToProgress(1.00f)
            sbSensY.progress = sensToProgress(1.00f)
            updateSensLabels()
        }
    }

    private fun setupCrosshairControls() {
        sbCrosshairSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tvCrosshairSizeValue.text = "Ukuran Dot: ${progress + 2} dp"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        findViewById<Chip>(R.id.chipColorGreen).setOnClickListener { selectedCrosshairColor = COLOR_GREEN }
        findViewById<Chip>(R.id.chipColorRed).setOnClickListener { selectedCrosshairColor = COLOR_RED }
        findViewById<Chip>(R.id.chipColorCyan).setOnClickListener { selectedCrosshairColor = COLOR_CYAN }
        findViewById<Chip>(R.id.chipColorYellow).setOnClickListener { selectedCrosshairColor = COLOR_YELLOW }
        findViewById<Chip>(R.id.chipColorWhite).setOnClickListener { selectedCrosshairColor = COLOR_WHITE }
    }

    private fun loadSavedPrefs() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pkg = prefs.getString(KEY_PKG, "com.tencent.ig") ?: "com.tencent.ig"
        etPackage.setText(pkg)
        etWidth.setText(prefs.getInt(KEY_WIDTH, 1704).toString())
        etHeight.setText(prefs.getInt(KEY_HEIGHT, 1280).toString())
        etDpi.setText(prefs.getInt(KEY_DPI, 400).toString())
        switchStretch.isChecked = prefs.getBoolean(KEY_STRETCH, true)

        sbSensX.progress = sensToProgress(prefs.getFloat(KEY_SENS_X, 1.00f))
        sbSensY.progress = sensToProgress(prefs.getFloat(KEY_SENS_Y, 1.00f))
        updateSensLabels()
        switchRightHalfOnly.isChecked = prefs.getBoolean(KEY_RIGHT_HALF, true)

        switchCrosshair.isChecked = prefs.getBoolean(KEY_CROSSHAIR_ON, false)
        val chSize = prefs.getInt(KEY_CROSSHAIR_SIZE, 4).coerceIn(2, 12)
        sbCrosshairSize.progress = chSize - 2
        tvCrosshairSizeValue.text = "Ukuran Dot: $chSize dp"

        selectedCrosshairColor = prefs.getInt(KEY_CROSSHAIR_COLOR, COLOR_GREEN)
        when (selectedCrosshairColor) {
            COLOR_RED -> findViewById<Chip>(R.id.chipColorRed).isChecked = true
            COLOR_CYAN -> findViewById<Chip>(R.id.chipColorCyan).isChecked = true
            COLOR_YELLOW -> findViewById<Chip>(R.id.chipColorYellow).isChecked = true
            COLOR_WHITE -> findViewById<Chip>(R.id.chipColorWhite).isChecked = true
            else -> findViewById<Chip>(R.id.chipColorGreen).isChecked = true
        }
    }

    private fun savePrefs(
        pkg: String, w: Int, h: Int, dpi: Int, stretch: Boolean,
        sensX: Float, sensY: Float, rightHalf: Boolean,
        chOn: Boolean, chSize: Int, chColor: Int
    ) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PKG, pkg)
            .putInt(KEY_WIDTH, w)
            .putInt(KEY_HEIGHT, h)
            .putInt(KEY_DPI, dpi)
            .putBoolean(KEY_STRETCH, stretch)
            .putFloat(KEY_SENS_X, sensX)
            .putFloat(KEY_SENS_Y, sensY)
            .putBoolean(KEY_RIGHT_HALF, rightHalf)
            .putBoolean(KEY_CROSSHAIR_ON, chOn)
            .putInt(KEY_CROSSHAIR_SIZE, chSize)
            .putInt(KEY_CROSSHAIR_COLOR, chColor)
            .apply()
    }

    private fun showDeviceMetrics() {
        val dm = resources.displayMetrics
        val longSide = maxOf(dm.widthPixels, dm.heightPixels)
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        tvDeviceInfo.text = "Device: ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | Layar: ${longSide}x${shortSide}"
    }

    private fun checkRootAccess() {
        tvRootStatus.text = "Mengecek akses Root (KernelSU)..."
        Shell.getShell { shell ->
            hasRoot = shell.isRoot
            runOnUiThread {
                if (hasRoot) {
                    tvRootStatus.text = "ROOT AKTIF (UID 0) — Siap membuat Virtual Display"
                    tvRootStatus.setTextColor(0xFF4ADE80.toInt())
                } else {
                    tvRootStatus.text = "ROOT DITOLAK — Aktifkan izin di KernelSU Manager -> Superuser"
                    tvRootStatus.setTextColor(0xFFF87171.toInt())
                }
            }
        }
    }

    private fun setupGameChips() {
        findViewById<Chip>(R.id.chipPubgGlobal).setOnClickListener {
            etPackage.setText("com.tencent.ig")
        }
        findViewById<Chip>(R.id.chipPubgCn).setOnClickListener {
            etPackage.setText("com.tencent.tmgp.pubgmhd")
        }
        findViewById<Chip>(R.id.chipPubgKr).setOnClickListener {
            etPackage.setText("com.pubg.krmobile")
        }
        findViewById<Chip>(R.id.chipPubgVn).setOnClickListener {
            etPackage.setText("com.vng.pubgmobile")
        }
        findViewById<Chip>(R.id.chipPubgTw).setOnClickListener {
            etPackage.setText("com.rekoo.pubgm")
        }
    }

    private fun setupPresets() {
        findViewById<Chip>(R.id.chipPresetSharp).setOnClickListener {
            etWidth.setText("1704")
            etHeight.setText("1280")
            etDpi.setText("400")
        }
        findViewById<Chip>(R.id.chipPresetClassic).setOnClickListener {
            etWidth.setText("1440")
            etHeight.setText("1080")
            etDpi.setText("320")
        }
        findViewById<Chip>(R.id.chipPreset54).setOnClickListener {
            etWidth.setText("1600")
            etHeight.setText("1280")
            etDpi.setText("380")
        }
        findViewById<Chip>(R.id.chipPreset11).setOnClickListener {
            etWidth.setText("1280")
            etHeight.setText("1280")
            etDpi.setText("360")
        }
    }
}
