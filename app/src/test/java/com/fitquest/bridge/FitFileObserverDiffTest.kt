package com.fitquest.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the path-dedup invariant of FitFileObserver.
 *
 * The watcher in direct-file mode treats the absolute file path
 * (e.g. `/sdcard/Android/data/{package}/files/{mac}/{TYPE}/{YEAR}/{file}.fit`)
 * as the dedup key. Two files with the same basename under
 * different device subdirs must be treated as distinct, and
 * files already in the known set must not be re-queued.
 *
 * The recursive walker itself needs Android runtime (File.walkTopDown
 * on a real /sdcard/Android/data/... tree) so it isn't exercised
 * here — we cover the pure diff function which is where the
 * invariant lives.
 */
class FitFileObserverDiffTest {

    private val pathA1 = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:01/ACTIVITY/2026/ACTIVITY_2026-04-07_07-14-16_227.fit"
    private val pathB1 = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:02/ACTIVITY/2026/ACTIVITY_2026-04-07_07-14-16_227.fit"
    private val pathA2 = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:01/SLEEP/2026/SLEEP_2026-04-07_07-14-16_227.fit"
    private val pathMonitor = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:01/MONITOR/2026/MONITOR_2026-04-07.fit"
    private val pathMetrics = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:01/METRICS/2026/METRICS_2026-04-07.fit"
    private val pathHrv = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:01/HRV_STATUS/2026/HRV_STATUS_2026-04-07.fit"

    @Test
    fun `empty known set returns all current`() {
        val current = setOf(pathA1, pathB1, pathA2)
        val new = FitFileObserver.extractNewPaths(current, emptySet())
        assertEquals(3, new.size)
        assertTrue(new.containsAll(current))
    }

    @Test
    fun `identical sets return empty`() {
        val current = setOf(pathA1, pathB1)
        val new = FitFileObserver.extractNewPaths(current, current)
        assertTrue(new.isEmpty())
    }

    @Test
    fun `same basename under different device MACs is NOT a duplicate`() {
        // device AA:BB:CC:DD:EE:01/ACTIVITY/2026/ACTIVITY_2026-04-07_07-14-16_227.fit
        // device AA:BB:CC:DD:EE:02/ACTIVITY/2026/ACTIVITY_2026-04-07_07-14-16_227.fit
        // Same filename, different parent. The path-dedup must
        // treat them as distinct.
        val known = setOf(pathA1)
        val current = setOf(pathA1, pathB1)
        val new = FitFileObserver.extractNewPaths(current, known)
        assertEquals(1, new.size)
        assertEquals(pathB1, new.first())
    }

    @Test
    fun `same basename across types is NOT a duplicate`() {
        // ACTIVITY vs SLEEP with the same timestamp+suffix — the
        // type segment in the path distinguishes them. Path
        // dedup handles this naturally.
        val known = setOf(pathA1)
        val current = setOf(pathA1, pathA2)
        val new = FitFileObserver.extractNewPaths(current, known)
        assertEquals(1, new.size)
        assertEquals(pathA2, new.first())
    }

    @Test
    fun `removed file is not returned as new`() {
        val known = setOf(pathA1, pathB1)
        val current = setOf(pathA1) // B's file was deleted
        val new = FitFileObserver.extractNewPaths(current, known)
        assertTrue("removed files must not surface as new", new.isEmpty())
    }

    @Test
    fun `Gadgetbridge layout full sweep — activity, sleep, monitor, metrics, hrv`() {
        val base = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:01"
        val known = mutableSetOf<String>()
        // First scan: activity + sleep from one device
        val firstScan = setOf(
            "$base/ACTIVITY/2026/ACTIVITY_2026-04-07.fit",
            "$base/SLEEP/2026/SLEEP_2026-04-07.fit",
        )
        val newAfterFirst = FitFileObserver.extractNewPaths(firstScan, known)
        assertEquals(2, newAfterFirst.size)
        known += newAfterFirst

        // Second scan: same files plus monitor, metrics, hrv
        val secondScan = firstScan + setOf(pathMonitor, pathMetrics, pathHrv)
        val newAfterSecond = FitFileObserver.extractNewPaths(secondScan, known)
        assertEquals(3, newAfterSecond.size)
        assertTrue(newAfterSecond.containsAll(setOf(pathMonitor, pathMetrics, pathHrv)))
    }

    @Test
    fun `multi-device sweep — two devices, same date, all types`() {
        // Two paired devices sync on the same day. Each writes
        // its own subdir. The path-dedup must keep all distinct.
        val devA = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:01"
        val devB = "/sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/AA:BB:CC:DD:EE:02"
        val current = setOf(
            "$devA/ACTIVITY/2026/ACTIVITY_2026-04-07.fit",
            "$devA/SLEEP/2026/SLEEP_2026-04-07.fit",
            "$devB/ACTIVITY/2026/ACTIVITY_2026-04-07.fit",
            "$devB/SLEEP/2026/SLEEP_2026-04-07.fit",
        )
        val new = FitFileObserver.extractNewPaths(current, emptySet())
        assertEquals(4, new.size)
        assertTrue(new.containsAll(current))
    }
}