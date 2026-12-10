package li.klass.walkingpad2hc.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import li.klass.walkingpad2hc.settings.LastSeen
import li.klass.walkingpad2hc.settings.LastWritten

/**
 * Use-case matrix for the baseline/catch-up write decision. The invariant
 * under test: Health Connect never receives a step range twice — ambiguous
 * states must degrade to under-counting (or deferral), never duplication.
 */
class CatchUpPolicyTest {

    private val zone = ZoneId.of("UTC")
    private val todayStart = Instant.parse("2026-03-15T00:00:00Z").toEpochMilli()
    private val now = Instant.parse("2026-03-15T10:00:00Z").toEpochMilli()
    private val todayMorning = Instant.parse("2026-03-15T08:00:00Z").toEpochMilli()
    private val yesterdayEvening = Instant.parse("2026-03-14T20:00:00Z").toEpochMilli()

    private fun decide(
        steps: Long,
        lastWritten: LastWritten? = null,
        lastSeen: LastSeen? = null,
        own: OwnStepsSummary? = null,
        resetDetected: Boolean = false,
    ): CatchUpPolicy.Decision = CatchUpPolicy.decide(
        CatchUpPolicy.Input(steps, now, zone, lastWritten, lastSeen, own, resetDetected)
    )

    // ---- zero steps ------------------------------------------------------

    @Test
    fun `zero steps never writes`() {
        assertEquals(CatchUpPolicy.Decision.None, decide(0L, LastWritten(5_000, yesterdayEvening)))
    }

    // ---- fresh install (no marker) ----------------------------------------

    @Test
    fun `fresh install with empty HC writes full counter from start of day`() {
        val own = OwnStepsSummary(0L, null)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayStart, now, 4_500),
            decide(4_500, own = own),
        )
    }

    @Test
    fun `fresh install continues from latest own record to avoid duplicating it`() {
        val ownLatest = todayStart + 90 * 60_000L
        val own = OwnStepsSummary(100L, ownLatest)
        assertEquals(
            CatchUpPolicy.Decision.Write(ownLatest, now, 4_400),
            decide(4_500, own = own),
        )
    }

    @Test
    fun `fresh install skips write when HC already holds the counter`() {
        val own = OwnStepsSummary(4_500L, todayMorning)
        assertEquals(CatchUpPolicy.Decision.Covered, decide(4_500, own = own))
    }

    @Test
    fun `fresh install with unreadable HC summary defers instead of writing the full counter`() {
        // Regression: this used to write the full day counter again.
        assertEquals(
            CatchUpPolicy.Decision.Defer(todayStart, now, 4_500),
            decide(4_500, own = null),
        )
    }

    // ---- same-day restart --------------------------------------------------

    @Test
    fun `same-day restart writes only the gap after the marker`() {
        val lastWritten = LastWritten(5_000, todayMorning)
        val own = OwnStepsSummary(5_000, todayMorning)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayMorning, now, 1_000),
            decide(6_000, lastWritten, own = own),
        )
    }

    @Test
    fun `same-day restart with lagging marker is capped by own HC records`() {
        // Regression: process died between a successful HC write and
        // persisting the marker — the extra 800 steps must not be re-written.
        val lastWritten = LastWritten(5_000, todayMorning)
        val own = OwnStepsSummary(5_800, todayMorning)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayMorning, now, 200),
            decide(6_000, lastWritten, own = own),
        )
    }

    @Test
    fun `same-day restart is covered when own HC records already hold the counter`() {
        val lastWritten = LastWritten(5_000, todayMorning)
        val own = OwnStepsSummary(6_000, now - 60_000)
        assertEquals(CatchUpPolicy.Decision.Covered, decide(6_000, lastWritten, own = own))
    }

    @Test
    fun `same-day restart below the marker is covered even without own summary`() {
        val lastWritten = LastWritten(6_000, todayMorning)
        assertEquals(CatchUpPolicy.Decision.Covered, decide(5_500, lastWritten))
    }

    @Test
    fun `same-day restart with unreadable HC summary defers the gap`() {
        val lastWritten = LastWritten(5_000, todayMorning)
        assertEquals(
            CatchUpPolicy.Decision.Defer(todayMorning, now, 1_000),
            decide(6_000, lastWritten, own = null),
        )
    }

    @Test
    fun `same-day start is clamped to before now`() {
        val lastWritten = LastWritten(5_000, now + 60_000)
        val own = OwnStepsSummary(5_000, now + 60_000)
        val decision = decide(6_000, lastWritten, own = own) as CatchUpPolicy.Decision.Write
        assertEquals(now - 1, decision.start)
    }

    // ---- first sync of a new day -------------------------------------------

    @Test
    fun `new day with reset counter writes the full counter`() {
        val lastWritten = LastWritten(8_000, yesterdayEvening)
        val lastSeen = LastSeen(8_000, yesterdayEvening)
        val own = OwnStepsSummary(0L, null)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayStart, now, 3_000),
            decide(3_000, lastWritten, lastSeen, own),
        )
    }

    @Test
    fun `new day with reset counter is covered when HC already holds it`() {
        val lastWritten = LastWritten(8_000, yesterdayEvening)
        val lastSeen = LastSeen(8_000, yesterdayEvening)
        val own = OwnStepsSummary(4_000, todayMorning)
        assertEquals(CatchUpPolicy.Decision.Covered, decide(3_000, lastWritten, lastSeen, own))
    }

    @Test
    fun `new day with reset counter and unreadable HC summary defers`() {
        val lastWritten = LastWritten(8_000, yesterdayEvening)
        val lastSeen = LastSeen(8_000, yesterdayEvening)
        assertEquals(
            CatchUpPolicy.Decision.Defer(todayStart, now, 3_000),
            decide(3_000, lastWritten, lastSeen, own = null),
        )
    }

    @Test
    fun `new day with counter that kept counting writes only the excess over the last known value`() {
        // Regression: this used to re-post the full counter including
        // everything already written yesterday.
        val lastWritten = LastWritten(8_000, yesterdayEvening)
        val lastSeen = LastSeen(8_000, yesterdayEvening)
        val own = OwnStepsSummary(0L, null)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayStart, now, 600),
            decide(8_600, lastWritten, lastSeen, own),
        )
    }

    @Test
    fun `new day with counter at the last known value is covered`() {
        val lastWritten = LastWritten(8_000, yesterdayEvening)
        val lastSeen = LastSeen(8_000, yesterdayEvening)
        val own = OwnStepsSummary(0L, null)
        assertEquals(CatchUpPolicy.Decision.Covered, decide(8_000, lastWritten, lastSeen, own))
    }

    @Test
    fun `new day continuation is also capped by own HC records`() {
        val lastWritten = LastWritten(8_000, yesterdayEvening)
        val lastSeen = LastSeen(8_000, yesterdayEvening)
        val ownLatest = now - 120_000
        val own = OwnStepsSummary(8_500, ownLatest)
        assertEquals(
            CatchUpPolicy.Decision.Write(ownLatest, now, 100),
            decide(8_600, lastWritten, lastSeen, own),
        )
    }

    @Test
    fun `new day without lastSeen falls back to the marker for continuation`() {
        val lastWritten = LastWritten(8_000, yesterdayEvening)
        val own = OwnStepsSummary(0L, null)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayStart, now, 1_000),
            decide(9_000, lastWritten, lastSeen = null, own = own),
        )
    }

    @Test
    fun `no state at all with unreadable HC summary defers`() {
        assertEquals(
            CatchUpPolicy.Decision.Defer(todayStart, now, 4_500),
            decide(4_500, lastWritten = null, lastSeen = null, own = null),
        )
    }

    // ---- counter reset: new epoch (D8) --------------------------------------

    @Test
    fun `reset counter writes the new epoch fully - steps posted before the reset are not coverage`() {
        // The user scenario: 1,000 steps were posted this morning (old epoch);
        // the treadmill power-cycled; the fresh session reports 500 steps.
        // The morning steps must NOT swallow the new session's steps.
        val own = OwnStepsSummary(total = 1_000, latestEndTime = todayMorning, sinceTotal = 0)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayMorning, now, 500),
            decide(500, LastWritten(1_000, todayMorning), LastSeen(1_000, todayMorning), own, resetDetected = true),
        )
    }

    @Test
    fun `reset counter reconciles against epoch records only`() {
        val own = OwnStepsSummary(total = 1_000, latestEndTime = todayMorning, sinceTotal = 500)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayMorning, now, 300),
            decide(800, LastWritten(1_000, todayMorning), LastSeen(1_000, todayMorning), own, resetDetected = true),
        )
    }

    @Test
    fun `reset counter below epoch coverage is covered`() {
        val own = OwnStepsSummary(total = 1_000, latestEndTime = todayMorning, sinceTotal = 600)
        assertEquals(CatchUpPolicy.Decision.Covered, decide(500, own = own, resetDetected = true))
    }

    @Test
    fun `reset counter with unreadable HC summary defers`() {
        assertEquals(
            CatchUpPolicy.Decision.Defer(todayStart, now, 500),
            decide(500, own = null, resetDetected = true),
        )
    }

    @Test
    fun `reset counter spreads the unknown interval at a plausible cadence instead of refusing`() {
        // The reset happened unobserved; a large count over a short interval
        // is genuine new-epoch walking and must not be refused by the rate gate.
        val own = OwnStepsSummary(total = 1_000, latestEndTime = now - 30_000, sinceTotal = 0)
        val decision = decide(2_000, own = own, resetDetected = true) as CatchUpPolicy.Decision.Write
        assertEquals(now - 500_000, decision.start)
        assertEquals(2_000, decision.count)
        assertFalse(DeltaRatePolicy.isImplausible(decision.count, decision.end - decision.start))
    }

    @Test
    fun `same-day restart after a reset reconciles against epoch records only`() {
        // Old epoch posted 1,000 this morning; reset; 500 of the new epoch
        // posted; app restarts; counter reads 800. The day total (1,500)
        // must not swallow the 300 genuinely new steps.
        val lastWritten = LastWritten(500, todayMorning)
        val own = OwnStepsSummary(total = 1_500, latestEndTime = todayMorning, sinceTotal = 500)
        assertEquals(
            CatchUpPolicy.Decision.Write(todayMorning, now, 300),
            decide(800, lastWritten, own = own),
        )
    }
}
