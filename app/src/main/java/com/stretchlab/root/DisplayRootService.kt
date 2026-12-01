package com.stretchlab.root

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.topjohnwu.superuser.ipc.RootService
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method

class DisplayRootService : RootService() {

    companion object {
        private const val FLAG_PUBLIC = 1 shl 0
        private const val FLAG_PRESENTATION = 1 shl 1
        private const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10
        private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        private const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13

        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
    }

    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var lastErrorMessage: String = ""

    private var inputManagerObj: Any? = null
    private var injectInputEventMethod: Method? = null
    private var setDisplayIdMethod: Method? = null
    private var inputInitDone = false

    private val threadBoosted = ThreadLocal<Boolean>()
    private val espReader = EspMemoryReader()

    private var refreshRateLocked = false
    private var origMinRefresh: String? = null
    private var origPeakRefresh: String? = null
    private var origUserRefresh: String? = null

    private class FakePackageContext(
        base: Context,
        private val spoofPkg: String
    ) : ContextWrapper(base) {
        override fun getPackageName(): String = spoofPkg
        override fun getOpPackageName(): String = spoofPkg
        override fun getAttributionTag(): String? = null
    }

    override fun onAttach(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
            } catch (_: Throwable) {
            }
        }
        return super.onAttach(base)
    }

    private fun ensureInputReflection() {
        if (inputInitDone) return
        synchronized(this) {
            if (inputInitDone) return
            try {
                val imClass = try {
                    Class.forName("android.hardware.input.InputManagerGlobal")
                } catch (_: ClassNotFoundException) {
                    Class.forName("android.hardware.input.InputManager")
                }
                inputManagerObj = imClass.getMethod("getInstance").invoke(null)
                injectInputEventMethod = imClass.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                ).apply { isAccessible = true }
                setDisplayIdMethod = InputEvent::class.java.getMethod(
                    "setDisplayId",
                    Int::class.javaPrimitiveType
                ).apply { isAccessible = true }
            } catch (t: Throwable) {
                lastErrorMessage = "InputManager reflection failed: ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                inputInitDone = true
            }
        }
    }

    private fun buildDisplayManager(pkgName: String?): DisplayManager {
        if (pkgName == null) {
            return applicationContext.getSystemService(DisplayManager::class.java)
        }
        val fakeCtx = FakePackageContext(applicationContext, pkgName)
        return try {
            val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            ctor.isAccessible = true
            ctor.newInstance(fakeCtx)
        } catch (_: Throwable) {
            applicationContext.getSystemService(DisplayManager::class.java)
        }
    }

    private fun getSystemSetting(key: String): String? {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("settings", "get", "system", key))
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readLine()?.trim() }
            proc.waitFor()
            if (out.isNullOrEmpty() || out == "null") null else out
        } catch (_: Throwable) {
            null
        }
    }

    private fun putOrDeleteSystemSetting(key: String, value: String?) {
        try {
            val cmd = if (value == null) {
                arrayOf("settings", "delete", "system", key)
            } else {
                arrayOf("settings", "put", "system", key, value)
            }
            Runtime.getRuntime().exec(cmd).waitFor()
        } catch (_: Throwable) {
        }
    }

    private fun applyRefreshRateLockInternal(enable: Boolean) {
        synchronized(this) {
            if (enable) {
                if (!refreshRateLocked) {
                    origMinRefresh = getSystemSetting("min_refresh_rate")
                    origPeakRefresh = getSystemSetting("peak_refresh_rate")
                    origUserRefresh = getSystemSetting("user_refresh_rate")
                    refreshRateLocked = true
                }
                putOrDeleteSystemSetting("min_refresh_rate", "120")
                putOrDeleteSystemSetting("peak_refresh_rate", "120")
                putOrDeleteSystemSetting("user_refresh_rate", "120")
            } else if (refreshRateLocked) {
                putOrDeleteSystemSetting("min_refresh_rate", origMinRefresh)
                putOrDeleteSystemSetting("peak_refresh_rate", origPeakRefresh)
                putOrDeleteSystemSetting("user_refresh_rate", origUserRefresh)
                refreshRateLocked = false
            }
        }
    }

    private val binder = object : IDisplayRootService.Stub() {

        override fun createVirtualDisplay(
            surface: Surface?,
            width: Int,
            height: Int,
            dpi: Int
        ): Int {
            if (surface == null || !surface.isValid) {
                lastErrorMessage = "Surface invalid atau null."
                return -1
            }

            try {
                virtualDisplay?.release()
            } catch (_: Throwable) {
            }
            virtualDisplay = null
            lastErrorMessage = ""

            val flagCandidates = intArrayOf(
                FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP or
                    FLAG_ALWAYS_UNLOCKED or FLAG_TOUCH_FEEDBACK_DISABLED,
                FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    FLAG_TRUSTED,
                FLAG_PUBLIC or FLAG_PRESENTATION or FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or FLAG_DESTROY_CONTENT_ON_REMOVAL
            )

            val pkgCandidates = listOf<String?>(
                "root",
                "com.android.shell",
                applicationContext.packageName,
                "android",
                null
            )

            val errors = StringBuilder()

            for (flags in flagCandidates) {
                for (pkg in pkgCandidates) {
                    try {
                        val dm = buildDisplayManager(pkg)
                        val vd = dm.createVirtualDisplay(
                            "StretchLabVD",
                            width,
                            height,
                            dpi,
                            surface,
                            flags
                        )
                        if (vd != null && vd.display != null && vd.display.displayId > 0) {
                            virtualDisplay = vd
                            ensureInputReflection()
                            return vd.display.displayId
                        } else {
                            vd?.release()
                            errors.append("[$pkg|0x${Integer.toHexString(flags)}] returned null/displayId=0\n")
                        }
                    } catch (t: Throwable) {
                        val rootCause = t.cause ?: t
                        errors.append("[$pkg|0x${Integer.toHexString(flags)}] ${rootCause.javaClass.simpleName}: ${rootCause.message}\n")
                    }
                }
            }

            lastErrorMessage = errors.toString().take(1500)
            return -1
        }

        override fun updateSurface(surface: Surface?) {
            try {
                virtualDisplay?.surface = surface
            } catch (_: Throwable) {
            }
        }

        override fun getLastError(): String = lastErrorMessage

        override fun launchPackage(packageName: String?, displayId: Int): Boolean {
            if (packageName.isNullOrBlank() || displayId <= 0) return false
            return try {
                val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
                val component = launchIntent?.component?.flattenToShortString()

                val cmds = mutableListOf<Array<String>>()
                if (!component.isNullOrBlank()) {
                    cmds.add(
                        arrayOf(
                            "am", "start",
                            "--display", displayId.toString(),
                            "--windowingMode", "1",
                            "-f", "0x10200000",
                            "-n", component
                        )
                    )
                    cmds.add(
                        arrayOf(
                            "am", "start",
                            "--display", displayId.toString(),
                            "-f", "0x10200000",
                            "-n", component
                        )
                    )
                }
                cmds.add(
                    arrayOf(
                        "am", "start",
                        "--display", displayId.toString(),
                        "-a", "android.intent.action.MAIN",
                        "-c", "android.intent.category.LAUNCHER",
                        packageName
                    )
                )

                for (cmd in cmds) {
                    val proc = Runtime.getRuntime().exec(cmd)
                    val exitCode = proc.waitFor()
                    if (exitCode == 0) {
                        return true
                    }
                }
                false
            } catch (t: Throwable) {
                lastErrorMessage = "Launch failed: ${t.message}"
                false
            }
        }

        override fun injectMotionEvent(event: MotionEvent?, displayId: Int) {
            if (event == null || displayId <= 0) return
            if (threadBoosted.get() != true) {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                } catch (_: Throwable) {
                }
                threadBoosted.set(true)
            }
            try {
                ensureInputReflection()
                val im = inputManagerObj ?: return
                val inject = injectInputEventMethod ?: return
                val setDisplay = setDisplayIdMethod ?: return

                setDisplay.invoke(event, displayId)
                inject.invoke(im, event, INJECT_INPUT_EVENT_MODE_ASYNC)
            } catch (_: Throwable) {
            } finally {
                try {
                    event.recycle()
                } catch (_: Throwable) {
                }
            }
        }

        override fun injectBackKey(displayId: Int) {
            if (displayId <= 0) return
            try {
                ensureInputReflection()
                val im = inputManagerObj
                val inject = injectInputEventMethod
                val setDisplay = setDisplayIdMethod
                if (im != null && inject != null && setDisplay != null) {
                    val now = SystemClock.uptimeMillis()
                    val down = KeyEvent(
                        now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK,
                        0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD
                    )
                    val up = KeyEvent(
                        now, now + 20, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK,
                        0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD
                    )
                    setDisplay.invoke(down, displayId)
                    setDisplay.invoke(up, displayId)
                    inject.invoke(im, down, INJECT_INPUT_EVENT_MODE_ASYNC)
                    inject.invoke(im, up, INJECT_INPUT_EVENT_MODE_ASYNC)
                    return
                }
                Runtime.getRuntime().exec(
                    arrayOf("input", "-d", displayId.toString(), "keyevent", "4")
                ).waitFor()
            } catch (_: Throwable) {
            }
        }

        override fun setRefreshRateLock(enable: Boolean) {
            applyRefreshRateLockInternal(enable)
        }

        override fun readEspFrame(packageName: String?, offsets: LongArray?): FloatArray? {
            if (packageName.isNullOrBlank() || offsets == null) return null
            return try {
                espReader.readFrame(packageName, offsets)
            } catch (_: Throwable) {
                null
            }
        }

        override fun closeEspReader() {
            espReader.close()
        }

        override fun destroyVirtualDisplay() {
            espReader.close()
            applyRefreshRateLockInternal(false)
            try {
                virtualDisplay?.release()
            } catch (_: Throwable) {
            } finally {
                virtualDisplay = null
            }
        }

        override fun getActiveDisplayId(): Int {
            return virtualDisplay?.display?.displayId ?: -1
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onUnbind(intent: Intent): Boolean {
        espReader.close()
        applyRefreshRateLockInternal(false)
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        return false
    }

    override fun onDestroy() {
        espReader.close()
        applyRefreshRateLockInternal(false)
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        super.onDestroy()
    }
}
