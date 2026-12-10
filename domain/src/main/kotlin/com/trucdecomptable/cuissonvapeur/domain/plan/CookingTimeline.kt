package com.trucdecomptable.cuissonvapeur.domain.plan

/**
 * EF-18: a step's lifecycle, derived from the *real* elapsed cooking time
 * (never from a fixed "ready in 30 s" guess).
 */
enum class CookingStepState { A_VENIR, AJOUTER_MAINTENANT, AJOUTEE }

/**
 * The single source of truth for every time computation of a cooking
 * session (EF-16/EF-22/EF-24), shared by the alarm repository and the timer
 * UI. Keeping it in `:domain` makes it pure and unit-testable.
 *
 * Invariant: the session's start instant is derived from its absolute end
 * timestamp and the **full** duration, extensions included:
 *
 *     start = end - (plan.totalMinutes + extendedMinutesTotal)
 *
 * Extending while running moves `end` and `extendedMinutesTotal` by the same
 * amount, so `start` — and therefore every step offset already elapsed — does
 * not move. Deriving `start` from `end - plan.totalMinutes` instead (the old
 * bug) shifted the start later by the extension and made "+2 min" rewind the
 * step labels and the progress ring.
 */
object CookingTimeline {

    const val SECONDS_PER_MINUTE = 60
    const val MILLIS_PER_SECOND = 1_000L
    const val MILLIS_PER_MINUTE = 60_000L

    /** Total duration of a session, extensions included. */
    fun totalMinutes(planMinutes: Int, extendedMinutes: Int): Int =
        planMinutes.coerceAtLeast(0) + extendedMinutes.coerceAtLeast(0)

    /** Absolute instant at which the session actually started, extensions included. */
    fun startEpochMillis(endEpochMillis: Long, totalMinutes: Int): Long =
        endEpochMillis - totalMinutes.coerceAtLeast(0).toLong() * MILLIS_PER_MINUTE

    /** Elapsed cooking seconds, clamped to the session's full duration. */
    fun elapsedSeconds(startEpochMillis: Long, nowEpochMillis: Long, totalSeconds: Int): Int =
        ((nowEpochMillis - startEpochMillis) / MILLIS_PER_SECOND)
            .toInt()
            .coerceIn(0, totalSeconds.coerceAtLeast(0))

    /** EF-18/EF-24: label a step from the elapsed time only, never from `end`. */
    fun stepState(elapsedSeconds: Int, step: CookingStep): CookingStepState = when {
        elapsedSeconds >= step.readyOffsetMinutes * SECONDS_PER_MINUTE -> CookingStepState.AJOUTEE
        elapsedSeconds >= step.startOffsetMinutes * SECONDS_PER_MINUTE -> CookingStepState.AJOUTER_MAINTENANT
        else -> CookingStepState.A_VENIR
    }
}
