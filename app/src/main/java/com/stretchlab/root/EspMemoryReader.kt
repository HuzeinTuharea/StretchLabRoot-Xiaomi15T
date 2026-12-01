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

        private const val MAX_SCAN_ACTORS = 1400
        private const val MAX_OUTPUT_ENEMIES = 64
        private const val HEADER_FLOATS = 20
        private const val FLOATS_PER_ENTITY = 6
        private const val SLICE_BUDGET_MS = 180L
        private const val RESCAN_COOLDOWN_MS = 8000L
        private const val HEALTH_RETRY_MS = 2500L
    }

    private data class MemRegion(val start: Long, val end: Long)

    private var cachedPkg: String = ""
    private var cachedPid: Int = -1
    private var cachedLibBase: Long = 0L
    private var cachedLibEnd: Long = 0L
    private var memFd: FileDescriptor? = null

    // Hasil Auto-Scan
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
    private var lastHealthRetryMs: Long = 0L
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

    private val rawBuf = ByteArray(128)
    private val byteBuf = ByteBuffer.wrap(rawBuf).order(ByteOrder.LITTLE_ENDIAN)
    private val actorBuf = ByteArray(6144)
    private val actorByteBuf = ByteBuffer.wrap(actorBuf).order(ByteOrder.LITTLE_ENDIAN)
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

                // Baca 16 pointer pertama dalam 1 syscall ke actorBuf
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

                // UWorld + ULevel + TArray<AActor*> asli terverifikasi via VTable libUE4
                autoPLevelOff = pOff
                autoActorArrOff = aOff
                lastDetectedActors = count

                if (detectRootAndLocation(listPtr, count)) {
                    autoHealthOff = detectHealthOffset(listPtr, count, autoRootCompOff, autoRelLocOff)
                    lastHealthRetryMs = System.currentTimeMillis()
                }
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

        // Cari offset RootComponent di 0x100..0x2F8 (step 8)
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

        // Cari offset RelativeLocation di 0x100..0x280 (step 4)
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

    private fun detectHealthOffset(listPtr: Long, count: Int, rootOff: Long, locOff: Long): Long {
        if (rootOff <= 0L || locOff <= 0L) return 0L
        val step = (count / 260).coerceAtLeast(1)
        val maxOffIdx = 0x1800 / 4
        val hits4 = IntArray(maxOffIdx)
        val hits8 = IntArray(maxOffIdx)
        var inspected = 0

        var idx = 0
        while (idx < count && inspected < 260) {
            val actor = readPtr(listPtr + idx * 8L)
            idx += step
            if (actor == 0L || isInLibUe4(actor) || !isInLibUe4(readPtr(actor))) continue
            val rc = readPtr(actor + rootOff)
            if (rc == 0L || !readBytes(rc + locOff, 12)) continue
            val wx = byteBuf.getFloat(0)
            val wy = byteBuf.getFloat(4)
            if (!wx.isFinite() || !wy.isFinite() || abs(wx) + abs(wy) < 50f) continue

            val n = readInto(actor + 0x500L, actorBuf, 0x1800)
            if (n < 0x800) continue
            inspected++

            var pos = 0
            while (pos + 12 <= n) {
                val hp = actorByteBuf.getFloat(pos)
                if (hp.isFinite() && hp in 1.0f..100.5f) {
                    val m4 = actorByteBuf.getFloat(pos + 4)
                    if (m4.isFinite() && m4 in 99.5f..100.5f) {
                        hits4[pos ushr 2]++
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
        val maxReasonable = (inspected * 6 / 10).coerceAtLeast(10).coerceAtMost(120)

        var bestOff = 0L
        var bestScore = 0
        var bestStride = 4L

        for (i in hits4.indices) {
            val h = hits4[i]
            if (h in 1..maxReasonable) {
                val off = 0x500L + i * 4L
                val score = h * 10 + if (off >= 0x800L) 5 else 0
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
                if (h in 1..maxReasonable) {
                    val off = 0x500L + i * 4L
                    val score = h * 10 + if (off >= 0x800L) 5 else 0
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

    private fun currentAutoMask(): Int {
        var mask = 0
        if (autoWorldPtrAddr != 0L) mask = mask or MASK_WORLD
        if (autoMatrixAddr != 0L) mask = mask or MASK_MATRIX
        if (autoRootCompOff > 0L && autoRelLocOff > 0L) mask = mask or MASK_ROOTLOC
        if (autoHealthOff > 0L) mask = mask or MASK_HEALTH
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
                        // 1. Cari ViewMatrix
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

                        // 2. Cari UWorld (1-level & 2-level via VTable libUE4)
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
                autoMatrixAddr = 0L
                resetScanState()
                outFloats[16] = STATUS_SCANNING
                outFloats[18] = currentAutoMask().toFloat()
                return outFloats.copyOf(HEADER_FLOATS)
            }
            for (i in 0 until 16) {
                outFloats[i] = byteBuf.getFloat(i * 4)
            }

            uWorld = resolveAutoWorld()
            if (uWorld == 0L) {
                autoWorldPtrAddr = 0L
                autoRootCompOff = 0L
                autoRelLocOff = 0L
                autoHealthOff = 0L
                resetScanState()
                outFloats[16] = STATUS_SCANNING
                outFloats[18] = currentAutoMask().toFloat()
                return outFloats.copyOf(HEADER_FLOATS)
            }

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
            if (useAutoMode) {
                autoWorldPtrAddr = 0L
                resetScanState()
            }
            outFloats[16] = STATUS_BAD_WORLD
            return outFloats.copyOf(HEADER_FLOATS)
        }
        val actorListPtr = readPtr(pLevel + actorArrOff)
        val rawActorCount = readInt(pLevel + actorArrOff + 8L)
        if (actorListPtr == 0L || rawActorCount <= 0 || rawActorCount > 25000) {
            if (useAutoMode) {
                autoWorldPtrAddr = 0L
                resetScanState()
            }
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

        if (useAutoMode && healthOff <= 0L) {
            val now = System.currentTimeMillis()
            if (now - lastHealthRetryMs >= HEALTH_RETRY_MS) {
                lastHealthRetryMs = now
                autoHealthOff = detectHealthOffset(actorListPtr, rawActorCount, rootCompOff, relLocOff)
                healthOff = autoHealthOff
                maxHealthOff = if (autoHealthOff > 0L) autoHealthOff + autoMaxHealthStride else 0L
            }
            if (healthOff <= 0L) {
                outFloats[16] = STATUS_AUTO_FAILED
                outFloats[17] = currentAutoMask().toFloat()
                outFloats[18] = rawActorCount.toFloat()
                outFloats[19] = (scanTotalBytes / (1024f * 1024f))
                return outFloats.copyOf(HEADER_FLOATS)
            }
        }

        val scanLimit = rawActorCount.coerceAtMost(MAX_SCAN_ACTORS)
        var enemyCount = 0

        for (i in 0 until scanLimit) {
            if (enemyCount >= MAX_OUTPUT_ENEMIES) break
            val actor = readPtr(actorListPtr + i * 8L)
            if (actor == 0L) continue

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
        cachedLibEnd = 0L
        cachedPkg = ""
        autoWorldPtrAddr = 0L
        autoWorldDerefDepth = 1
        autoWorldMidOff = 0L
        autoMatrixAddr = 0L
        autoRootCompOff = 0L
        autoRelLocOff = 0L
        autoHealthOff = 0L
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
