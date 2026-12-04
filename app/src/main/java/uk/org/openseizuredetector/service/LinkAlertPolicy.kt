package uk.org.openseizuredetector.service

/** What the watch should do right now about the phone link and phone faults. */
enum class LinkAlertAction {
    NONE,

    /** One short pulse: no /osd/alarm_state for a while, the phone may be dead. */
    LINK_LOSS_PULSE,

    /** One short pulse: the phone has just entered FAULT or NETFAULT. */
    FAULT_PULSE,
}

data class LinkAlertDecision(
    val action: LinkAlertAction,
    /** A fresh /osd/alarm_state was received less than [LinkAlertPolicy.LINK_TIMEOUT_MS] ago. */
    val phoneConnected: Boolean,
    /** The link is considered lost: nothing heard for at least [LinkAlertPolicy.LINK_TIMEOUT_MS]. */
    val linkLost: Boolean,
    /** Time since the last /osd/alarm_state (or since monitoring started, if none yet). */
    val silenceMs: Long,
    /** End of the effective mute (phone or local), or 0 when not muted. Wall-clock ms. */
    val mutedUntilMs: Long,
    /**
     * Latest wall-clock time at which [LinkAlertPolicy.evaluate] must be called again so
     * that no pulse is missed while the CPU is asleep. Always later than the evaluation time.
     */
    val nextEvaluationAtMs: Long,
)

/**
 * Pure decision logic for phone-link-loss and phone-FAULT alerting. No Android
 * dependencies, so it is unit-tested on the JVM; the clock is injected.
 *
 * Timings (all measured from the last /osd/alarm_state, which the phone sends after every
 * ~5 s analysis and from a 20 s keep-alive):
 *  - [LINK_TIMEOUT_MS] (30 s): link lost. Stale ALARM/WARNING alerts are suppressed and
 *    the UI shows "NO PHONE".
 *  - [LINK_LOSS_FIRST_PULSE_MS] (60 s): first link-loss pulse, then one every
 *    [LINK_LOSS_REPEAT_MS] (60 s) while the link stays lost.
 *  A pulse that falls due while muted, charging or with the setting off is held back,
 *  and given once as soon as none of these applies any more (then the 60 s cadence resumes).
 *
 * FAULT/NETFAULT: one pulse on entry into either state (from any other state), never
 * repeated: the phone is the fault alerter and repeats its own alert. If the watch is
 * muted on entry, that pulse is dropped, not deferred.
 *
 * Mute rule. The watch keeps two mute deadlines:
 *  - phoneMutedUntil: the phone's muted_until_ms, copied from every /osd/alarm_state.
 *  - localMutedUntil: set by [onPauseRequested] (the watch's "Mute 10m/30m"), because the
 *    phone may not receive or confirm the request (the link may be lost, or about to be).
 *  The effective mute is the later of the two, and applies to all watch alerts.
 *  The phone becomes authoritative, and the local deadline is dropped, as soon as the phone
 *  reports a mute that is still running (muted_until_ms > now): the phone has then
 *  applied a mute itself. A phone value of 0 (or in the past) does NOT cancel a running
 *  local mute, since it just means the phone never heard of it. A local mute ends when it
 *  expires, or when the user cancels it on the watch ([onPauseCancelled]).
 */
class LinkAlertPolicy(private val clock: () -> Long) {

    private val monitoringStartedAtMs = clock()

    private var lastAlarmStateAtMs = 0L
    private var phoneState = AlarmStates.UNKNOWN
    private var phoneMutedUntilMs = 0L
    private var localMutedUntilMs = 0L
    private var faultPulsePending = false
    private var nextLinkLossPulseAtMs = monitoringStartedAtMs + LINK_LOSS_FIRST_PULSE_MS

    /** Record a fresh /osd/alarm_state. This alone ends any link loss. */
    fun onAlarmState(state: Int, phoneMutedUntilMs: Long) {
        val now = clock()
        val wasFault = isFault(phoneState)
        lastAlarmStateAtMs = now
        phoneState = state
        nextLinkLossPulseAtMs = now + LINK_LOSS_FIRST_PULSE_MS
        this.phoneMutedUntilMs = phoneMutedUntilMs
        if (phoneMutedUntilMs > now) localMutedUntilMs = 0
        if (isFault(state) && !wasFault) {
            faultPulsePending = true
        } else if (!isFault(state)) {
            faultPulsePending = false
        }
    }

    /** The user asked to mute alarms for [durationMs]. */
    fun onPauseRequested(durationMs: Long) {
        localMutedUntilMs = clock() + durationMs
    }

    /**
     * The user cancelled the mute on the watch. The phone's last value is dropped too: the
     * watch sends "unmute", and the phone's next /osd/alarm_state re-asserts its mute if it
     * did not act on it.
     */
    fun onPauseCancelled() {
        localMutedUntilMs = 0
        phoneMutedUntilMs = 0
    }

    fun mutedUntilMs(): Long {
        val until = maxOf(phoneMutedUntilMs, localMutedUntilMs)
        return if (until > clock()) until else 0L
    }

    fun evaluate(charging: Boolean, vibrateOnLinkLoss: Boolean): LinkAlertDecision {
        val now = clock()
        val reference = if (lastAlarmStateAtMs > 0) lastAlarmStateAtMs else monitoringStartedAtMs
        val silenceMs = (now - reference).coerceAtLeast(0)
        val linkLost = silenceMs >= LINK_TIMEOUT_MS
        val phoneConnected = lastAlarmStateAtMs > 0 && !linkLost
        val mutedUntil = mutedUntilMs()
        val muted = mutedUntil > 0

        var action = LinkAlertAction.NONE
        if (faultPulsePending) {
            faultPulsePending = false
            if (!linkLost && isFault(phoneState) && !muted) action = LinkAlertAction.FAULT_PULSE
        }

        var nextEvaluation = nextLinkLossPulseAtMs
        if (linkLost && now >= nextLinkLossPulseAtMs) {
            when {
                muted -> nextEvaluation = mutedUntil
                charging || !vibrateOnLinkLoss -> nextEvaluation = now + LINK_LOSS_REPEAT_MS
                action == LinkAlertAction.NONE -> {
                    action = LinkAlertAction.LINK_LOSS_PULSE
                    nextLinkLossPulseAtMs = now + LINK_LOSS_REPEAT_MS
                    nextEvaluation = nextLinkLossPulseAtMs
                }
            }
        }
        if (nextEvaluation <= now) nextEvaluation = now + MIN_EVALUATION_INTERVAL_MS

        return LinkAlertDecision(
            action = action,
            phoneConnected = phoneConnected,
            linkLost = linkLost,
            silenceMs = silenceMs,
            mutedUntilMs = mutedUntil,
            nextEvaluationAtMs = nextEvaluation,
        )
    }

    private fun isFault(state: Int) = state == AlarmStates.FAULT || state == AlarmStates.NETFAULT

    companion object {
        const val LINK_TIMEOUT_MS = 30_000L
        const val LINK_LOSS_FIRST_PULSE_MS = LINK_TIMEOUT_MS + 30_000L
        const val LINK_LOSS_REPEAT_MS = 60_000L
        const val PULSE_DURATION_MS = 200L
        private const val MIN_EVALUATION_INTERVAL_MS = 1_000L
    }
}
