package com.stretchlab.root

import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.FileReader
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EspMemoryReader {

    companion object {
        const val STATUS_OK = 1f
        const val STATUS_NO_PID = -1f
        const val STATUS_NO_LIBUE4 = -2f
        const val STATUS_MEM_DENIED = -3f
        const val STATUS_BAD_WORLD = -4f
        const val STATUS_BAD_MATRIX = -5f

        private const val MAX_SCAN_ACTORS = 1200
        private const val MAX_OUTPUT_ENEMIES = 64
        private const val HEADER_FLOATS = 20
        private const val FLOATS_PER_ENTITY = 6
    }

    private var cachedPkg: String = ""
    private var cachedPid: Int = -1
    private var cachedLibBase: Long = 0L
    private var memFd: FileDescriptor? = null

    private val rawBuf = ByteArray(64)
    private val byteBuf = ByteBuffer.wrap(rawBuf).order(ByteOrder.LITTLE_ENDIAN)
    private val matrixFloats = FloatArray(16)
    private val outFloats = FloatArray(HEADER_FLOATS + MAX_OUTPUT_ENEMIES * FLOATS_PER_ENTITY)

    // ARM64 Android 11-16 TBI (Top Byte Ignore / Scudo heap tag) stripper
    private fun cleanAddr(addr: Long): Long {
        val stripped = addr and 0x0000FFFFFFFFFFFFL
        return if (stripped in 0x10000000L..0x00007FFFFFFFFFFFL) stripped else 0L
    }

    private fun ensureAttached(packageName: String): Float {
        if (cachedPkg == packageName && cachedPid > 0 && cachedLibBase > 0L && memFd != null) {
            if (File("/proc/$cachedPid/cmdline").exists()) {
                return STATUS_OK
            }
            close()
        }

        close()
        cachedPkg = packageName

        val pid = findPidByPackage(packageName)
        if (pid <= 0) return STATUS_NO_PID
        cachedPid = pid

        val base = findModuleBase(pid, "libUE4.so")
        if (base <= 0L) {
            close()
            return STATUS_NO_LIBUE4
        }
        cachedLibBase = base

        return try {
            memFd = Os.open("/proc/$pid/mem", OsConstants.O_RDONLY, 0)
            STATUS_OK
        } catch (_: Throwable) {
            close()
            STATUS_MEM_DENIED
        }
    }

    private fun findPidByPackage(targetPkg: String): Int {
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return -1
        for (entry in entries) {
            val name = entry.name
            val pid = name.toIntOrNull() ?: continue
            val cmdFile = File(entry, "cmdline")
            if (!cmdFile.canRead()) continue
            try {
                val raw = cmdFile.readBytes()
                if (raw.isEmpty()) continue
                var end = raw.indexOf(0.toByte())
                if (end < 0) end = raw.size
                val cmdline = String(raw, 0, end).trim()
                if (cmdline == targetPkg) {
                    return pid
                }
            } catch (_: Throwable) {
            }
        }
        return -1
    }

    private fun findModuleBase(pid: Int, moduleName: String): Long {
        val mapsFile = File("/proc/$pid/maps")
        if (!mapsFile.canRead()) return 0L
        try {
            BufferedReader(FileReader(mapsFile)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (l.contains(moduleName)) {
                        val dashIdx = l.indexOf('-')
                        if (dashIdx > 0) {
                            val addrHex = l.substring(0, dashIdx).trim()
                            val addr = addrHex.toLongOrNull(16) ?: 0L
                            if (addr > 0L) return addr
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return 0L
    }

    private fun readBytes(addr: Long, size: Int): Boolean {
        val fd = memFd ?: return false
        val clean = cleanAddr(addr)
        if (clean == 0L || size <= 0 || size > rawBuf.size) return false
        return try {
            Os.pread(fd, rawBuf, 0, size, clean) == size
        } catch (_: Throwable) {
            false
        }
    }

    private fun readPtr(addr: Long): Long {
        if (!readBytes(addr, 8)) return 0L
        return cleanAddr(byteBuf.getLong(0))
    }

    private fun readInt(addr: Long): Int {
        if (!readBytes(addr, 4)) return 0
        return byteBuf.getInt(0)
    }

    private fun readFloat(addr: Long): Float {
        if (!readBytes(addr, 4)) return Float.NaN
        return byteBuf.getFloat(0)
    }

    private fun readByte(addr: Long): Int {
        if (!readBytes(addr, 1)) return 0
        return rawBuf[0].toInt() and 0xFF
    }

    /**
     * cfg indices:
     * [0] gWorldOffset         (relatif ke libUE4.so)
     * [1] viewWorldOffset      (relatif ke libUE4.so)
     * [2] viewMatrixChain1     (misal 0x20, isi 0 jika langsung ke chain2)
     * [3] viewMatrixChain2     (offset ke 4x4 float matrix, misal 0x200 / 0x510)
     * [4] persistentLevelOff   (UE4 default 0x30)
     * [5] actorArrayOff        (UE4 default 0xA0)
     * [6] rootComponentOff     (misal 0x1B0)
     * [7] relativeLocationOff  (misal 0x160 -> X,Y,Z float)
     * [8] healthOff            (float)
     * [9] maxHealthOff         (float)
     * [10] teamIdOff           (int)
     * [11] isBotOff            (byte/bool, isi 0 jika skip)
     * [12] filterTeamId        (-1 = tampilkan semua tim)
     */
    @Synchronized
    fun readFrame(packageName: String, cfg: LongArray): FloatArray {
        outFloats.fill(0f, 0, HEADER_FLOATS)
        if (cfg.size < 13) {
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }

        val attachStatus = ensureAttached(packageName)
        if (attachStatus != STATUS_OK) {
            outFloats[16] = attachStatus
            return outFloats.copyOf(HEADER_FLOATS)
        }

        val gWorldOff = cfg[0]
        val viewWorldOff = cfg[1]
        val vmChain1 = cfg[2]
        val vmChain2 = cfg[3]
        val pLevelOff = cfg[4]
        val actorArrOff = cfg[5]
        val rootCompOff = cfg[6]
        val relLocOff = cfg[7]
        val healthOff = cfg[8]
        val maxHealthOff = cfg[9]
        val teamIdOff = cfg[10]
        val isBotOff = cfg[11]
        val myTeamFilter = cfg[12].toInt()

        if (gWorldOff <= 0L || viewWorldOff <= 0L) {
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }

        // 1. Baca ViewMatrix 4x4 (64 bytes)
        var vmBase = readPtr(cachedLibBase + viewWorldOff)
        if (vmBase == 0L) {
            outFloats[16] = STATUS_BAD_MATRIX
            return outFloats.copyOf(HEADER_FLOATS)
        }
        if (vmChain1 > 0L) {
            vmBase = readPtr(vmBase + vmChain1)
            if (vmBase == 0L) {
                outFloats[16] = STATUS_BAD_MATRIX
                return outFloats.copyOf(HEADER_FLOATS)
            }
        }
        if (!readBytes(vmBase + vmChain2, 64)) {
            outFloats[16] = STATUS_BAD_MATRIX
            return outFloats.copyOf(HEADER_FLOATS)
        }
        for (i in 0 until 16) {
            val v = byteBuf.getFloat(i * 4)
            if (!v.isFinite()) {
                outFloats[16] = STATUS_BAD_MATRIX
                return outFloats.copyOf(HEADER_FLOATS)
            }
            matrixFloats[i] = v
            outFloats[i] = v
        }

        // 2. Baca UWorld -> PersistentLevel -> TArray<AActor*>
        val uWorld = readPtr(cachedLibBase + gWorldOff)
        if (uWorld == 0L) {
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }
        val pLevel = readPtr(uWorld + pLevelOff)
        if (pLevel == 0L) {
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }
        val actorListPtr = readPtr(pLevel + actorArrOff)
        val rawActorCount = readInt(pLevel + actorArrOff + 8L)
        if (actorListPtr == 0L || rawActorCount <= 0 || rawActorCount > 20000) {
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }

        val scanLimit = rawActorCount.coerceAtMost(MAX_SCAN_ACTORS)
        var enemyCount = 0

        // 3. Iterasi AActor* dan saring karakter hidup
        for (i in 0 until scanLimit) {
            if (enemyCount >= MAX_OUTPUT_ENEMIES) break
            val actor = readPtr(actorListPtr + i * 8L)
            if (actor == 0L) continue

            // Filter cepat via Health & MaxHealth (eliminasi properti map/pohon/mobil)
            val hp = readFloat(actor + healthOff)
            if (!hp.isFinite() || hp <= 0.1f || hp > 150f) continue

            val maxHp = if (maxHealthOff > 0L) readFloat(actor + maxHealthOff) else 100f
            if (!maxHp.isFinite() || maxHp < 95f || maxHp > 150f || hp > maxHp + 1f) continue

            val teamId = if (teamIdOff > 0L) readInt(actor + teamIdOff) else 0
            if (teamIdOff > 0L && (teamId <= 0 || teamId > 200)) continue
            if (myTeamFilter > 0 && teamId == myTeamFilter) continue

            val rootComp = readPtr(actor + rootCompOff)
            if (rootComp == 0L) continue

            if (!readBytes(rootComp + relLocOff, 12)) continue
            val wx = byteBuf.getFloat(0)
            val wy = byteBuf.getFloat(4)
            val wz = byteBuf.getFloat(8)
            if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
            if (wx == 0f && wy == 0f && wz == 0f) continue

            val isBot = if (isBotOff > 0L && readByte(actor + isBotOff) != 0) 1f else 0f

            val baseIdx = HEADER_FLOATS + enemyCount * FLOATS_PER_ENTITY
            outFloats[baseIdx] = wx
            outFloats[baseIdx + 1] = wy
            outFloats[baseIdx + 2] = wz
            outFloats[baseIdx + 3] = hp
            outFloats[baseIdx + 4] = maxHp
            outFloats[baseIdx + 5] = isBot
            enemyCount++
        }

        outFloats[16] = STATUS_OK
        outFloats[17] = rawActorCount.toFloat()
        outFloats[18] = enemyCount.toFloat()
        outFloats[19] = 0f

        return outFloats.copyOf(HEADER_FLOATS + enemyCount * FLOATS_PER_ENTITY)
    }

    @Synchronized
    fun close() {
        memFd?.let {
            try {
                Os.close(it)
            } catch (_: Throwable) {
            }
        }
        memFd = null
        cachedPid = -1
        cachedLibBase = 0L
        cachedPkg = ""
    }
}
