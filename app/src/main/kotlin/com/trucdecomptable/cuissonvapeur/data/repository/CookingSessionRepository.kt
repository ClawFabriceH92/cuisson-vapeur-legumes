package com.trucdecomptable.cuissonvapeur.data.repository

import com.trucdecomptable.cuissonvapeur.alarm.AlarmScheduler
import com.trucdecomptable.cuissonvapeur.data.local.dao.CookingSessionDao
import com.trucdecomptable.cuissonvapeur.data.local.entity.CookingSessionEntity
import com.trucdecomptable.cuissonvapeur.domain.model.Vegetable
import com.trucdecomptable.cuissonvapeur.domain.plan.CookingPlan
import com.trucdecomptable.cuissonvapeur.domain.plan.CookingPlanCalculator
import com.trucdecomptable.cuissonvapeur.domain.plan.CookingTimeline
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow

/**
 * Owns the *active* cooking session: starting it (EF-16/EF-17), pausing /
 * resuming / stopping it (EF-21), extending it (EF-24), and reconstructing
 * it after process death or a reboot (§12.2).
 *
 * Central rule enforced here, straight from §12.2: **every** transition
 * that changes timing — start, resume, extend, reboot — cancels *all*
 * pending alarms and reschedules them from scratch against the recomputed
 * plan. Pausing only cancels them (nothing runs while paused). There is no
 * code path that nudges an existing alarm; alarms are always fully torn down
 * and rebuilt from the current [CookingSessionEntity] + a freshly recomputed
 * [CookingPlan].
 *
 * All start/elapsed computations go through [CookingTimeline], the single
 * implementation shared with the timer UI (report §2.1/§2.2/§7.2).
 */
@Singleton
class CookingSessionRepository @Inject constructor(
    private val cookingSessionDao: CookingSessionDao,
    private val alarmScheduler: AlarmScheduler,
    private val vegetableRepository: VegetableRepository,
) {

    fun observeSession(): Flow<CookingSessionEntity?> = cookingSessionDao.observe()

    suspend fun currentSessionOnce(): CookingSessionEntity? = cookingSessionDao.getOnce()

    /**
     * Rebuilds a session's plan from its persisted ids — the **only**
     * implementation (report §1.1/§8.1). Returns `null` instead of throwing
     * when no persisted id resolves any more (e.g. a restored backup).
     */
    fun planFor(session: CookingSessionEntity): CookingPlan? {
        val ids = session.vegetableIdsCsv.split(",").filter { it.isNotBlank() }
        val vegetables = ids.mapNotNull(vegetableRepository::findById)
        if (vegetables.isEmpty()) return null
        return CookingPlanCalculator.compute(vegetables)
    }

    /** EF-16/EF-17: start a new cooking session from the confirmed cart selection. */
    suspend fun startCooking(selection: List<Vegetable>) {
        require(selection.isNotEmpty()) { "EF-09: cannot start cooking with an empty cart." }

        val plan = CookingPlanCalculator.compute(selection)
        val endEpochMillis =
            System.currentTimeMillis() + plan.totalMinutes * CookingTimeline.MILLIS_PER_MINUTE

        val session = CookingSessionEntity(
            isActive = true,
            isPaused = false,
            vegetableIdsCsv = selection.joinToString(",") { it.id },
            totalMinutes = plan.totalMinutes,
            endEpochMillis = endEpochMillis,
            remainingMillisWhenPaused = 0L,
            extendedMinutesTotal = 0,
        )
        cookingSessionDao.upsert(session)
        rescheduleAllAlarms(session, plan)
    }

    /** EF-21 "Pause": freezes the remaining duration and cancels all pending alarms. */
    suspend fun pause() {
        val session = cookingSessionDao.getOnce() ?: return
        if (!session.isActive || session.isPaused) return

        val remaining = (session.endEpochMillis - System.currentTimeMillis()).coerceAtLeast(0)
        cookingSessionDao.upsert(session.copy(isPaused = true, remainingMillisWhenPaused = remaining))
        alarmScheduler.cancelAll()
    }

    /**
     * EF-21 "Reprise" — T5: resuming recomputes a brand-new end timestamp
     * from "now + frozen remaining duration", then reschedules every
     * alarm (end + remaining per-step reminders) against that new
     * timestamp, so the resumed countdown lands on the frozen remaining
     * value to within ±1 s, exactly as T5 requires.
     */
    suspend fun resume() {
        val session = cookingSessionDao.getOnce() ?: return
        if (!session.isActive || !session.isPaused) return

        val plan = planFor(session) ?: run {
            stop()
            return
        }
        val newEndEpochMillis = System.currentTimeMillis() + session.remainingMillisWhenPaused
        val resumed = session.copy(isPaused = false, endEpochMillis = newEndEpochMillis)
        cookingSessionDao.upsert(resumed)
        rescheduleAllAlarms(resumed, plan)
    }

    /**
     * EF-24: +1 / +2 / +5 min. Whether running or paused, this always
     * recalculates and reschedules every remaining alarm so "toutes les
     * étiquettes 'Dans N min' restent cohérentes" (EF-24).
     *
     * If the alarm already rang (`endEpochMillis` in the past, report §2.4),
     * the new end is computed from *now*, so "+2 min" really gives two
     * minutes instead of less (or an immediate re-fire).
     */
    suspend fun extend(minutes: Int) {
        if (minutes <= 0) return
        val session = cookingSessionDao.getOnce() ?: return
        if (!session.isActive) return

        val extensionMillis = minutes * CookingTimeline.MILLIS_PER_MINUTE
        val updated = if (session.isPaused) {
            session.copy(
                remainingMillisWhenPaused = session.remainingMillisWhenPaused + extensionMillis,
                extendedMinutesTotal = session.extendedMinutesTotal + minutes,
            )
        } else {
            val base = maxOf(session.endEpochMillis, System.currentTimeMillis())
            session.copy(
                endEpochMillis = base + extensionMillis,
                extendedMinutesTotal = session.extendedMinutesTotal + minutes,
            )
        }
        cookingSessionDao.upsert(updated)
        if (!updated.isPaused) {
            val plan = planFor(updated) ?: run {
                stop()
                return
            }
            rescheduleAllAlarms(updated, plan)
        }
    }

    /** EF-21 "Arrêt": clears state and cancels all alarms. Also used to dismiss the end alarm. */
    suspend fun stop() {
        alarmScheduler.cancelAll()
        cookingSessionDao.clear()
    }

    /**
     * §12.2: called from [com.trucdecomptable.cuissonvapeur.alarm.BootReceiver].
     * `ELAPSED_REALTIME` resets on reboot, so every previously-scheduled
     * alarm is gone; re-derive fresh ones from the persisted absolute
     * [CookingSessionEntity.endEpochMillis] (paused sessions need no
     * alarms — they're re-armed on the next explicit "Reprendre").
     */
    suspend fun rearmAfterReboot() {
        val session = cookingSessionDao.getOnce() ?: return
        if (!session.isActive || session.isPaused) return

        if (session.endEpochMillis <= System.currentTimeMillis()) {
            // The cooking end time already passed while the phone was
            // rebooting — fire the end alarm right away instead of missing it.
            alarmScheduler.scheduleEndAlarm(System.currentTimeMillis())
            return
        }
        val plan = planFor(session) ?: run {
            stop()
            return
        }
        rescheduleAllAlarms(session, plan)
    }

    private fun rescheduleAllAlarms(session: CookingSessionEntity, plan: CookingPlan) {
        alarmScheduler.cancelAll()

        alarmScheduler.scheduleEndAlarm(session.endEpochMillis)

        // Report §2.1: the real start is end minus the *full* duration
        // (extensions included), never end minus the original plan total.
        val totalMinutes = CookingTimeline.totalMinutes(
            plan.totalMinutes,
            session.extendedMinutesTotal,
        )
        val startEpochMillis = CookingTimeline.startEpochMillis(
            session.endEpochMillis,
            totalMinutes,
        )
        val now = System.currentTimeMillis()

        plan.steps.forEachIndexed { index, step ->
            if (step.startOffsetMinutes <= 0) return@forEachIndexed // "Maintenant": no reminder needed
            val triggerEpochMillis =
                startEpochMillis + step.startOffsetMinutes * CookingTimeline.MILLIS_PER_MINUTE
            if (triggerEpochMillis <= now) return@forEachIndexed // already past, e.g. right after resume
            alarmScheduler.scheduleStepAlarm(index, step.vegetable.id, triggerEpochMillis)
        }
    }
}
