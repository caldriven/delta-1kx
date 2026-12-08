package com.alex.mfppro.data

import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionLiqsTest {
    private val london = Killzones.KILLZONES.first { it.id == "london" }
    private val step = 15 * 60_000L
    // A January Tuesday: London is on UTC, so the London killzone is 07:00–10:00 UTC.
    private val day0 = ZonedDateTime.of(2026, 1, 13, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
    private fun at(h: Int, m: Int = 0, day: Int = 0) = day0 + day * 86_400_000L + (h * 60 + m) * 60_000L

    /** Flat 15m bars at 100 from [from] to [to], with [shape] bending some of them. */
    private fun bars(from: Long, to: Long, shape: (Long) -> Pair<Double, Double>? = { null }): List<Candle> =
        (from until to step step).map { t -> val (h, l) = shape(t) ?: (100.5 to 99.5); Candle(t, 100.0, h, l, 100.0, 1.0) }

    @Test
    fun highAndLowOfTheFinishedWindowRunUntilTaken() {
        val bs = bars(at(0), at(14)) { t ->
            when (t) {
                at(8) -> 105.0 to 99.5      // the killzone high
                at(9) -> 100.5 to 95.0      // the killzone low
                at(12) -> 106.0 to 99.5     // takes the high
                else -> null
            }
        }
        val ls = Killzones.sessionLiqs(bs, listOf(london))
        assertEquals(2, ls.size)
        val hi = ls.first { it.high }; val lo = ls.first { !it.high }
        assertEquals(105.0, hi.price); assertTrue(hi.taken); assertEquals(at(12), hi.end)
        assertEquals(at(7), hi.start); assertEquals(at(10), hi.formed)
        assertEquals(95.0, lo.price); assertFalse(lo.taken); assertEquals(bs.last().openTime, lo.end)
        assertEquals("LDN KZ H", hi.label)
    }

    @Test
    fun aRunningOrPartlyCoveredWindowGivesNoLevels() {
        // History starts mid-window and stops inside it.
        assertTrue(Killzones.sessionLiqs(bars(at(8), at(9, 30)), listOf(london)).isEmpty())
        // Starts before the window and stops inside it: still running.
        assertTrue(Killzones.sessionLiqs(bars(at(6), at(9)), listOf(london)).isEmpty())
    }

    @Test
    fun keepsTheLastSessionsPerWindow() {
        val bs = bars(at(0), at(12, day = 3))
        assertEquals(2, Killzones.sessionLiqs(bs, listOf(london), keep = 1).size)
        // Four mornings, all finished: fewer than asked for.
        assertEquals(8, Killzones.sessionLiqs(bs, listOf(london), keep = 5).size)
    }

    @Test
    fun defaultsDrawWhatTheChartAlwaysDrew() {
        val s = Killzones.Settings()
        assertTrue((Killzones.KILLZONES + Killzones.MARKETS).all(s::on))
        assertFalse(s.band); assertTrue(s.labels); assertFalse(s.liqs)
        assertEquals(Killzones.KILLZONES, s.liqWindows)
        assertEquals(listOf("tokyo"), Killzones.Settings(off = setOf("londonmkt", "nymkt"), liqSource = "mkt").liqWindows.map { it.id })
    }
}
