package uk.org.openseizuredetector.service

/** What the watch should do right now about the phone link and phone faults. */
enum class LinkAlertAction {
    NONE,

    /** One short pulse: no /osd/alarm_state for a while, the phone may be dead. */
    LINK_LOSS_PULSE,

    /** One short pulse: the phone has reported FAULT or NETFAULT for a while. */
    FAULT_PULSE,
}

/** All times are SystemClock.elapsedRealtime() ms (see [LinkAlertPolicy]). */
data class LinkAlertDecision(
    val action: LinkAlertAction,
    /** A fresh /osd/alarm_state was received less than [LinkAlertPolicy.LINK_TIMEOUT_MS] ago. */
    val phoneConnected: Boolean,
    /** The link is considered lost: nothing heard for at least [LinkAlertPolicy.LINK_TIMEOUT_MS]. */
    val linkLost: Boolean,
    /** Time since the last /osd/alarm_state (or since monitoring started, if none yet). */
    val silenceMs: Long,
    /** End of the effective mute (phone or local), or 0 when not muted. Elapsed ms. */
    val mutedUntilElapsedMs: Long,
    /** The effective mute is the watch's own, not (yet) confirmed by the phone. */
    val muteIsWatchOnly: Boolean,
    /**
     * Latest elapsed time at which [LinkAlertPolicy.evaluate] must be called again so
     * that no pulse is missed while the CPU is asleep. Always later than the evaluation time.
     */
    val nextEvaluationAtElapsedMs: Long,
)

/**
 * Pure decision logic for phone-link-loss and phone-FAULT alerting. No Android
 * dependencies, so it is unit-tested on the JVM; both clocks are injected.
 *
 * Clocks:
 *  - [elapsed] (SystemClock.elapsedRealtime in the app) is monotonic and counts deep sleep.
 *    Every timestamp kept here, and every time in [LinkAlertDecision], is an elapsed time,
 *    so a wall-clock step (manual change, NITZ/NTP correction) changes nothing.
 *  - [wall] (System.currentTimeMillis) is read only in [onAlarmState], to convert the
 *    phone's muted_until_ms (a wall time on another device) into an elapsed deadline,
 *    once, on receipt. Phone/watch clock skew at that moment is unavoidable.
 *
 * Link timings (all measured from the last /osd/alarm_state, which the phone sends after
 * every ~5 s analysis and from a 20 s keep-alive):
 *  - [LINK_TIMEOUT_MS] (30 s): link lost. Stale ALARM/WARNING alerts are suppressed and
 *    the UI shows "NO PHONE".
 *  - first link-loss pulse at [LINK_LOSS_FIRST_PULSE_MS] (60 s), or already at
 *    [LINK_TIMEOUT_MS] (30 s) if the last state was an alarm or warning (the watch has just
 *    gone quiet mid-alarm, which must not read as "all clear"); then one every
 *    [LINK_LOSS_REPEAT_MS] (60 s) while the link stays lost.
 *  A pulse that falls due while muted, charging or with the setting off is held back,
 *  and given once as soon as none of these applies any more (then the 60 s cadence resumes).
 *
 * FAULT/NETFAULT rule:
 *  - An episode starts at the first FAULT/NETFAULT message after a non-fault state.
 *    FAULT<->NETFAULT switches and a link loss do not split it; any other state ends it.
 *  - It is confirmed by a later FAULT/NETFAULT message at least [FAULT_CONFIRM_MS] after
 *    the start, with no non-fault message in between. A fault that flaps faster never
 *    confirms, and neither does the FAULT the phone reports on the first message after an
 *    outage (it faults because it got no watch data) when it clears on the next analysis.
 *  - A confirmed episode gives one pulse if no fault pulse was given in the last
 *    [FAULT_PULSE_MIN_INTERVAL_MS] and the watch is neither muted nor charging. Otherwise
 *    the episode is consumed without a pulse (dropped, not deferred). Never repeated within
 *    an episode: the phone is the fault alerter and repeats its own alert. The link-loss
 *    setting does not gate it.
 *  - The time of the last fault pulse is passed in at construction, so the service can
 *    persist it across restarts and a crash loop cannot repeat the pulse.
 *
 * Mute rule. The watch keeps two mute deadlines:
 *  - phoneMutedUntil: the phone's muted_until_ms, converted on every /osd/alarm_state.
 *  - localMutedUntil: set by [onPauseRequested] (the watch's "Mute 10m/30m"), because the
 *    phone may not receive or confirm the request (the link may be lost, or about to be).
 *  The effective mute is the later of the two, and applies to all watch alerts.
 *  The phone becomes authoritative, and the local deadline is dropped, when the phone reports
 *  a mute that is still running AND whose raw muted_until_ms differs from the value it had
 *  when the watch mute was requested: the phone has then acted since the request (this
 *  includes a carer deliberately setting a shorter mute). A phone value of 0, in the past,
 *  or unchanged does NOT cancel a running local mute: it only means the phone never heard of
 *  it (phone app without mute support, or the request was sent during the outage). A local
 *  mute ends when it expires, or when the user cancels it on the watch ([onPauseCancelled]).
 */
class LinkAlertPolicy(
    private val elapsed: () -> Long,
    private val wall: () -> Long,
    lastFaultPulseAtElapsed: Long = NEVER,
) {

    private val monitoringStartedAt = elapsed()

    private var heardFromPhone = false
    private var lastAlarmStateAt = 0L
    private var phoneState = AlarmStates.UNKNOWN

    private var phoneMutedUntil = 0L
    private var rawPhoneMutedUntil = 0L
    private var rawPhoneMuteAtRequest = 0L
    private var localMutedUntil = 0L

    private var faultSince = 0L
    private var faultEpisodeConsumed = false
    private var faultPulsePending = false

    /** Elapsed time of the last fault pulse given, [NEVER] if none. Persisted by the service. */
    var lastFaultPulseAtElapsed: Long = lastFaultPulseAtElapsed
        private set

    private var nextLinkLossPulseAt = monitoringStartedAt + LINK_LOSS_FIRST_PULSE_MS

    /**
     * Record a fresh /osd/alarm_state. This alone ends any link loss.
     * [rawPhoneMutedUntilWallMs] is the phone's muted_until_ms as received (wall clock, 0 = none).
     */
    fun onAlarmState(state: Int, rawPhoneMutedUntilWallMs: Long) {
        val now = elapsed()
        val wallNow = wall()
        val wasFault = isFault(phoneState)
        heardFromPhone = true
        lastAlarmStateAt = now
        phoneState = state
        val alerting = state in AlarmStates.ALARMING || state == AlarmStates.WARNING
        nextLinkLossPulseAt = now + if (alerting) LINK_TIMEOUT_MS else LINK_LOSS_FIRST_PULSE_MS

        val phoneMuteRunning = rawPhoneMutedUntilWallMs > wallNow
        phoneMutedUntil = if (phoneMuteRunning) now + (rawPhoneMutedUntilWallMs - wallNow) else 0L
        if (phoneMuteRunning && rawPhoneMutedUntilWallMs != rawPhoneMuteAtRequest) {
            localMutedUntil = 0
        }
        rawPhoneMutedUntil = rawPhoneMutedUntilWallMs

        when {
            !isFault(state) -> {
                faultSince = 0
                faultEpisodeConsumed = false
                faultPulsePending = false
            }

            !wasFault -> {
                faultSince = now
                faultEpisodeConsumed = false
            }

            !faultEpisodeConsumed && now - faultSince >= FAULT_CONFIRM_MS -> {
                faultEpisodeConsumed = true
                faultPulsePending = true
            }
        }
    }

    /** The user asked to mute alarms for [durationMs]. */
    fun onPauseRequested(durationMs: Long) {
        localMutedUntil = elapsed() + durationMs
        rawPhoneMuteAtRequest = rawPhoneMutedUntil
    }

    /**
     * The user cancelled the mute on the watch. The phone's last value is dropped too: the
     * watch sends "unmute", and the phone's next /osd/alarm_state re-asserts its mute if it
     * did not act on it.
     */
    fun onPauseCancelled() {
        localMutedUntil = 0
        phoneMutedUntil = 0
    }

    /** End of the effective mute in elapsed ms, or 0 when not muted. */
    fun mutedUntilElapsed(): Long {
        val until = maxOf(phoneMutedUntil, localMutedUntil)
        return if (until > elapsed()) until else 0L
    }

    /** The effective mute is the local one, which the phone has not confirmed. */
    fun muteIsWatchOnly(): Boolean =
        localMutedUntil > elapsed() && localMutedUntil >= phoneMutedUntil

    fun evaluate(charging: Boolean, vibrateOnLinkLoss: Boolean): LinkAlertDecision {
        val now = elapsed()
        val reference = if (heardFromPhone) lastAlarmStateAt else monitoringStartedAt
        val rawSilence = now - reference
        // The elapsed clock is monotonic; should it ever go back, fail safe: count as lost.
        val linkLost = rawSilence < 0 || rawSilence >= LINK_TIMEOUT_MS
        val silenceMs = rawSilence.coerceAtLeast(0)
        val phoneConnected = heardFromPhone && !linkLost
        val mutedUntil = mutedUntilElapsed()
        val muted = mutedUntil > 0

        var action = LinkAlertAction.NONE
        if (faultPulsePending) {
            faultPulsePending = false
            val rateLimited = now - lastFaultPulseAtElapsed < FAULT_PULSE_MIN_INTERVAL_MS
            if (!linkLost && isFault(phoneState) && !muted && !charging && !rateLimited) {
                action = LinkAlertAction.FAULT_PULSE
                lastFaultPulseAtElapsed = now
            }
        }

        var nextEvaluation = nextLinkLossPulseAt
        if (linkLost && now >= nextLinkLossPulseAt) {
            when {
                muted -> nextEvaluation = mutedUntil
                charging || !vibrateOnLinkLoss -> nextEvaluation = now + LINK_LOSS_REPEAT_MS
                action == LinkAlertAction.NONE -> {
                    action = LinkAlertAction.LINK_LOSS_PULSE
                    nextLinkLossPulseAt = now + LINK_LOSS_REPEAT_MS
                    nextEvaluation = nextLinkLossPulseAt
                }
            }
        }
        if (nextEvaluation <= now) nextEvaluation = now + MIN_EVALUATION_INTERVAL_MS

        return LinkAlertDecision(
            action = action,
            phoneConnected = phoneConnected,
            linkLost = linkLost,
            silenceMs = silenceMs,
            mutedUntilElapsedMs = mutedUntil,
            muteIsWatchOnly = muted && muteIsWatchOnly(),
            nextEvaluationAtElapsedMs = nextEvaluation,
        )
    }

    private fun isFault(state: Int) = state == AlarmStates.FAULT || state == AlarmStates.NETFAULT

    companion object {
        const val LINK_TIMEOUT_MS = 30_000L
        const val LINK_LOSS_FIRST_PULSE_MS = LINK_TIMEOUT_MS + 30_000L
        const val LINK_LOSS_REPEAT_MS = 60_000L
        const val PULSE_DURATION_MS = 200L

        /**
         * A fault must still be reported this long after it started: 3 phone analyses, and
         * shorter than the phone's own 30 s fault timer. Maintainer tuning value (10-20 s).
         */
        const val FAULT_CONFIRM_MS = 15_000L

        /**
         * At most one fault pulse per this period. Matches the phone's default "cancel
         * audible" period. Maintainer tuning value.
         */
        const val FAULT_PULSE_MIN_INTERVAL_MS = 600_000L

        /** "No fault pulse yet": far enough in the past for any interval check. */
        const val NEVER = Long.MIN_VALUE / 2

        private const val MIN_EVALUATION_INTERVAL_MS = 1_000L
    }
}

/**
 * Trigger time for the link-check wake-up alarm, or null to leave the pending one alone.
 * The alarm follows [nextEvaluationAtElapsed] whenever that changes: while the phone is
 * connected every message pushes it back, so it never fires, and when the link drops it
 * fires exactly when the first pulse is due. [scheduledAtElapsed] is the trigger time of the
 * pending alarm, 0 if none. The trigger is at least [minDelayMs] after [nowElapsed].
 */
fun linkCheckTriggerAt(
    scheduledAtElapsed: Long,
    nextEvaluationAtElapsed: Long,
    nowElapsed: Long,
    minDelayMs: Long,
): Long? {
    val trigger = maxOf(nextEvaluationAtElapsed, nowElapsed + minDelayMs)
    return if (trigger == scheduledAtElapsed) null else trigger
}

/**
 * The persisted elapsed time of the last fault pulse, if it is still meaningful after a
 * restart. Elapsed time restarts at boot, so a value from an earlier boot is discarded
 * ([LinkAlertPolicy.NEVER]):
 *  - a stored time later than now is always from an earlier boot;
 *  - when both boot counts (Settings.Global.BOOT_COUNT) are known, they must match.
 * Without a boot count only the first test applies. It misses a reboot after which uptime
 * already exceeds the stored value, which at worst suppresses one fault pulse for up to
 * [LinkAlertPolicy.FAULT_PULSE_MIN_INTERVAL_MS].
 */
fun restoredLastFaultPulseAt(
    storedAtElapsed: Long?,
    storedBootCount: Int?,
    currentBootCount: Int?,
    nowElapsed: Long,
): Long {
    if (storedAtElapsed == null || storedAtElapsed > nowElapsed) return LinkAlertPolicy.NEVER
    if (storedBootCount != null && currentBootCount != null && storedBootCount != currentBootCount) {
        return LinkAlertPolicy.NEVER
    }
    return storedAtElapsed
}
