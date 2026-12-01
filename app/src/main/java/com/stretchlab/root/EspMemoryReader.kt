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
        const val STATUS_MEM_BLOCKED = -8f

        const val MASK_WORLD = 1
        const val MASK_MATRIX = 2
        const val MASK_ROOTLOC = 4
        const val MASK_HEALTH = 8

        private const val MAX_SCAN_ACTORS = 1800
        private const val MAX_OUTPUT_ENEMIES = 64
        private const val HEADER_FLOATS = 20
        private const val FLOATS_PER_ENTITY = 6
        private const val SLICE_BUDGET_MS = 140L
        private const val RESCAN_COOLDOWN_MS = 8000L
        private const val SWEEP_INTERVAL_MS = 2000L
        private const val NON_PLAYER_CLEAR_MS = 20000L
        private const val MAX_BAD_FRAMES_BEFORE_RESET = 15
    }

    private data class MemRegion(val start: Long, val end: Long)

    private data class CachedPlayer(
        val actorPtr: Long,
        val rootCompPtr: Long,
        var teamId: Int
    )

    private data class NearbyCand(
        val actorPtr: Long,
        val vtable: Long,
        val rootCompPtr: Long,
        val distSq: Float,
        val ndcX: Float,
        val depthCm: Float
    )

    private var cachedPkg: String = ""
    private var cachedPid: Int = -1
    private var cachedLibBase: Long = 0L
    private var cachedLibEnd: Long = 0L
    private var memFd: FileDescriptor? = null

    // Hasil Auto-Scan (World & Matrix)
    private var autoWorldPtrAddr: Long = 0L
    private var autoWorldDerefDepth: Int = 1
    private var autoWorldMidOff: Long = 0L
    private var autoMatrixAddr: Long = 0L
    private var autoPLevelOff: Long = 0x30L
    private var autoActorArrOff: Long = 0xA0L
    private var autoRootCompOff: Long = 0L
    private var autoRelLocOff: Long = 0L
    private var autoHealthOff: Long = 0L
    private var autoMaxHealthStride: Long = 4L

    // Identifikasi LocalPlayer, VTable Karakter, & Auto-TeamID
    private var autoInstigatorOff: Long = 0L
    private var autoTeamIdOff: Long = 0L
    private var localActorPtr: Long = 0L
    private var localTeamId: Int = -1
    private val playerVtables = HashSet<Long>(4)

    // Cache Hemat CPU (mencegah spam syscall & overheat)
    private val cachedPlayers = ArrayList<CachedPlayer>(64)
    private val nonPlayerCache = HashSet<Long>(2048)
    private var lastActorListPtr: Long = 0L
    private var lastSweepMs: Long = 0L
    private var lastNonPlayerClearMs: Long = 0L
    private var consecutiveBadMatrix: Int = 0
    private var consecutiveBadWorld: Int = 0
    private var lastDetectedActors: Int = 0

    // State incremental scan
    private var scanRegions: List<MemRegion> = emptyList()
    private var scanRegionIdx: Int = 0
    private var scanCursor: Long = 0L
    private var scanTotalBytes: Long = 0L
    private var scanDoneBytes: Long = 0L
    private var scanFinished: Boolean = false
    private var scanFinishedMs: Long = 0L
    private val seenPtrs = HashSet<Long>(8192)
    private val seenWorldCands = HashSet<Long>(8192)

    // Pre-allocated buffers (zero GC allocation per frame)
    private val rawBuf = ByteArray(128)
    private val byteBuf = ByteBuffer.wrap(rawBuf).order(ByteOrder.LITTLE_ENDIAN)
    private val actorBuf = ByteArray(6144)
    private val actorByteBuf = ByteBuffer.wrap(actorBuf).order(ByteOrder.LITTLE_ENDIAN)
    private val actorPtrBytes = ByteArray(MAX_SCAN_ACTORS * 8)
    private val actorPtrBuf = ByteBuffer.wrap(actorPtrBytes).order(ByteOrder.LITTLE_ENDIAN)
    private val scanChunk = ByteArray(65536)
    private val scanChunkBuf = ByteBuffer.wrap(scanChunk).order(ByteOrder.LITTLE_ENDIAN)
    private val camPos = FloatArray(3)
    private val outFloats = FloatArray(HEADER_FLOATS + MAX_OUTPUT_ENEMIES * FLOATS_PER_ENTITY)

    private fun cleanAddr(addr: Long): Long {
        val stripped = addr and 0x0000FFFFFFFFFFFFL
        return if (stripped in 0x10000000L..0x00007FFFFFFFFFFFL && (stripped and 0x3L) == 0L) {
            stripped
        } else {
            0L
        }
    }

    private fun isInLibUe4(addr: Long): Boolean {
        return addr != 0L && addr >= cachedLibBase && addr < cachedLibEnd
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

        val range = findModuleRange(pid, "libUE4.so")
        if (range == null || range.first <= 0L) {
            close()
            return STATUS_NO_LIBUE4
        }
        cachedLibBase = range.first
        cachedLibEnd = range.second

        return try {
            memFd = Os.open("/proc/$pid/mem", OsConstants.O_RDONLY, 0)
            if (!verifyMemoryReadable(cachedLibBase)) {
                return STATUS_MEM_BLOCKED
            }
            STATUS_OK
        } catch (_: Throwable) {
            close()
            STATUS_MEM_DENIED
        }
    }

    private fun verifyMemoryReadable(libBase: Long): Boolean {
        val testOffsets = longArrayOf(0x1000L, 0x4000L, 0x10000L)
        for (off in testOffsets) {
            if (readBytes(libBase + off, 64)) {
                for (i in 0 until 64) {
                    if (rawBuf[i].toInt() != 0) return true
                }
            }
        }
        return false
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

    private fun findModuleRange(pid: Int, moduleName: String): Pair<Long, Long>? {
        val mapsFile = File("/proc/$pid/maps")
        if (!mapsFile.canRead()) return null
        var minStart = Long.MAX_VALUE
        var maxEnd = 0L
        try {
            BufferedReader(FileReader(mapsFile)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (l.contains(moduleName)) {
                        val sp = l.indexOf(' ')
                        if (sp <= 0) continue
                        val rangeStr = l.substring(0, sp)
                        val dash = rangeStr.indexOf('-')
                        if (dash <= 0) continue
                        val s = rangeStr.substring(0, dash).toLongOrNull(16) ?: continue
                        val e = rangeStr.substring(dash + 1).toLongOrNull(16) ?: continue
                        if (s > 0L && e > s) {
                            if (s < minStart) minStart = s
                            if (e > maxEnd) maxEnd = e
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return if (minStart < Long.MAX_VALUE && maxEnd > minStart) Pair(minStart, maxEnd) else null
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
                                val size = end - start
                                if (start > 0L && size in 4096L..(96L * 1024L * 1024L)) {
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

    private fun readInto(addr: Long, dst: ByteArray, size: Int): Int {
        val fd = memFd ?: return -1
        val clean = cleanAddr(addr)
        if (clean == 0L || size <= 0 || size > dst.size) return -1
        return try {
            Os.pread(fd, dst, 0, size, clean)
        } catch (_: Throwable) {
            -1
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

        val len3Sq = m3 * m3 + m7 * m7 + m11 * m11
        if (len3Sq < 0.92f || len3Sq > 1.08f) return false

        if (abs(m15) > 5_000_000f) return false
        if (abs(m12) + abs(m13) + abs(m15) < 10f) return false

        val len0Sq = m0 * m0 + m4 * m4 + m8 * m8
        val len1Sq = m1 * m1 + m5 * m5 + m9 * m9
        if (len0Sq < 0.15f || len0Sq > 100f || len1Sq < 0.15f || len1Sq > 100f) return false

        val dot03 = abs(m0 * m3 + m4 * m7 + m8 * m11)
        val dot13 = abs(m1 * m3 + m5 * m7 + m9 * m11)
        val dot01 = abs(m0 * m1 + m4 * m5 + m8 * m9)
        return dot03 < 0.10f && dot13 < 0.10f && dot01 < 0.18f
    }

    // Ekstrak posisi 3D kamera asli (camX, camY, camZ) dari ViewProjectionMatrix (Cramer's rule)
    private fun extractCameraPos(m: FloatArray, out: FloatArray): Boolean {
        val a00 = m[0].toDouble(); val a01 = m[4].toDouble(); val a02 = m[8].toDouble();  val b0 = -m[12].toDouble()
        val a10 = m[1].toDouble(); val a11 = m[5].toDouble(); val a12 = m[9].toDouble();  val b1 = -m[13].toDouble()
        val a20 = m[3].toDouble(); val a21 = m[7].toDouble(); val a22 = m[11].toDouble(); val b2 = -m[15].toDouble()

        val det = a00 * (a11 * a22 - a12 * a21) -
            a01 * (a10 * a22 - a12 * a20) +
            a02 * (a10 * a21 - a11 * a20)
        if (abs(det) < 1e-6) return false

        val detX = b0 * (a11 * a22 - a12 * a21) -
            a01 * (b1 * a22 - a12 * b2) +
            a02 * (b1 * a21 - a11 * b2)
        val detY = a00 * (b1 * a22 - a12 * b2) -
            b0 * (a10 * a22 - a12 * a20) +
            a02 * (a10 * b2 - b1 * a20)
        val detZ = a00 * (a11 * b2 - b1 * a21) -
            a01 * (a10 * b2 - b1 * a20) +
            b0 * (a10 * a21 - a11 * a20)

        val cx = (detX / det).toFloat()
        val cy = (detY / det).toFloat()
        val cz = (detZ / det).toFloat()
        if (!cx.isFinite() || !cy.isFinite() || !cz.isFinite()) return false
        out[0] = cx
        out[1] = cy
        out[2] = cz
        return true
    }

    private fun tryValidateWorldVtable(uWorld: Long): Boolean {
        val pLevelCandidates = longArrayOf(0x30L, 0x20L, 0x38L, 0x40L, 0x90L)
        val actorArrCandidates = longArrayOf(0xA0L, 0x98L, 0xA8L, 0xB0L, 0xB8L, 0x70L)

        for (pOff in pLevelCandidates) {
            val pLevel = readPtr(uWorld + pOff)
            if (pLevel == 0L || pLevel == uWorld || isInLibUe4(pLevel)) continue
            if (!isInLibUe4(readPtr(pLevel))) continue

            for (aOff in actorArrCandidates) {
                if (!readBytes(pLevel + aOff, 16)) continue
                val listPtr = cleanAddr(byteBuf.getLong(0))
                val count = byteBuf.getInt(8)
                val max = byteBuf.getInt(12)
                if (listPtr == 0L || isInLibUe4(listPtr)) continue
                if (count !in 25..25000 || max < count || max > 65536) continue

                val n = readInto(listPtr, actorBuf, 128)
                if (n < 128) continue
                var validVtables = 0
                for (k in 0 until 16) {
                    val a = cleanAddr(actorByteBuf.getLong(k * 8))
                    if (a != 0L && (a and 0x7L) == 0L && !isInLibUe4(a) && isInLibUe4(readPtr(a))) {
                        validVtables++
                    }
                }
                if (validVtables < 6) continue

                autoPLevelOff = pOff
                autoActorArrOff = aOff
                lastDetectedActors = count
                detectRootAndLocation(listPtr, count)
                return true
            }
        }
        return false
    }

    private fun detectRootAndLocation(listPtr: Long, count: Int): Boolean {
        val sampleActors = LongArray(48)
        var sampleCount = 0
        val step = (count / 48).coerceAtLeast(1)
        var idx = 0
        while (idx < count && sampleCount < sampleActors.size) {
            val a = readPtr(listPtr + idx * 8L)
            if (a != 0L && !isInLibUe4(a) && isInLibUe4(readPtr(a))) {
                sampleActors[sampleCount++] = a
            }
            idx += step
        }
        if (sampleCount < 6) return false

        val rStart = 0x100L
        val rLen = 0x200
        val rHits = IntArray(rLen / 8)

        for (k in 0 until sampleCount) {
            val n = readInto(sampleActors[k] + rStart, actorBuf, rLen)
            if (n < 0x100) continue
            var pos = 0
            while (pos + 8 <= n) {
                val rc = cleanAddr(actorByteBuf.getLong(pos))
                if (rc != 0L && rc != sampleActors[k] && !isInLibUe4(rc) && isInLibUe4(readPtr(rc))) {
                    rHits[pos ushr 3]++
                }
                pos += 8
            }
        }

        val minRHits = (sampleCount / 4).coerceAtLeast(3)
        val topR = rHits.indices
            .filter { rHits[it] >= minRHits }
            .sortedByDescending { rHits[it] }
            .take(6)

        if (topR.isEmpty()) return false

        val lStart = 0x100L
        val lLen = 0x180

        for (rIdx in topR) {
            val rOff = rStart + rIdx * 8L
            val rcs = LongArray(24)
            var rcCount = 0
            for (k in 0 until sampleCount) {
                if (rcCount >= rcs.size) break
                val rc = readPtr(sampleActors[k] + rOff)
                if (rc != 0L && !isInLibUe4(rc) && isInLibUe4(readPtr(rc))) {
                    rcs[rcCount++] = rc
                }
            }
            if (rcCount < 4) continue

            val lHits = IntArray(lLen / 4)
            val firstX = FloatArray(lLen / 4) { Float.NaN }
            val distinctHits = IntArray(lLen / 4)

            for (j in 0 until rcCount) {
                val n = readInto(rcs[j] + lStart, actorBuf, lLen)
                if (n < 0x80) continue
                var pos = 0
                while (pos + 12 <= n) {
                    val wx = actorByteBuf.getFloat(pos)
                    val wy = actorByteBuf.getFloat(pos + 4)
                    val wz = actorByteBuf.getFloat(pos + 8)
                    if (wx.isFinite() && wy.isFinite() && wz.isFinite() &&
                        abs(wx) <= 1_200_000f && abs(wy) <= 1_200_000f &&
                        abs(wx) + abs(wy) >= 100f &&
                        abs(wz) in 1f..200_000f
                    ) {
                        val slot = pos ushr 2
                        lHits[slot]++
                        if (firstX[slot].isNaN()) {
                            firstX[slot] = wx
                        } else if (abs(wx - firstX[slot]) > 5f) {
                            distinctHits[slot]++
                        }
                    }
                    pos += 4
                }
            }

            var bestLSlot = -1
            var bestScore = 0
            for (slot in lHits.indices) {
                if (lHits[slot] >= 4 && distinctHits[slot] >= 2) {
                    val score = lHits[slot] * 4 + distinctHits[slot] * 6
                    if (score > bestScore) {
                        bestScore = score
                        bestLSlot = slot
                    }
                }
            }

            if (bestLSlot >= 0) {
                autoRootCompOff = rOff
                autoRelLocOff = lStart + bestLSlot * 4L
                return true
            }
        }
        return false
    }

    // Cari self-pointer APawn::Instigator == this (membedakan Pemain/Bot dari Senjata & Loot)
    private fun findSelfInstigatorOffset(actor: Long): Long {
        val n = readInto(actor + 0x80L, actorBuf, 0x160)
        if (n < 0x80) return 0L
        var pos = 0
        while (pos + 8 <= n) {
            if (cleanAddr(actorByteBuf.getLong(pos)) == actor) {
                return 0x80L + pos
            }
            pos += 8
        }
        return 0L
    }

    // Cari Health/MaxHealth khusus pada aktor bertipe Karakter (BUKAN pada senjata/loot)
    private fun detectHealthOnPlayers(players: List<Long>): Long {
        if (players.isEmpty()) return 0L
        val maxOffIdx = 0x1800 / 4
        val hits4 = IntArray(maxOffIdx)
        val hits8 = IntArray(maxOffIdx)
        val injuredBonus = IntArray(maxOffIdx)
        var inspected = 0

        for (actor in players) {
            if (inspected >= 32) break
            val n = readInto(actor + 0x500L, actorBuf, 0x1800)
            if (n < 0x800) continue
            inspected++

            var pos = 0
            while (pos + 12 <= n) {
                val hp = actorByteBuf.getFloat(pos)
                if (hp.isFinite() && hp in 1.0f..100.5f) {
                    val m4 = actorByteBuf.getFloat(pos + 4)
                    if (m4.isFinite() && m4 in 99.5f..100.5f) {
                        val slot = pos ushr 2
                        hits4[slot]++
                        if (hp < 99.0f) injuredBonus[slot] += 4
                    }
                    val m8 = actorByteBuf.getFloat(pos + 8)
                    if (m8.isFinite() && m8 in 99.5f..100.5f) {
                        hits8[pos ushr 2]++
                    }
                }
                pos += 4
            }
        }
        if (inspected == 0) return 0L

        var bestOff = 0L
        var bestScore = 0
        var bestStride = 4L
        val minHits = (inspected / 3).coerceAtLeast(1)

        for (i in hits4.indices) {
            val h = hits4[i]
            if (h >= minHits) {
                val off = 0x500L + i * 4L
                val rangeBonus = if (off in 0x900L..0x1500L) 6 else 0
                val score = h * 10 + injuredBonus[i] + rangeBonus
                if (score > bestScore) {
                    bestScore = score
                    bestOff = off
                    bestStride = 4L
                }
            }
        }

        if (bestOff == 0L) {
            for (i in hits8.indices) {
                val h = hits8[i]
                if (h >= minHits) {
                    val off = 0x500L + i * 4L
                    val score = h * 10 + if (off in 0x900L..0x1500L) 6 else 0
                    if (score > bestScore) {
                        bestScore = score
                        bestOff = off
                        bestStride = 8L
                    }
                }
            }
        }

        if (bestOff > 0L) {
            autoMaxHealthStride = bestStride
        }
        return bestOff
    }

    // Auto-deteksi offset TeamID (Int32 1..100) untuk menyembunyikan rekan satu tim
    private fun detectTeamIdOffset(localActor: Long, otherPlayers: List<Long>): Long {
        if (localActor == 0L || otherPlayers.isEmpty()) return 0L

        val startOff = 0x580L
        val scanLen = 0x780 // 0x580 .. 0xD00
        val slots = scanLen / 4

        val localN = readInto(localActor + startOff, actorBuf, scanLen)
        if (localN < 0x200) return 0L

        val localVals = IntArray(slots)
        val validSlot = BooleanArray(slots)
        var candCount = 0
        for (i in 0 until (localN / 4)) {
            val v = actorByteBuf.getInt(i * 4)
            if (v in 1..100) {
                localVals[i] = v
                validSlot[i] = true
                candCount++
            }
        }
        if (candCount == 0) return 0L

        val inRangeHits = IntArray(slots)
        val sameHits = IntArray(slots)
        val diffHits = IntArray(slots)
        val distinctSets = Array<HashSet<Int>?>(slots) { null }
        var sampled = 0

        for (actor in otherPlayers) {
            if (sampled >= 36) break
            val n = readInto(actor + startOff, actorBuf, scanLen)
            if (n < 0x200) continue
            sampled++
            val limit = (n / 4).coerceAtMost(slots)
            for (i in 0 until limit) {
                if (!validSlot[i]) continue
                val v = actorByteBuf.getInt(i * 4)
                if (v in 1..100) {
                    inRangeHits[i]++
                    if (v == localVals[i]) {
                        sameHits[i]++
                    } else {
                        diffHits[i]++
                    }
                    var set = distinctSets[i]
                    if (set == null) {
                        set = HashSet(8)
                        set.add(localVals[i])
                        distinctSets[i] = set
                    }
                    set.add(v)
                }
            }
        }
        if (sampled == 0) return 0L

        var bestOff = 0L
        var bestScore = 0
        val minValidPlayers = (sampled * 8 / 10).coerceAtLeast(1)

        for (i in 0 until slots) {
            if (!validSlot[i]) continue
            if (inRangeHits[i] < minValidPlayers) continue
            // Wajib ada minimal 1 musuh (nilai berbeda) agar tidak salah ambil konstanta
            if (diffHits[i] < 1) continue
            // Maksimal 7 rekan satu tim (BR squad=3, 8v8 TDM=7)
            if (sameHits[i] > 7) continue
            if (sampled >= 5 && sameHits[i] > (sampled * 6 / 10)) continue

            val distinct = distinctSets[i]?.size ?: 1
            val off = startOff + i * 4L
            val rangeBonus = if (off in 0x780L..0xAC0L) 15 else 0
            val score = distinct * 12 + inRangeHits[i] * 3 + rangeBonus
            if (score > bestScore) {
                bestScore = score
                bestOff = off
            }
        }
        return bestOff
    }

    // Discovery Sweep ringan (hanya berjalan sekali tiap 2 detik)
    private fun runPlayerDiscoverySweep(
        actorListPtr: Long,
        rawActorCount: Int,
        matrix: FloatArray,
        hasCam: Boolean,
        useAutoMode: Boolean,
        manualRootOff: Long,
        manualLocOff: Long,
        manualHealthOff: Long,
        manualMaxHealthOff: Long,
        manualTeamOff: Long,
        manualTeamFilter: Int
    ) {
        val now = System.currentTimeMillis()
        if (actorListPtr != lastActorListPtr) {
            lastActorListPtr = actorListPtr
            nonPlayerCache.clear()
            cachedPlayers.clear()
            localActorPtr = 0L
            localTeamId = -1
        }
        if (now - lastNonPlayerClearMs > NON_PLAYER_CLEAR_MS) {
            nonPlayerCache.clear()
            lastNonPlayerClearMs = now
        }

        val scanLimit = rawActorCount.coerceAtMost(MAX_SCAN_ACTORS)
        val bytesToRead = scanLimit * 8
        val gotBytes = readInto(actorListPtr, actorPtrBytes, bytesToRead)
        if (gotBytes < 8) return
        val ptrCount = gotBytes / 8

        val rOff = if (useAutoMode) autoRootCompOff else manualRootOff
        val lOff = if (useAutoMode) autoRelLocOff else manualLocOff
        if (rOff <= 0L || lOff <= 0L) return

        // 1. Jika Auto Mode dan playerVtables belum terkunci: cari LocalPlayer dekat kamera
        if (useAutoMode && playerVtables.isEmpty() && hasCam) {
            val nearby = ArrayList<NearbyCand>(12)
            val vtableFreq = HashMap<Long, Int>(64)

            for (i in 0 until ptrCount) {
                val actor = cleanAddr(actorPtrBuf.getLong(i * 8))
                if (actor == 0L || isInLibUe4(actor)) continue
                val vt = readPtr(actor)
                if (!isInLibUe4(vt)) continue
                vtableFreq[vt] = (vtableFreq[vt] ?: 0) + 1

                val rc = readPtr(actor + rOff)
                if (rc == 0L || isInLibUe4(rc)) continue
                if (!readBytes(rc + lOff, 12)) continue
                val wx = byteBuf.getFloat(0)
                val wy = byteBuf.getFloat(4)
                val wz = byteBuf.getFloat(8)
                if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
                if (wx == 0f && wy == 0f && wz == 0f) continue

                val dx = wx - camPos[0]
                val dy = wy - camPos[1]
                val dz = wz - camPos[2]
                val distSq = dx * dx + dy * dy + dz * dz
                if (distSq < 560f * 560f) {
                    val sw = matrix[3] * wx + matrix[7] * wy + matrix[11] * wz + matrix[15]
                    val ndcX = if (sw > 1f) (matrix[0] * wx + matrix[4] * wy + matrix[8] * wz + matrix[12]) / sw else 0f
                    nearby.add(NearbyCand(actor, vt, rc, distSq, ndcX, sw))
                }
            }

            nearby.sortBy { it.distSq }

            // Prioritas 1: Actor dekat kamera yang punya Instigator == this (100% APawn / Karakter, bukan senjata)
            for (c in nearby) {
                val freq = vtableFreq[c.vtable] ?: 0
                if (freq > 130) continue
                val instOff = findSelfInstigatorOffset(c.actorPtr)
                if (instOff > 0L) {
                    localActorPtr = c.actorPtr
                    autoInstigatorOff = instOff
                    playerVtables.add(c.vtable)
                    break
                }
            }

            // Prioritas 2 (fallback): Actor terdekat di tengah kamera dengan frekuensi VTable wajar (<120)
            if (playerVtables.isEmpty()) {
                for (c in nearby) {
                    val freq = vtableFreq[c.vtable] ?: 0
                    if (freq in 1..120 && (c.distSq < 150f * 150f || (c.depthCm > 30f && abs(c.ndcX) < 0.45f))) {
                        localActorPtr = c.actorPtr
                        playerVtables.add(c.vtable)
                        break
                    }
                }
            }

            if (playerVtables.isEmpty()) return
        }

        // 2. Kumpulkan seluruh karakter valid (lewat VTable karakter + Instigator check -> senjata/loot langsung dibuang)
        val seenThisSweep = HashSet<Long>(96)
        val matchedActors = ArrayList<CachedPlayer>(64)
        val allPlayerPtrs = ArrayList<Long>(64)
        var bestLocalDistSq = Float.MAX_VALUE
        var bestLocalCandidate = 0L

        for (i in 0 until ptrCount) {
            val actor = cleanAddr(actorPtrBuf.getLong(i * 8))
            if (actor == 0L || isInLibUe4(actor) || !seenThisSweep.add(actor)) continue
            if (useAutoMode && nonPlayerCache.contains(actor)) continue

            val vt = readPtr(actor)
            if (!isInLibUe4(vt)) {
                if (useAutoMode && nonPlayerCache.size < 4096) nonPlayerCache.add(actor)
                continue
            }

            if (useAutoMode) {
                var isPlayer = playerVtables.contains(vt)
                // Izinkan VTable tambahan (misal AI Bot) HANYA jika juga punya Instigator == this
                if (!isPlayer && autoInstigatorOff > 0L && playerVtables.size < 3) {
                    if (readPtr(actor + autoInstigatorOff) == actor) {
                        playerVtables.add(vt)
                        isPlayer = true
                    }
                }
                if (!isPlayer) {
                    if (nonPlayerCache.size < 4096) nonPlayerCache.add(actor)
                    continue
                }
            }

            val rc = readPtr(actor + rOff)
            if (rc == 0L || isInLibUe4(rc)) continue

            allPlayerPtrs.add(actor)

            if (hasCam && readBytes(rc + lOff, 12)) {
                val wx = byteBuf.getFloat(0)
                val wy = byteBuf.getFloat(4)
                val wz = byteBuf.getFloat(8)
                if (wx.isFinite() && wy.isFinite() && wz.isFinite()) {
                    val dx = wx - camPos[0]
                    val dy = wy - camPos[1]
                    val dz = wz - camPos[2]
                    val distSq = dx * dx + dy * dy + dz * dz
                    if (distSq < 520f * 520f && distSq < bestLocalDistSq) {
                        val sw = matrix[3] * wx + matrix[7] * wy + matrix[11] * wz + matrix[15]
                        val ndcX = if (sw > 1f) (matrix[0] * wx + matrix[4] * wy + matrix[8] * wz + matrix[12]) / sw else 0f
                        if (distSq < 150f * 150f || (sw > 30f && abs(ndcX) < 0.45f)) {
                            bestLocalDistSq = distSq
                            bestLocalCandidate = actor
                        }
                    }
                }
            }

            matchedActors.add(CachedPlayer(actor, rc, -1))
        }

        if (bestLocalCandidate != 0L) {
            localActorPtr = bestLocalCandidate
        } else if (localActorPtr != 0L && !seenThisSweep.contains(localActorPtr)) {
            localActorPtr = 0L
        }

        // 3. Auto-deteksi offset Health khusus pada daftar karakter (bukan senjata)
        if (useAutoMode && autoHealthOff <= 0L && allPlayerPtrs.isNotEmpty()) {
            val ordered = ArrayList<Long>(allPlayerPtrs.size)
            if (localActorPtr != 0L) ordered.add(localActorPtr)
            for (p in allPlayerPtrs) {
                if (p != localActorPtr) ordered.add(p)
            }
            autoHealthOff = detectHealthOnPlayers(ordered)
        }

        // 4. Auto-deteksi offset TeamID menggunakan LocalPlayer sebagai referensi
        if (useAutoMode && autoTeamIdOff <= 0L && localActorPtr != 0L && allPlayerPtrs.size >= 2) {
            val others = allPlayerPtrs.filter { it != localActorPtr }
            autoTeamIdOff = detectTeamIdOffset(localActorPtr, others)
        }

        val activeTeamOff = if (useAutoMode) autoTeamIdOff else manualTeamOff
        localTeamId = if (activeTeamOff > 0L && localActorPtr != 0L) {
            val tid = readInt(localActorPtr + activeTeamOff)
            if (tid in 1..200) tid else -1
        } else if (!useAutoMode && manualTeamFilter > 0) {
            manualTeamFilter
        } else {
            -1
        }

        // 5. Bangun cache akhir (hanya musuh, tanpa diri sendiri & tanpa tim)
        val activeHpOff = if (useAutoMode) autoHealthOff else manualHealthOff
        val activeMaxHpOff = if (useAutoMode) {
            if (autoHealthOff > 0L) autoHealthOff + autoMaxHealthStride else 0L
        } else {
            manualMaxHealthOff
        }

        cachedPlayers.clear()
        for (p in matchedActors) {
            if (p.actorPtr == localActorPtr) continue

            if (!useAutoMode && activeHpOff > 0L) {
                val hp = readFloat(p.actorPtr + activeHpOff)
                if (!hp.isFinite() || hp <= 0.1f || hp > 150f) continue
                if (activeMaxHpOff > 0L) {
                    val mhp = readFloat(p.actorPtr + activeMaxHpOff)
                    if (!mhp.isFinite() || mhp < 95f || mhp > 150f || hp > mhp + 1f) continue
                }
            }

            if (activeTeamOff > 0L) {
                val tid = readInt(p.actorPtr + activeTeamOff)
                p.teamId = tid
                if (localTeamId > 0 && tid == localTeamId) continue
                if (!useAutoMode && (tid <= 0 || tid > 200)) continue
            }

            cachedPlayers.add(p)
        }
    }

    private fun currentAutoMask(): Int {
        var mask = 0
        if (autoWorldPtrAddr != 0L) mask = mask or MASK_WORLD
        if (autoMatrixAddr != 0L) mask = mask or MASK_MATRIX
        if (autoRootCompOff > 0L && autoRelLocOff > 0L) mask = mask or MASK_ROOTLOC
        if (autoHealthOff > 0L || playerVtables.isNotEmpty()) mask = mask or MASK_HEALTH
        return mask
    }

    private fun resetScanState() {
        scanRegions = collectUe4WritableRegions(cachedPid)
        scanRegionIdx = 0
        scanCursor = if (scanRegions.isNotEmpty()) scanRegions[0].start else 0L
        scanTotalBytes = scanRegions.sumOf { it.end - it.start }
        scanDoneBytes = 0L
        scanFinished = false
        seenPtrs.clear()
        seenWorldCands.clear()
    }

    private fun stepIncrementalScan(): Float {
        val now = System.currentTimeMillis()
        if (autoWorldPtrAddr != 0L && autoMatrixAddr != 0L) return STATUS_OK

        if (scanFinished) {
            if (now - scanFinishedMs < RESCAN_COOLDOWN_MS) {
                return STATUS_AUTO_FAILED
            }
            resetScanState()
        } else if (scanRegions.isEmpty()) {
            resetScanState()
            if (scanRegions.isEmpty()) {
                scanFinished = true
                scanFinishedMs = now
                return STATUS_AUTO_FAILED
            }
        }

        val fd = memFd ?: return STATUS_MEM_DENIED
        val deadline = now + SLICE_BUDGET_MS
        val vmTailOffsets = longArrayOf(0x200L, 0x270L, 0x280L, 0x510L, 0x6D0L, 0x7C0L)
        val worldMidOffsets = longArrayOf(0x0L, 0x20L, 0x30L, 0x78L, 0x80L, 0x88L)

        while (scanRegionIdx < scanRegions.size) {
            val reg = scanRegions[scanRegionIdx]
            if (scanCursor < reg.start || scanCursor >= reg.end) {
                scanCursor = reg.start
            }

            while (scanCursor < reg.end) {
                if (System.currentTimeMillis() > deadline) {
                    return STATUS_SCANNING
                }

                val toRead = ((reg.end - scanCursor).coerceAtMost(scanChunk.size.toLong())).toInt()
                val n = try {
                    Os.pread(fd, scanChunk, 0, toRead, scanCursor)
                } catch (_: Throwable) {
                    -1
                }
                if (n <= 0) {
                    scanDoneBytes += (reg.end - scanCursor)
                    scanCursor = reg.end
                    break
                }

                var pos = 0
                while (pos + 8 <= n) {
                    val ptr = cleanAddr(scanChunkBuf.getLong(pos))
                    if (ptr != 0L && (ptr and 0x7L) == 0L && !isInLibUe4(ptr) && seenPtrs.add(ptr)) {
                        if (autoMatrixAddr == 0L) {
                            val sub = readPtr(ptr + 0x20L)
                            if (sub != 0L && !isInLibUe4(sub)) {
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

                        if (autoWorldPtrAddr == 0L) {
                            val ptrVtable = readPtr(ptr)
                            if (isInLibUe4(ptrVtable) && seenWorldCands.add(ptr) && tryValidateWorldVtable(ptr)) {
                                autoWorldPtrAddr = scanCursor + pos
                                autoWorldDerefDepth = 1
                                autoWorldMidOff = 0L
                            } else {
                                for (midOff in worldMidOffsets) {
                                    val cand = readPtr(ptr + midOff)
                                    if (cand != 0L && (cand and 0x7L) == 0L && !isInLibUe4(cand) &&
                                        seenWorldCands.add(cand) && isInLibUe4(readPtr(cand)) &&
                                        tryValidateWorldVtable(cand)
                                    ) {
                                        autoWorldPtrAddr = scanCursor + pos
                                        autoWorldDerefDepth = 2
                                        autoWorldMidOff = midOff
                                        break
                                    }
                                }
                            }
                        }

                        if (autoWorldPtrAddr != 0L && autoMatrixAddr != 0L) {
                            return STATUS_OK
                        }
                    }
                    pos += 8
                }

                scanCursor += n
                scanDoneBytes += n
            }

            scanRegionIdx++
            if (scanRegionIdx < scanRegions.size) {
                scanCursor = scanRegions[scanRegionIdx].start
            }
        }

        scanFinished = true
        scanFinishedMs = System.currentTimeMillis()
        return if (autoWorldPtrAddr != 0L && autoMatrixAddr != 0L) STATUS_OK else STATUS_AUTO_FAILED
    }

    private fun resolveAutoWorld(): Long {
        if (autoWorldPtrAddr == 0L) return 0L
        val first = readPtr(autoWorldPtrAddr)
        if (first == 0L) return 0L
        return if (autoWorldDerefDepth == 2) readPtr(first + autoWorldMidOff) else first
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
        val now = System.currentTimeMillis()

        var uWorld: Long
        var pLevelOff: Long
        var actorArrOff: Long
        var rootCompOff: Long
        var relLocOff: Long
        var healthOff: Long
        var maxHealthOff: Long

        if (useAutoMode) {
            if (autoWorldPtrAddr == 0L || autoMatrixAddr == 0L) {
                val scanState = stepIncrementalScan()
                if (scanState != STATUS_OK) {
                    outFloats[16] = scanState
                    val mask = currentAutoMask()
                    if (scanState == STATUS_SCANNING) {
                        val pct = if (scanTotalBytes > 0L) {
                            ((scanDoneBytes * 100L) / scanTotalBytes).toInt().coerceIn(0, 99)
                        } else 0
                        outFloats[17] = pct.toFloat()
                        outFloats[18] = mask.toFloat()
                        outFloats[19] = (scanTotalBytes / (1024f * 1024f))
                    } else {
                        outFloats[17] = mask.toFloat()
                        outFloats[18] = lastDetectedActors.toFloat()
                        outFloats[19] = (scanTotalBytes / (1024f * 1024f))
                    }
                    return outFloats.copyOf(HEADER_FLOATS)
                }
            }

            if (!readBytes(autoMatrixAddr, 64) || !isValidViewProjectionMatrix()) {
                consecutiveBadMatrix++
                if (consecutiveBadMatrix >= MAX_BAD_FRAMES_BEFORE_RESET) {
                    autoMatrixAddr = 0L
                    consecutiveBadMatrix = 0
                    resetScanState()
                }
                outFloats[16] = STATUS_SCANNING
                outFloats[18] = currentAutoMask().toFloat()
                return outFloats.copyOf(HEADER_FLOATS)
            }
            consecutiveBadMatrix = 0
            for (i in 0 until 16) {
                outFloats[i] = byteBuf.getFloat(i * 4)
            }

            uWorld = resolveAutoWorld()
            if (uWorld == 0L) {
                consecutiveBadWorld++
                if (consecutiveBadWorld >= MAX_BAD_FRAMES_BEFORE_RESET) {
                    autoWorldPtrAddr = 0L
                    autoRootCompOff = 0L
                    autoRelLocOff = 0L
                    autoHealthOff = 0L
                    autoTeamIdOff = 0L
                    playerVtables.clear()
                    cachedPlayers.clear()
                    nonPlayerCache.clear()
                    localActorPtr = 0L
                    consecutiveBadWorld = 0
                    resetScanState()
                }
                outFloats[16] = STATUS_SCANNING
                outFloats[18] = currentAutoMask().toFloat()
                return outFloats.copyOf(HEADER_FLOATS)
            }
            consecutiveBadWorld = 0

            pLevelOff = autoPLevelOff
            actorArrOff = autoActorArrOff
            rootCompOff = autoRootCompOff
            relLocOff = autoRelLocOff
            healthOff = autoHealthOff
            maxHealthOff = if (autoHealthOff > 0L) autoHealthOff + autoMaxHealthStride else 0L
        } else {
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
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }
        val actorListPtr = readPtr(pLevel + actorArrOff)
        val rawActorCount = readInt(pLevel + actorArrOff + 8L)
        if (actorListPtr == 0L || rawActorCount <= 0 || rawActorCount > 25000) {
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }

        if (useAutoMode && (rootCompOff <= 0L || relLocOff <= 0L)) {
            if (detectRootAndLocation(actorListPtr, rawActorCount)) {
                rootCompOff = autoRootCompOff
                relLocOff = autoRelLocOff
            } else {
                outFloats[16] = STATUS_AUTO_FAILED
                outFloats[17] = currentAutoMask().toFloat()
                outFloats[18] = rawActorCount.toFloat()
                outFloats[19] = (scanTotalBytes / (1024f * 1024f))
                return outFloats.copyOf(HEADER_FLOATS)
            }
        }

        val hasCam = extractCameraPos(outFloats, camPos)

        // Jalankan sweep hanya setiap 2 detik (atau saat cache kosong / ganti map)
        if (actorListPtr != lastActorListPtr ||
            (useAutoMode && playerVtables.isEmpty()) ||
            now - lastSweepMs >= SWEEP_INTERVAL_MS
        ) {
            lastSweepMs = now
            runPlayerDiscoverySweep(
                actorListPtr, rawActorCount, outFloats, hasCam, useAutoMode,
                cfg[6], cfg[7], cfg[8], cfg[9], cfg[10], cfg[12].toInt()
            )
            if (useAutoMode) {
                healthOff = autoHealthOff
                maxHealthOff = if (autoHealthOff > 0L) autoHealthOff + autoMaxHealthStride else 0L
            }
        }

        // FAST LOOP: hanya baca pemain yang sudah di-cache (hemat CPU >300x)
        var enemyCount = 0
        for (i in 0 until cachedPlayers.size) {
            if (enemyCount >= MAX_OUTPUT_ENEMIES) break
            val p = cachedPlayers[i]
            if (p.actorPtr == localActorPtr) continue

            var hp = 100f
            var maxHp = 100f
            if (healthOff > 0L) {
                hp = readFloat(p.actorPtr + healthOff)
                if (!hp.isFinite() || hp <= 0.1f || hp > 150f) continue
                if (maxHealthOff > 0L) {
                    maxHp = readFloat(p.actorPtr + maxHealthOff)
                    if (!maxHp.isFinite() || maxHp < 95f || maxHp > 150f || hp > maxHp + 1f) continue
                }
            }

            if (!readBytes(p.rootCompPtr + relLocOff, 12)) continue
            val wx = byteBuf.getFloat(0)
            val wy = byteBuf.getFloat(4)
            val wz = byteBuf.getFloat(8)
            if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
            if (wx == 0f && wy == 0f && wz == 0f) continue

            // Filter cadangan agar tidak pernah menggambar diri sendiri (FPP & TPP)
            if (hasCam) {
                val cdx = wx - camPos[0]
                val cdy = wy - camPos[1]
                val cdz = wz - camPos[2]
                val camDistSq = cdx * cdx + cdy * cdy + cdz * cdz
                if (camDistSq < 150f * 150f) continue
                if (localActorPtr == 0L && camDistSq < 430f * 430f) {
                    val sw = outFloats[3] * wx + outFloats[7] * wy + outFloats[11] * wz + outFloats[15]
                    if (sw > 1f) {
                        val ndcX = (outFloats[0] * wx + outFloats[4] * wy + outFloats[8] * wz + outFloats[12]) / sw
                        if (abs(ndcX) < 0.25f) continue
                    }
                }
            }

            // Deduplikasi 3D (jarak < 65 cm dianggap 1 tubuh yang sama -> anti ESP dobel)
            var isDuplicate = false
            for (k in 0 until enemyCount) {
                val prevIdx = HEADER_FLOATS + k * FLOATS_PER_ENTITY
                val ddx = wx - outFloats[prevIdx]
                val ddy = wy - outFloats[prevIdx + 1]
                val ddz = wz - outFloats[prevIdx + 2]
                if (ddx * ddx + ddy * ddy + ddz * ddz < 65f * 65f) {
                    isDuplicate = true
                    break
                }
            }
            if (isDuplicate) continue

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
        // Encode status: 2 = Auto + Filter Tim Aktif, 1 = Auto (Tim belum terkunci), 0 = Manual
        outFloats[19] = when {
            !useAutoMode -> 0f
            autoTeamIdOff > 0L && localTeamId > 0 -> 2f
            else -> 1f
        }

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
        cachedLibEnd = 0L
        cachedPkg = ""
        autoWorldPtrAddr = 0L
        autoWorldDerefDepth = 1
        autoWorldMidOff = 0L
        autoMatrixAddr = 0L
        autoRootCompOff = 0L
        autoRelLocOff = 0L
        autoHealthOff = 0L
        autoInstigatorOff = 0L
        autoTeamIdOff = 0L
        localActorPtr = 0L
        localTeamId = -1
        playerVtables.clear()
        cachedPlayers.clear()
        nonPlayerCache.clear()
        lastActorListPtr = 0L
        lastSweepMs = 0L
        lastNonPlayerClearMs = 0L
        consecutiveBadMatrix = 0
        consecutiveBadWorld = 0
        lastDetectedActors = 0
        scanRegions = emptyList()
        scanRegionIdx = 0
        scanCursor = 0L
        scanTotalBytes = 0L
        scanDoneBytes = 0L
        scanFinished = false
        scanFinishedMs = 0L
        seenPtrs.clear()
        seenWorldCands.clear()
    }
}
