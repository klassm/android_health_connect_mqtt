package li.klass.walkingpad2hc.sync

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import li.klass.walkingpad2hc.settings.LastSeen
import li.klass.walkingpad2hc.settings.LastWritten

/**
 * Pure decision rules for the catch-up write performed when the first MQTT
 * message after a service start establishes the baseline.
 *
 * Invariant: Health Connect must never receive a step range twice. Where the
 * available state is ambiguous (e.g. the persisted markers may lag behind
 * reality because the process died between a successful write and persisting
 * the marker), the policy prefers UNDER-counting over duplicating:
 * duplicates are permanent, while missed steps are covered by subsequent
 * delta records.
 *
 * The treadmill's counter (`stepsTotal`) is a position within the current
 * COUNTER EPOCH: a power-cycle starts a fresh epoch (observed Oct 27 total
 * 11,295 → Oct 28 total 8,867 — a cumulative counter cannot decrease, so
 * the epoch boundary is real). Health Connect entries carry calendar-day
 * step counts. The two units must never be subtracted from each other:
 * after a reset, only own records written within the new epoch count as
 * already posted — steps posted before the reset belong to a different
 * epoch and must not swallow the new session's first steps.
 */
object CatchUpPolicy {

    sealed interface Decision {
        /** Nothing to do (e.g. zero steps). */
        data object None : Decision

        /** Health Connect already holds everything — align the marker, no write. */
        data object Covered : Decision

        /** Reconciled write: own records were read and the count is the verified gap. */
        data class Write(val start: Long, val end: Long, val count: Long) : Decision

        /**
         * A write is needed, but reconciliation failed (own records unreadable).
         * Carries the would-be record so the caller can park it as pending;
         * the retry path re-checks coverage before writing.
         */
        data class Defer(val start: Long, val end: Long, val count: Long) : Decision
    }

    data class Input(
        val steps: Long,
        val now: Long,
        val zone: ZoneId,
        val lastWritten: LastWritten?,
        val lastSeen: LastSeen?,
        val own: OwnStepsSummary?,
        /** A counter decrease was observed: a fresh counter epoch begins now. */
        val resetDetected: Boolean = false,
    )

    fun decide(input: Input): Decision {
        val steps = input.steps
        if (steps <= 0) return Decision.None
        val now = input.now
        val todayStart = HealthConnectWriter.startOfTodayMillis(now, input.zone)
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(now), input.zone)
        val lastWritten = input.lastWritten
        val lastWrittenDay = lastWritten?.let {
            LocalDate.ofInstant(Instant.ofEpochMilli(it.endTime), input.zone)
        }

        val decision = when {
            input.resetDetected -> decideAfterReset(steps, now, todayStart, input.own)
            lastWritten != null && lastWrittenDay == today ->
                decideSameDay(steps, now, todayStart, lastWritten, input.own)
            else ->
                decideAcrossDays(steps, now, todayStart, lastWritten, input.lastSeen, input.own)
        }
        // Defense in depth: never write without a successful reconciliation
        // read — an unreadable own-record summary must not be treated as an
        // empty Health Connect.
        return if (decision is Decision.Write && input.own == null) {
            Decision.Defer(decision.start, decision.end, decision.count)
        } else {
            decision
        }
    }

    /**
     * The counter decreased — a fresh epoch begins. Everything the new
     * epoch reports is genuine walking; the only valid coverage is what this
     * app wrote within the new epoch ([OwnStepsSummary.sinceTotal]). The
     * reset happened unobserved, so the walked interval is unknown: spread
     * the count at the maximum plausible cadence so the rate gate cannot
     * refuse genuine steps over an unknowable interval.
     */
    private fun decideAfterReset(steps: Long, now: Long, todayStart: Long, own: OwnStepsSummary?): Decision {
        val covered = own.epochSteps()
        if (steps <= covered) return Decision.Covered
        val count = steps - covered
        val earliestPlausible = now - (count * 1000 / DeltaRatePolicy.MAX_STEPS_PER_SECOND).toLong()
        val start = clampStart(minOf(own?.latestEndTime ?: todayStart, earliestPlausible), todayStart, now)
        return Decision.Write(start = start, end = now, count = count)
    }

    /**
     * Restart on the same day the marker was written. The marker may lag
     * reality, so the gap is computed against the higher of the marker and
     * the app's own records within the current epoch.
     */
    private fun decideSameDay(
        steps: Long,
        now: Long,
        todayStart: Long,
        lastWritten: LastWritten,
        own: OwnStepsSummary?,
    ): Decision {
        if (steps <= lastWritten.endSteps) return Decision.Covered
        if (own == null) return Decision.Defer(
            start = clampStart(lastWritten.endTime, todayStart, now),
            end = now,
            count = steps - lastWritten.endSteps,
        )
        val covered = maxOf(lastWritten.endSteps, own.epochSteps())
        if (steps <= covered) return Decision.Covered
        return Decision.Write(
            start = clampStart(lastWritten.endTime, todayStart, now),
            end = now,
            count = steps - covered,
        )
    }

    /**
     * Fresh install (no marker) or first sync of a new day. Distinguishes a
     * counter that kept counting across the day boundary from one that was
     * reset while the app was dead (no decrease was observed live): if the
     * incoming value exceeds every counter value seen or written before,
     * the counter continued and only the excess over the highest known
     * value is new; otherwise the counter restarted and everything it
     * reports — minus what this app already wrote within the epoch — is new.
     */
    private fun decideAcrossDays(
        steps: Long,
        now: Long,
        todayStart: Long,
        lastWritten: LastWritten?,
        lastSeen: LastSeen?,
        own: OwnStepsSummary?,
    ): Decision {
        val lastWrittenSteps = lastWritten?.endSteps
        val lastSeenSteps = lastSeen?.steps
        val knownHigh = maxOf(
            lastWrittenSteps ?: Long.MIN_VALUE,
            lastSeenSteps ?: Long.MIN_VALUE,
        )
        return if (steps >= knownHigh) {
            // Counter continued across the day boundary (or nothing was ever
            // seen before). Everything up to the highest known counter value
            // was already posted on a previous day. An incoming value exactly
            // equal to the highest known value means no new steps — never a
            // full re-post.
            val covered = maxOf(
                if (knownHigh == Long.MIN_VALUE) 0L else knownHigh,
                own.epochSteps(),
            )
            if (steps <= covered) {
                Decision.Covered
            } else {
                Decision.Write(
                    start = clampStart(own?.latestEndTime ?: todayStart, todayStart, now),
                    end = now,
                    count = steps - covered,
                )
            }
        } else {
            // Counter reset inferred by magnitude alone.
            val start = clampStart(own?.latestEndTime ?: todayStart, todayStart, now)
            if (own == null) {
                Decision.Defer(start = start, end = now, count = steps)
            } else {
                val covered = own.epochSteps()
                if (steps <= covered) Decision.Covered
                else Decision.Write(start = start, end = now, count = steps - covered)
            }
        }
    }

    /**
     * Own steps within the current counter epoch; falls back to all of
     * today's own steps when no epoch boundary is known.
     */
    private fun OwnStepsSummary?.epochSteps(): Long = this?.sinceTotal ?: this?.total ?: 0L

    private fun clampStart(start: Long, todayStart: Long, now: Long): Long =
        minOf(maxOf(start, todayStart), now - 1)
}
