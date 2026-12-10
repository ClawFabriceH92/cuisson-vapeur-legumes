package com.trucdecomptable.cuissonvapeur.ui.screens.timer

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.trucdecomptable.cuissonvapeur.alarm.CookingTimerService
import com.trucdecomptable.cuissonvapeur.data.local.entity.CookingSessionEntity
import com.trucdecomptable.cuissonvapeur.data.repository.CookingSessionRepository
import com.trucdecomptable.cuissonvapeur.domain.plan.CookingStep
import com.trucdecomptable.cuissonvapeur.domain.plan.CookingStepState
import com.trucdecomptable.cuissonvapeur.domain.plan.CookingTimeline
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class TimerStep(val step: CookingStep, val state: CookingStepState)

data class TimerUiState(
    /**
     * Report §2.5: `true` until Room has actually emitted a session. Without
     * it, `stateIn`'s initial `isActive = false` made the screen navigate away
     * before the first (real) emission.
     */
    val isLoading: Boolean = true,
    val isActive: Boolean = false,
    val isPaused: Boolean = false,
    val totalSeconds: Int = 0,
    val remainingSeconds: Int = 0,
    val steps: List<TimerStep> = emptyList(),
) {
    val progressFraction: Float
        get() = if (totalSeconds <= 0) {
            0f
        } else {
            1f - (remainingSeconds.toFloat() / totalSeconds).coerceIn(0f, 1f)
        }
}

/**
 * EF-18/EF-20..EF-24: the active-timer screen's state — a countdown derived
 * every second from the session's persisted absolute end timestamp (never
 * from a locally-held "remaining seconds" counter, so it stays correct even
 * if this ViewModel is recreated mid-cook — see §12.2 and
 * [CookingSessionRepository]).
 *
 * Start/elapsed/step-state rules come from [CookingTimeline], the same
 * implementation the alarm repository uses, so "+2 min" can no longer move
 * the start instant or rewind the labels (report §2.1/§2.2/§2.3).
 */
@HiltViewModel
class TimerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cookingSessionRepository: CookingSessionRepository,
) : ViewModel() {

    private val nowMillis = MutableStateFlow(System.currentTimeMillis())

    init {
        viewModelScope.launch {
            while (true) {
                nowMillis.value = System.currentTimeMillis()
                delay(1_000)
            }
        }
    }

    val uiState: StateFlow<TimerUiState> = combine(
        cookingSessionRepository.observeSession(),
        nowMillis,
    ) { session, now -> toUiState(session, now) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TimerUiState())

    private fun toUiState(session: CookingSessionEntity?, now: Long): TimerUiState {
        if (session == null || !session.isActive) {
            return TimerUiState(isLoading = false, isActive = false)
        }

        val plan = cookingSessionRepository.planFor(session)
        if (plan == null) {
            // Persisted ids no longer resolve (restored backup): let the
            // screen leave instead of crashing the flow (report §8.1).
            return TimerUiState(isLoading = false, isActive = false)
        }

        val totalMinutes = CookingTimeline.totalMinutes(
            plan.totalMinutes,
            session.extendedMinutesTotal,
        )
        val totalSeconds = totalMinutes * CookingTimeline.SECONDS_PER_MINUTE

        val remainingMillis = if (session.isPaused) {
            session.remainingMillisWhenPaused
        } else {
            (session.endEpochMillis - now).coerceAtLeast(0)
        }
        val remainingSeconds = (remainingMillis / CookingTimeline.MILLIS_PER_SECOND).toInt()

        // The start instant is derived from end - (plan + extensions), never
        // from end - plan only: extending moves `end` and the extended total
        // by the same amount, so the elapsed time is unchanged.
        val elapsedSeconds = if (session.isPaused) {
            (totalSeconds - remainingSeconds).coerceIn(0, totalSeconds)
        } else {
            CookingTimeline.elapsedSeconds(
                startEpochMillis = CookingTimeline.startEpochMillis(
                    session.endEpochMillis,
                    totalMinutes,
                ),
                nowEpochMillis = now,
                totalSeconds = totalSeconds,
            )
        }

        val steps = plan.steps.map { step ->
            TimerStep(step, CookingTimeline.stepState(elapsedSeconds, step))
        }

        return TimerUiState(
            isLoading = false,
            isActive = true,
            isPaused = session.isPaused,
            totalSeconds = totalSeconds,
            remainingSeconds = remainingSeconds,
            steps = steps,
        )
    }

    fun onPauseResumeToggle() {
        viewModelScope.launch {
            if (uiState.value.isPaused) cookingSessionRepository.resume() else cookingSessionRepository.pause()
        }
    }

    /** EF-24: +1 / +2 / +5. */
    fun onExtend(minutes: Int) {
        viewModelScope.launch { cookingSessionRepository.extend(minutes) }
    }

    /** EF-21 "Arrêt": réinitialise tout (décompte, étapes, plan masqué). */
    fun onStop() {
        viewModelScope.launch {
            cookingSessionRepository.stop()
            CookingTimerService.stop(context)
        }
    }
}
