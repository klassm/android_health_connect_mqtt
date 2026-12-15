package li.klass.walkingpad2hc.sync

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import li.klass.walkingpad2hc.settings.LastWritten

/**
 * Pure decision rules for the catch-up write performed when the first MQTT
 * message after a service start establishes the baseline.
 *
 * Publisher contract (confirmed against the macOS client's source,
 * Workout.swift): the published `stepsTotal` is a DAILY accumulator — it
 * starts at zero each calendar day, is restored from disk to TODAY's steps
 * when the upstream client restarts, and publishes only on changes or
 * every 30 s. Yesterday's counter positions therefore say nothing about
 * today.
 *
 * Invariant: Health Connect must never receive a step range twice. Where
 * the available state is ambiguous, the policy prefers UNDER-counting
 * over duplicating: duplicates are permanent, while missed steps are
 * covered by subsequent delta records.
 *
 * The authoritative source for "what has already been posted" is the
 * app's own Health Connect records for today ([OwnStepsSummary]); the
 * persisted `lastWritten` marker is only a same-day hint.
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
        val own: OwnStepsSummary?,
        val retained: Boolean = false,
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

        val decision = if (lastWritten != null && lastWrittenDay == today) {
            decideSameDay(steps, now, todayStart, lastWritten, input.own)
        } else {
            decideAcrossDays(steps, now, todayStart, input.retained, input.own)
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
     * Restart on the same day the marker was written. The marker may lag
     * reality, so the gap is computed against the higher of the marker and
     * the app's own records for today.
     */
    private fun decideSameDay(
        steps: Long,
        now: Long,
        todayStart: Long,
        lastWritten: LastWritten,
        own: OwnStepsSummary?,
    ): Decision {
        if (steps <= lastWritten.endSteps) return Decision.Covered
        val ownTotal = own?.total ?: return Decision.Defer(
            start = clampStart(lastWritten.endTime, todayStart, now),
            end = now,
            count = steps - lastWritten.endSteps,
        )
        val covered = maxOf(lastWritten.endSteps, ownTotal)
        if (steps <= covered) return Decision.Covered
        return Decision.Write(
            start = clampStart(lastWritten.endTime, todayStart, now),
            end = now,
            count = steps - covered,
        )
    }

    /**
     * First sync of a new day (or fresh install). The published counter
     * only ever reports TODAY's steps, so yesterday's marker positions are
     * not coverage — coverage is exactly what this app already wrote to
     * Health Connect today.
     *
     * A retained snapshot is the broker's replay of the last publish,
     * which may be yesterday's final total. It must never be written into
     * today: live messages carry today's truth, and an unposted gap
     * self-heals on the next live message (under-count bias).
     */
    private fun decideAcrossDays(
        steps: Long,
        now: Long,
        todayStart: Long,
        retained: Boolean,
        own: OwnStepsSummary?,
    ): Decision {
        if (retained) return Decision.Covered
        val start = clampStart(own?.latestEndTime ?: todayStart, todayStart, now)
        val ownTotal = own?.total
        return when {
            ownTotal == null -> Decision.Defer(start = start, end = now, count = steps)
            steps <= ownTotal -> Decision.Covered
            else -> Decision.Write(start = start, end = now, count = steps - ownTotal)
        }
    }

    private fun clampStart(start: Long, todayStart: Long, now: Long): Long =
        minOf(maxOf(start, todayStart), now - 1)
}
