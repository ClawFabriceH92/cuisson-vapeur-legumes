package com.trucdecomptable.cuissonvapeur.domain.plan

import com.trucdecomptable.cuissonvapeur.domain.model.Season
import com.trucdecomptable.cuissonvapeur.domain.model.Vegetable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Regression tests for report §2.1/§2.2/§2.3/§2.4: extending a session must
 * not move the start instant, must not rewind the step labels and must not
 * reset the progress ring.
 */
class CookingTimelineTest {

    private val minute = CookingTimeline.MILLIS_PER_MINUTE

    private fun veg(duration: Int): Vegetable = Vegetable(
        id = "v$duration",
        name = "v$duration",
        displayedRange = "$duration min",
        durationMinutes = duration,
        benefits = emptyList(),
        category = null,
        seasons = setOf(Season.ETE),
        kcalPer100g = 1,
        emoji = "🥕",
    )

    /** 7-minute plan with a 4-minute vegetable (départ 3) and a 7-minute one. */
    private val plan = CookingPlanCalculator.compute(listOf(veg(4), veg(7)))

    @Test
    fun `extending while running keeps the start instant and the elapsed time`() {
        val start = 1_000_000L
        val end = start + 7 * minute
        val now = start + 2 * minute

        val elapsedBefore = CookingTimeline.elapsedSeconds(start, now, 7 * 60)

        // User taps "+2 min" at t=2: end grows by 2, extended total grows by 2.
        val extendedEnd = end + 2 * minute
        val extendedTotal = CookingTimeline.totalMinutes(plan.totalMinutes, 2)
        val startAfter = CookingTimeline.startEpochMillis(extendedEnd, extendedTotal)
        val elapsedAfter = CookingTimeline.elapsedSeconds(startAfter, now, extendedTotal * 60)

        assertEquals(start, startAfter)
        assertEquals(elapsedBefore, elapsedAfter)
        assertEquals(2 * 60, elapsedAfter)
    }

    @Test
    fun `step labels do not regress after an extension`() {
        val start = 1_000_000L
        val now = start + 4 * minute
        val step = plan.steps.first { it.vegetable.durationMinutes == 4 }

        val elapsedBefore = CookingTimeline.elapsedSeconds(start, now, 7 * 60)
        val extendedEnd = start + 9 * minute
        val extendedTotal = CookingTimeline.totalMinutes(plan.totalMinutes, 2)
        val elapsedAfter = CookingTimeline.elapsedSeconds(
            CookingTimeline.startEpochMillis(extendedEnd, extendedTotal),
            now,
            extendedTotal * 60,
        )

        // At t=4 the 4-min vegetable (départ 3) has been added but is not
        // done yet — the old formula rewound it to A_VENIR after +2 min.
        assertEquals(4 * 60, elapsedBefore)
        assertEquals(4 * 60, elapsedAfter)
        assertEquals(CookingStepState.AJOUTER_MAINTENANT, CookingTimeline.stepState(elapsedBefore, step))
        assertEquals(
            CookingTimeline.stepState(elapsedBefore, step),
            CookingTimeline.stepState(elapsedAfter, step),
        )
    }

    @Test
    fun `progress ring uses the extended duration`() {
        val totalSeconds = CookingTimeline.totalMinutes(plan.totalMinutes, 2) * 60
        val remainingSeconds = 7 * 60 // 2 minutes elapsed on a 9-minute session

        val progress = 1f - remainingSeconds.toFloat() / totalSeconds

        assertEquals(9 * 60, totalSeconds)
        assertEquals(0.2222f, progress, 0.001f)
    }

    @Test
    fun `extending after the alarm restarts from now for the full extension`() {
        val start = 1_000_000L
        val end = start + 7 * minute
        val now = end + 30_000L // tapped 30 s after the alarm

        // Repository rule: base = max(end, now), then + minutes.
        val newEnd = maxOf(end, now) + 2 * minute
        val total = CookingTimeline.totalMinutes(plan.totalMinutes, 2)
        val newStart = CookingTimeline.startEpochMillis(newEnd, total)

        assertEquals(now + 2 * minute, newEnd)
        // At the moment of the tap, the timeline reads the original 7 minutes
        // elapsed: all steps are done, and exactly 2 minutes remain.
        assertEquals(7 * 60, CookingTimeline.elapsedSeconds(newStart, now, total * 60))
        assertEquals(2 * minute, newEnd - now)
    }
}
