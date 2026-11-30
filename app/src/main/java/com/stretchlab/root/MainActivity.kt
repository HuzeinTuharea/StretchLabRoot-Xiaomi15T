package com.stretchlab.root

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.chip.Chip
import com.google.android.material.switchmaterial.SwitchMaterial
import com.topjohnwu.superuser.Shell

class MainActivity : AppCompatActivity() {

    private lateinit var tvRootStatus: TextView
    private lateinit var tvDeviceInfo: TextView
    private lateinit var etPackage: EditText
    private lateinit var etWidth: EditText
    private lateinit var etHeight: EditText
    private lateinit var etDpi: EditText
    private lateinit var switchStretch: SwitchMaterial
    private lateinit var btnLaunch: Button

    private var hasRoot = false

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
        btnLaunch = findViewById(R.id.btnLaunch)

        showDeviceMetrics()
        setupPresets()
        setupGameChips()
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

            val intent = Intent(this, StretchActivity::class.java).apply {
                putExtra(StretchActivity.EXTRA_PACKAGE, pkg)
                putExtra(StretchActivity.EXTRA_WIDTH, w)
                putExtra(StretchActivity.EXTRA_HEIGHT, h)
                putExtra(StretchActivity.EXTRA_DPI, dpi)
                putExtra(StretchActivity.EXTRA_FULL_STRETCH, switchStretch.isChecked)
            }
            startActivity(intent)
        }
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
        // Default: 1704x1280 (Native 4:3 untuk layar 1280p Xiaomi 15T)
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
