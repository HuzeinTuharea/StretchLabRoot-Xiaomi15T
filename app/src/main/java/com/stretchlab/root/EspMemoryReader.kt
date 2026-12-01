package com.stretchlab.root

import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.FileReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class EspMemoryReader {

    companion object {
        const val STATUS_OK = 1f
        const val STATUS_NO_PID = -1f
        const val STATUS_NO_LIBUE4 = -2f
        const val STATUS_MEM_DENIED = -3f
        const val STATUS_BAD_WORLD = -4f
        const val STATUS_BAD_MATRIX = -5f
        const val STATUS_SCANNING = -6f
        const val STATUS_AUTO_FAILED = -7f

        private const val MAX_SCAN_ACTORS = 1200
        private const val MAX_OUTPUT_ENEMIES = 64
        private const val HEADER_FLOATS = 20
        private const val FLOATS_PER_ENTITY = 6
        private const val SCAN_COOLDOWN_MS = 4500L
        private const val SCAN_TIME_BUDGET_MS = 450L
    }

    private data class MemRegion(val start: Long, val end: Long)

    private var cachedPkg: String = ""
    private var cachedPid: Int = -1
    private var cachedLibBase: Long = 0L
    private var memFd: FileDescriptor? = null

    // Hasil Auto-Scan (disimpan di RAM selama proses game hidup)
    private var autoWorldPtrAddr: Long = 0L
    private var autoMatrixAddr: Long = 0L
    private var autoPLevelOff: Long = 0x30L
    private var autoActorArrOff: Long = 0xA0L
    private var autoRootCompOff: Long = 0x1B0L
    private var autoRelLocOff: Long = 0x160L
    private var autoHealthOff: Long = 0L
    private var lastAutoScanMs: Long = 0L

    private val rawBuf = ByteArray(64)
    private val byteBuf = ByteBuffer.wrap(rawBuf).order(ByteOrder.LITTLE_ENDIAN)
    private val scanChunk = ByteArray(65536)
    private val scanChunkBuf = ByteBuffer.wrap(scanChunk).order(ByteOrder.LITTLE_ENDIAN)
    private val outFloats = FloatArray(HEADER_FLOATS + MAX_OUTPUT_ENEMIES * FLOATS_PER_ENTITY)

    private fun cleanAddr(addr: Long): Long {
        val stripped = addr and 0x0000FFFFFFFFFFFFL
        return if (stripped in 0x10000000L..0x00007FFFFFFFFFFFL && (stripped and 0x3L) == 0L) {
            stripped
        } else {
            0L
        }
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
        val entries = File("/proc").listFiles() ?: return -1
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            val cmdFile = File(entry, "cmdline")
            if (!cmdFile.canRead()) continue
            try {
                val raw = cmdFile.readBytes()
                if (raw.isEmpty()) continue
                var end = raw.indexOf(0.toByte())
                if (end < 0) end = raw.size
                if (String(raw, 0, end).trim() == targetPkg) return pid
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
                            val addr = l.substring(0, dashIdx).trim().toLongOrNull(16) ?: 0L
                            if (addr > 0L) return addr
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return 0L
    }

    private fun collectUe4WritableRegions(pid: Int): List<MemRegion> {
        val list = ArrayList<MemRegion>()
        val mapsFile = File("/proc/$pid/maps")
        if (!mapsFile.canRead()) return list
        var prevWasUe4 = false
        try {
            BufferedReader(FileReader(mapsFile)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    val isUe4 = l.contains("libUE4.so")
                    val isBssAfterUe4 = prevWasUe4 && (l.contains("[anon:.bss]") || !l.contains('/'))
                    if (isUe4 || isBssAfterUe4) {
                        val parts = l.trim().split(Regex("\\s+"))
                        if (parts.size >= 2 && parts[1].startsWith("rw")) {
                            val range = parts[0].split('-')
                            if (range.size == 2) {
                                val start = range[0].toLongOrNull(16) ?: 0L
                                val end = range[1].toLongOrNull(16) ?: 0L
                                if (start > 0L && end > start && (end - start) <= 64L * 1024L * 1024L) {
                                    list.add(MemRegion(start, end))
                                }
                            }
                        }
                    }
                    prevWasUe4 = isUe4 || (isBssAfterUe4 && l.contains("[anon:.bss]"))
                }
            }
        } catch (_: Throwable) {
        }
        return list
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

    private fun isValidViewProjectionMatrix(): Boolean {
        val m0 = byteBuf.getFloat(0)
        val m1 = byteBuf.getFloat(4)
        val m3 = byteBuf.getFloat(12)
        val m4 = byteBuf.getFloat(16)
        val m5 = byteBuf.getFloat(20)
        val m7 = byteBuf.getFloat(28)
        val m8 = byteBuf.getFloat(32)
        val m9 = byteBuf.getFloat(36)
        val m11 = byteBuf.getFloat(44)
        val m12 = byteBuf.getFloat(48)
        val m13 = byteBuf.getFloat(52)
        val m15 = byteBuf.getFloat(60)

        if (!m0.isFinite() || !m1.isFinite() || !m3.isFinite() ||
            !m4.isFinite() || !m5.isFinite() || !m7.isFinite() ||
            !m8.isFinite() || !m9.isFinite() || !m11.isFinite() ||
            !m12.isFinite() || !m13.isFinite() || !m15.isFinite()
        ) return false

        // Kolom ke-4 (m3, m7, m11) pada UE4 ViewProjectionMatrix adalah unit vector arah kamera
        val len3Sq = m3 * m3 + m7 * m7 + m11 * m11
        if (len3Sq < 0.94f || len3Sq > 1.06f) return false

        // m15 adalah -dot(camPos, camForward) dalam cm UE4
        if (abs(m15) < 10f || abs(m15) > 2_000_000f) return false
        if (abs(m12) + abs(m13) < 5f) return false

        // Kolom X dan Y harus punya skala FOV wajar & saling tegak lurus terhadap arah kamera
        val len0Sq = m0 * m0 + m4 * m4 + m8 * m8
        val len1Sq = m1 * m1 + m5 * m5 + m9 * m9
        if (len0Sq < 0.2f || len0Sq > 80f || len1Sq < 0.2f || len1Sq > 80f) return false

        val dot03 = abs(m0 * m3 + m4 * m7 + m8 * m11)
        val dot13 = abs(m1 * m3 + m5 * m7 + m9 * m11)
        val dot01 = abs(m0 * m1 + m4 * m5 + m8 * m9)
        return dot03 < 0.08f && dot13 < 0.08f && dot01 < 0.15f
    }

    private fun tryValidateWorld(uWorld: Long): Boolean {
        val pLevelCandidates = longArrayOf(0x30L, 0x20L, 0x38L)
        val actorArrCandidates = longArrayOf(0xA0L, 0x98L, 0xA8L, 0x70L)
        val rootCandidates = longArrayOf(0x1B0L, 0x1A8L, 0x1C0L, 0x1B8L, 0x148L, 0x158L, 0x138L, 0x130L)
        val locCandidates = longArrayOf(0x160L, 0x150L, 0x170L, 0x1C0L, 0x1D0L)

        for (pOff in pLevelCandidates) {
            val pLevel = readPtr(uWorld + pOff)
            if (pLevel == 0L || pLevel == uWorld) continue

            for (aOff in actorArrCandidates) {
                if (!readBytes(pLevel + aOff, 16)) continue
                val listPtr = cleanAddr(byteBuf.getLong(0))
                val count = byteBuf.getInt(8)
                val max = byteBuf.getInt(12)
                if (listPtr == 0L || count !in 30..15000 || max < count || max > 30000) continue

                val sampleActors = LongArray(64)
                var validActorPtrs = 0
                val step = (count / 64).coerceAtLeast(1)
                var idx = 0
                while (idx < count && validActorPtrs < sampleActors.size) {
                    val a = readPtr(listPtr + idx * 8L)
                    if (a != 0L) {
                        sampleActors[validActorPtrs++] = a
                    }
                    idx += step
                }
                if (validActorPtrs < 12) continue

                // Cari kombinasi RootComponent + RelativeLocation yang menghasilkan koordinat map UE4
                for (rOff in rootCandidates) {
                    for (lOff in locCandidates) {
                        var coordHits = 0
                        for (k in 0 until validActorPtrs) {
                            val rc = readPtr(sampleActors[k] + rOff)
                            if (rc == 0L) continue
                            if (!readBytes(rc + lOff, 12)) continue
                            val wx = byteBuf.getFloat(0)
                            val wy = byteBuf.getFloat(4)
                            val wz = byteBuf.getFloat(8)
                            if (wx.isFinite() && wy.isFinite() && wz.isFinite() &&
                                abs(wx) in 100f..900_000f &&
                                abs(wy) in 100f..900_000f &&
                                abs(wz) in 5f..150_000f
                            ) {
                                coordHits++
                            }
                        }
                        if (coordHits >= 6) {
                            autoPLevelOff = pOff
                            autoActorArrOff = aOff
                            autoRootCompOff = rOff
                            autoRelLocOff = lOff
                            autoHealthOff = detectHealthOffset(listPtr, count, rOff, lOff)
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    private fun detectHealthOffset(listPtr: Long, count: Int, rootOff: Long, locOff: Long): Long {
        val candidates = ArrayList<Long>(40)
        val limit = count.coerceAtMost(400)
        for (i in 0 until limit) {
            val actor = readPtr(listPtr + i * 8L)
            if (actor == 0L) continue
            val rc = readPtr(actor + rootOff)
            if (rc == 0L || !readBytes(rc + locOff, 12)) continue
            val wx = byteBuf.getFloat(0)
            val wy = byteBuf.getFloat(4)
            if (wx.isFinite() && wy.isFinite() && abs(wx) > 100f && abs(wy) > 100f) {
                candidates.add(actor)
                if (candidates.size >= 40) break
            }
        }
        if (candidates.isEmpty()) return 0L

        // Di UE4 PUBG, Health (float) dan HealthMax (float = 100.0) selalu bersebelahan (+4)
        var bestOff = 0L
        var bestHits = 0
        var off = 0x800L
        while (off <= 0x1380L) {
            var hits = 0
            for (actor in candidates) {
                if (!readBytes(actor + off, 8)) continue
                val hp = byteBuf.getFloat(0)
                val maxHp = byteBuf.getFloat(4)
                if (hp.isFinite() && maxHp.isFinite() &&
                    hp in 1f..100.5f && maxHp in 99.5f..100.5f
                ) {
                    hits++
                }
            }
            if (hits > bestHits) {
                bestHits = hits
                bestOff = off
            }
            off += 4L
        }
        return if (bestHits >= 1) bestOff else 0L
    }

    private fun runAutoScanIfNeeded(): Boolean {
        val now = System.currentTimeMillis()
        if (autoWorldPtrAddr != 0L && autoMatrixAddr != 0L) return true
        if (now - lastAutoScanMs < SCAN_COOLDOWN_MS) return false
        lastAutoScanMs = now

        val fd = memFd ?: return false
        val regions = collectUe4WritableRegions(cachedPid)
        if (regions.isEmpty()) return false

        val deadline = now + SCAN_TIME_BUDGET_MS
        val seenPtrs = HashSet<Long>(4096)
        val vmTailOffsets = longArrayOf(0x200L, 0x510L, 0x6D0L, 0x7C0L, 0x270L, 0x280L)

        for (reg in regions) {
            var addr = reg.start
            while (addr < reg.end) {
                if (System.currentTimeMillis() > deadline) {
                    return autoWorldPtrAddr != 0L && autoMatrixAddr != 0L
                }
                val toRead = ((reg.end - addr).coerceAtMost(scanChunk.size.toLong())).toInt()
                val n = try {
                    Os.pread(fd, scanChunk, 0, toRead, addr)
                } catch (_: Throwable) {
                    -1
                }
                if (n <= 0) break

                var pos = 0
                while (pos + 8 <= n) {
                    val ptr = cleanAddr(scanChunkBuf.getLong(pos))
                    if (ptr != 0L && (ptr and 0x7L) == 0L && seenPtrs.add(ptr)) {
                        // 1. Cari ViewMatrix
                        if (autoMatrixAddr == 0L) {
                            val sub = readPtr(ptr + 0x20L)
                            if (sub != 0L) {
                                for (tail in vmTailOffsets) {
                                    if (readBytes(sub + tail, 64) && isValidViewProjectionMatrix()) {
                                        autoMatrixAddr = sub + tail
                                        break
                                    }
                                }
                            }
                            if (autoMatrixAddr == 0L) {
                                for (tail in vmTailOffsets) {
                                    if (readBytes(ptr + tail, 64) && isValidViewProjectionMatrix()) {
                                        autoMatrixAddr = ptr + tail
                                        break
                                    }
                                }
                            }
                        }

                        // 2. Cari UWorld (GWorld*)
                        if (autoWorldPtrAddr == 0L && tryValidateWorld(ptr)) {
                            autoWorldPtrAddr = addr + pos
                        }

                        if (autoWorldPtrAddr != 0L && autoMatrixAddr != 0L) {
                            return true
                        }
                    }
                    pos += 8
                }
                addr += n
            }
        }
        return autoWorldPtrAddr != 0L && autoMatrixAddr != 0L
    }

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

        val useAutoMode = (cfg[0] <= 0L || cfg[1] <= 0L)

        var uWorld: Long
        var pLevelOff: Long
        var actorArrOff: Long
        var rootCompOff: Long
        var relLocOff: Long
        var healthOff: Long
        var maxHealthOff: Long
        val teamIdOff = cfg[10]
        val myTeamFilter = cfg[12].toInt()

        if (useAutoMode) {
            if (autoWorldPtrAddr == 0L || autoMatrixAddr == 0L) {
                val found = runAutoScanIfNeeded()
                if (!found) {
                    outFloats[16] = STATUS_AUTO_FAILED
                    outFloats[17] = if (autoWorldPtrAddr != 0L) 1f else 0f
                    outFloats[18] = if (autoMatrixAddr != 0L) 1f else 0f
                    return outFloats.copyOf(HEADER_FLOATS)
                }
            }

            if (!readBytes(autoMatrixAddr, 64) || !isValidViewProjectionMatrix()) {
                autoMatrixAddr = 0L
                outFloats[16] = STATUS_SCANNING
                return outFloats.copyOf(HEADER_FLOATS)
            }
            for (i in 0 until 16) {
                outFloats[i] = byteBuf.getFloat(i * 4)
            }

            uWorld = readPtr(autoWorldPtrAddr)
            if (uWorld == 0L) {
                autoWorldPtrAddr = 0L
                outFloats[16] = STATUS_SCANNING
                return outFloats.copyOf(HEADER_FLOATS)
            }

            pLevelOff = autoPLevelOff
            actorArrOff = autoActorArrOff
            rootCompOff = autoRootCompOff
            relLocOff = autoRelLocOff
            healthOff = if (autoHealthOff > 0L) autoHealthOff else cfg[8]
            maxHealthOff = if (autoHealthOff > 0L) autoHealthOff + 4L else cfg[9]
        } else {
            // Mode Manual (jika offset hex diisi user)
            var vmBase = readPtr(cachedLibBase + cfg[1])
            if (vmBase == 0L) {
                outFloats[16] = STATUS_BAD_MATRIX
                return outFloats.copyOf(HEADER_FLOATS)
            }
            if (cfg[2] > 0L) {
                vmBase = readPtr(vmBase + cfg[2])
                if (vmBase == 0L) {
                    outFloats[16] = STATUS_BAD_MATRIX
                    return outFloats.copyOf(HEADER_FLOATS)
                }
            }
            if (!readBytes(vmBase + cfg[3], 64)) {
                outFloats[16] = STATUS_BAD_MATRIX
                return outFloats.copyOf(HEADER_FLOATS)
            }
            for (i in 0 until 16) {
                val v = byteBuf.getFloat(i * 4)
                if (!v.isFinite()) {
                    outFloats[16] = STATUS_BAD_MATRIX
                    return outFloats.copyOf(HEADER_FLOATS)
                }
                outFloats[i] = v
            }

            uWorld = readPtr(cachedLibBase + cfg[0])
            if (uWorld == 0L) {
                outFloats[16] = STATUS_BAD_WORLD
                return outFloats.copyOf(HEADER_FLOATS)
            }
            pLevelOff = cfg[4]
            actorArrOff = cfg[5]
            rootCompOff = cfg[6]
            relLocOff = cfg[7]
            healthOff = cfg[8]
            maxHealthOff = cfg[9]
        }

        val pLevel = readPtr(uWorld + pLevelOff)
        if (pLevel == 0L) {
            if (useAutoMode) autoWorldPtrAddr = 0L
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }
        val actorListPtr = readPtr(pLevel + actorArrOff)
        val rawActorCount = readInt(pLevel + actorArrOff + 8L)
        if (actorListPtr == 0L || rawActorCount <= 0 || rawActorCount > 20000) {
            if (useAutoMode) autoWorldPtrAddr = 0L
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }

        val scanLimit = rawActorCount.coerceAtMost(MAX_SCAN_ACTORS)
        var enemyCount = 0

        for (i in 0 until scanLimit) {
            if (enemyCount >= MAX_OUTPUT_ENEMIES) break
            val actor = readPtr(actorListPtr + i * 8L)
            if (actor == 0L) continue

            // Filter karakter hidup agar tidak menggambar pohon/pintu/mobil
            val hp = readFloat(actor + healthOff)
            if (!hp.isFinite() || hp <= 0.1f || hp > 150f) continue

            val maxHp = if (maxHealthOff > 0L) readFloat(actor + maxHealthOff) else 100f
            if (!maxHp.isFinite() || maxHp < 95f || maxHp > 150f || hp > maxHp + 1f) continue

            if (!useAutoMode && teamIdOff > 0L) {
                val tid = readInt(actor + teamIdOff)
                if (tid <= 0 || tid > 200) continue
                if (myTeamFilter > 0 && tid == myTeamFilter) continue
            }

            val rootComp = readPtr(actor + rootCompOff)
            if (rootComp == 0L) continue

            if (!readBytes(rootComp + relLocOff, 12)) continue
            val wx = byteBuf.getFloat(0)
            val wy = byteBuf.getFloat(4)
            val wz = byteBuf.getFloat(8)
            if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
            if (wx == 0f && wy == 0f && wz == 0f) continue

            val baseIdx = HEADER_FLOATS + enemyCount * FLOATS_PER_ENTITY
            outFloats[baseIdx] = wx
            outFloats[baseIdx + 1] = wy
            outFloats[baseIdx + 2] = wz
            outFloats[baseIdx + 3] = hp
            outFloats[baseIdx + 4] = maxHp
            outFloats[baseIdx + 5] = 0f
            enemyCount++
        }

        outFloats[16] = STATUS_OK
        outFloats[17] = rawActorCount.toFloat()
        outFloats[18] = enemyCount.toFloat()
        outFloats[19] = if (useAutoMode) 1f else 0f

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
        autoWorldPtrAddr = 0L
        autoMatrixAddr = 0L
        autoHealthOff = 0L
        lastAutoScanMs = 0L
    }
}
