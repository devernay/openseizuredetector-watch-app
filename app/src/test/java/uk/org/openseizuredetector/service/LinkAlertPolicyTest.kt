package uk.org.openseizuredetector.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uk.org.openseizuredetector.service.LinkAlertAction.FAULT_PULSE
import uk.org.openseizuredetector.service.LinkAlertAction.LINK_LOSS_PULSE
import uk.org.openseizuredetector.service.LinkAlertAction.NONE
import uk.org.openseizuredetector.service.LinkAlertPolicy.Companion.FAULT_CONFIRM_MS
import uk.org.openseizuredetector.service.LinkAlertPolicy.Companion.FAULT_PULSE_MIN_INTERVAL_MS
import uk.org.openseizuredetector.service.LinkAlertPolicy.Companion.NEVER

class LinkAlertPolicyTest {

    /** Elapsed realtime at the start of each test (about 28 h of uptime). */
    private val t0 = 100_000_000L

    /** Watch wall clock at t0; deliberately unrelated to the elapsed clock. */
    private val w0 = 1_700_000_000_000L

    private var now = t0

    /** Wall-clock steps (manual time change, NITZ/NTP) applied so far. */
    private var wallStep = 0L

    private lateinit var policy: LinkAlertPolicy

    private fun newPolicy(lastFaultPulseAt: Long = NEVER) =
        LinkAlertPolicy(elapsed = { now }, wall = { w0 + (now - t0) + wallStep }, lastFaultPulseAt)

    @Before
    fun setUp() {
        now = t0
        wallStep = 0
        policy = newPolicy()
    }

    private fun at(offsetMs: Long) {
        now = t0 + offsetMs
    }

    /** The watch's wall-clock reading at [offsetMs] (with the current step applied). */
    private fun wallAt(offsetMs: Long) = w0 + offsetMs + wallStep

    private fun eval(charging: Boolean = false, enabled: Boolean = true) =
        policy.evaluate(charging, enabled)

    /** Evaluate every [stepMs] from the current time up to [untilOffsetMs]; return pulse offsets. */
    private fun pulsesUntil(
        untilOffsetMs: Long,
        stepMs: Long = 5_000L,
        charging: Boolean = false,
        enabled: Boolean = true,
        action: LinkAlertAction = LINK_LOSS_PULSE,
    ): List<Long> {
        val pulses = mutableListOf<Long>()
        while (now - t0 <= untilOffsetMs) {
            if (eval(charging, enabled).action == action) pulses += now - t0
            now += stepMs
        }
        now -= stepMs
        return pulses
    }

    /** Receive an alarm_state; [mutedUntilWall] is the phone's raw muted_until_ms. */
    private fun receive(state: Int = AlarmStates.OK, mutedUntilWall: Long = 0L) =
        policy.onAlarmState(state, mutedUntilWall)

    /** Receive [state] then evaluate, as the service does; return the action. */
    private fun receiveAndEval(state: Int, charging: Boolean = false, mutedUntilWall: Long = 0L): LinkAlertAction {
        receive(state, mutedUntilWall)
        return eval(charging).action
    }

    /** Phone sends [stateAt] every 5 s from [fromMs] to [untilMs]; returns fault-pulse offsets. */
    private fun faultPulsesWhileReceiving(fromMs: Long, untilMs: Long, stateAt: (Long) -> Int): List<Long> {
        val pulses = mutableListOf<Long>()
        var t = fromMs
        while (t <= untilMs) {
            at(t)
            if (receiveAndEval(stateAt(t)) == FAULT_PULSE) pulses += t
            t += 5_000
        }
        return pulses
    }

    // ----------------------------------------------------------- link detection

    @Test
    fun connectedRightAfterAlarmState() {
        receive()
        val d = eval()
        assertTrue(d.phoneConnected)
        assertFalse(d.linkLost)
        assertEquals(NONE, d.action)
        assertEquals(0L, d.silenceMs)
    }

    @Test
    fun notConnectedBeforeFirstAlarmStateButNotLostYet() {
        at(10_000)
        val d = eval()
        assertFalse(d.phoneConnected)
        assertFalse(d.linkLost)
        assertEquals(10_000L, d.silenceMs)
    }

    @Test
    fun linkLostExactlyAtThirtySeconds() {
        receive()
        at(29_999)
        assertTrue(eval().phoneConnected)
        at(30_000)
        val d = eval()
        assertFalse(d.phoneConnected)
        assertTrue(d.linkLost)
        assertEquals(30_000L, d.silenceMs)
    }

    @Test
    fun keepAliveEvery20sKeepsLinkUp() {
        for (i in 0..10) {
            at(i * 20_000L)
            receive()
            at(i * 20_000L + 19_999)
            val d = eval()
            assertTrue(d.phoneConnected)
            assertEquals(NONE, d.action)
        }
    }

    // ------------------------------------------------------------- link-loss pulses

    @Test
    fun noPulseDuringGracePeriod() {
        receive()
        assertEquals(emptyList<Long>(), pulsesUntil(59_999, stepMs = 1_000))
    }

    @Test
    fun firstPulseAtSixtySecondsThenEverySixty() {
        receive()
        assertEquals(listOf(60_000L, 120_000L, 180_000L, 240_000L), pulsesUntil(270_000))
    }

    @Test
    fun firstPulseAtThirtySecondsWhenLinkLostDuringAlarmOrWarning() {
        for (state in listOf(AlarmStates.ALARM, AlarmStates.FALL, AlarmStates.MANUAL, AlarmStates.WARNING)) {
            setUp()
            receive(state)
            assertEquals(
                "state $state",
                listOf(30_000L, 90_000L, 150_000L),
                pulsesUntil(170_000, stepMs = 1_000),
            )
        }
    }

    @Test
    fun pulsesWhenPhoneNeverConnected() {
        // Measured from monitoring start: the phone app may never have started.
        assertEquals(listOf(60_000L, 120_000L), pulsesUntil(150_000))
    }

    @Test
    fun onlyOnePulsePerSlotEvenWithFrequentEvaluation() {
        receive()
        assertEquals(listOf(60_000L, 120_000L), pulsesUntil(150_000, stepMs = 100))
    }

    @Test
    fun lateEvaluationGivesOnePulseNotABurst() {
        // CPU asleep for 10 minutes: one pulse on wake-up, the next one a minute later.
        receive()
        at(600_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
        assertEquals(NONE, eval().action)
        at(659_999)
        assertEquals(NONE, eval().action)
        at(660_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun freshAlarmStateClearsLinkLossAndStopsPulses() {
        receive()
        at(60_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
        at(70_000)
        receive()
        val d = eval()
        assertTrue(d.phoneConnected)
        assertFalse(d.linkLost)
        assertEquals(0L, d.silenceMs)
        // Grace restarts from the fresh message: no pulse at 120 s, next loss pulse at 130 s.
        at(120_000)
        assertEquals(NONE, eval().action)
        assertEquals(listOf(130_000L), pulsesUntil(150_000))
    }

    @Test
    fun noPulsesWhileCharging() {
        receive()
        assertEquals(emptyList<Long>(), pulsesUntil(300_000, charging = true))
    }

    @Test
    fun pulseResumesImmediatelyOnUnplugWhileStillLost() {
        receive()
        pulsesUntil(200_000, charging = true)
        at(205_000)
        assertEquals(LINK_LOSS_PULSE, eval(charging = false).action)
        at(264_999)
        assertEquals(NONE, eval().action)
        at(265_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun noPulsesWhenSettingOff() {
        receive()
        val d = policy.evaluate(false, false)
        assertEquals(NONE, d.action)
        assertEquals(emptyList<Long>(), pulsesUntil(300_000, enabled = false))
    }

    @Test
    fun settingTurnedOnWhileLostPulsesAtOnce() {
        receive()
        pulsesUntil(200_000, enabled = false)
        at(203_000)
        assertEquals(LINK_LOSS_PULSE, eval(enabled = true).action)
        at(262_999)
        assertEquals(NONE, eval().action)
        at(263_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun settingOffStillReportsLinkLost() {
        receive()
        at(45_000)
        val d = eval(enabled = false)
        assertTrue(d.linkLost)
        assertFalse(d.phoneConnected)
    }

    // ------------------------------------------------------------------- faults

    @Test
    fun onePulseOnceFaultIsConfirmed() {
        assertEquals(NONE, receiveAndEval(AlarmStates.OK))
        // Episode starts at 5 s; confirmed by the message 15 s later; never repeated.
        assertEquals(listOf(20_000L), faultPulsesWhileReceiving(5_000, 300_000) { AlarmStates.FAULT })
    }

    @Test
    fun faultConfirmedByKeepAliveOnly() {
        // Analyses stopped: only the 20 s keep-alive carries FAULT.
        at(0)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT))
        at(20_000)
        assertEquals(FAULT_PULSE, receiveAndEval(AlarmStates.FAULT))
    }

    @Test
    fun faultNotConfirmedBeforeConfirmTime() {
        receive(AlarmStates.FAULT)
        at(FAULT_CONFIRM_MS - 1)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT))
        at(FAULT_CONFIRM_MS)
        assertEquals(FAULT_PULSE, receiveAndEval(AlarmStates.FAULT))
    }

    @Test
    fun netFaultAlsoPulsesOnce() {
        assertEquals(listOf(15_000L), faultPulsesWhileReceiving(0, 120_000) { AlarmStates.NETFAULT })
    }

    @Test
    fun switchingBetweenFaultAndNetFaultIsOneEpisode() {
        val pulses = faultPulsesWhileReceiving(0, 120_000) {
            if ((it / 5_000) % 2 == 0L) AlarmStates.FAULT else AlarmStates.NETFAULT
        }
        assertEquals(listOf(15_000L), pulses)
    }

    @Test
    fun faultFlappingEvery5sNeverPulses() {
        val pulses = faultPulsesWhileReceiving(0, 3_600_000) {
            if ((it / 5_000) % 2 == 0L) AlarmStates.FAULT else AlarmStates.OK
        }
        assertEquals(emptyList<Long>(), pulses)
    }

    @Test
    fun faultFor20sThenOkFor5sPulsesAtMostOncePerInterval() {
        val pulses = faultPulsesWhileReceiving(0, 3_600_000) {
            if (it % 25_000 < 20_000) AlarmStates.FAULT else AlarmStates.OK
        }
        assertTrue("pulses $pulses", pulses.size in 1..6)
        pulses.zipWithNext().forEach { (a, b) ->
            assertTrue("pulses $pulses", b - a >= FAULT_PULSE_MIN_INTERVAL_MS)
        }
    }

    @Test
    fun reEnteringFaultPulsesAgainOnlyAfterMinInterval() {
        at(0)
        receive(AlarmStates.FAULT)
        at(15_000)
        assertEquals(FAULT_PULSE, receiveAndEval(AlarmStates.FAULT))
        at(20_000)
        receive(AlarmStates.OK)
        // A new, confirmed episode within 10 min of the pulse is consumed silently.
        at(25_000)
        receive(AlarmStates.FAULT)
        at(40_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT))
        at(45_000)
        receive(AlarmStates.OK)
        // After the interval, a new confirmed episode pulses again.
        at(620_000)
        receive(AlarmStates.FAULT)
        at(635_000)
        assertEquals(FAULT_PULSE, receiveAndEval(AlarmStates.FAULT))
    }

    @Test
    fun faultPulseIsNotRepeatedAfterLinkLossAndReturn() {
        receive(AlarmStates.FAULT)
        at(15_000)
        assertEquals(FAULT_PULSE, receiveAndEval(AlarmStates.FAULT))
        at(50_000)
        assertTrue(eval().linkLost)
        at(55_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT))
        at(80_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT))
    }

    @Test
    fun faultContinuingAcrossLinkLossIsConfirmedOnReturn() {
        receive(AlarmStates.FAULT)
        at(200_000)
        assertEquals(FAULT_PULSE, receiveAndEval(AlarmStates.FAULT))
    }

    @Test
    fun faultAsFirstMessageAfterOutageThatClearsGivesNoPulse() {
        // The phone faults because it got no watch data during the outage, then clears.
        receive(AlarmStates.OK)
        at(120_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT))
        at(125_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.OK))
        assertEquals(emptyList<Long>(), faultPulsesWhileReceiving(130_000, 600_000) { AlarmStates.OK })
    }

    @Test
    fun faultAsFirstMessageAfterOutageThatPersistsGivesOnePulse() {
        receive(AlarmStates.OK)
        assertEquals(
            listOf(135_000L),
            faultPulsesWhileReceiving(120_000, 600_000) { AlarmStates.FAULT },
        )
    }

    @Test
    fun faultPulseDroppedWhenMutedAndNotDeferred() {
        receive(AlarmStates.OK, mutedUntilWall = wallAt(600_000))
        at(5_000)
        receive(AlarmStates.FAULT, mutedUntilWall = wallAt(600_000))
        at(20_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT, mutedUntilWall = wallAt(600_000)))
        at(600_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT))
        at(605_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT))
    }

    @Test
    fun faultPulseDroppedWhileChargingButNotGatedByLinkLossSetting() {
        receive(AlarmStates.FAULT)
        at(15_000)
        receive(AlarmStates.FAULT)
        assertEquals(NONE, policy.evaluate(true, true).action)
        // Dropped, not deferred: unplugging later does not give it.
        at(20_000)
        assertEquals(NONE, receiveAndEval(AlarmStates.FAULT, charging = false))

        setUp()
        receive(AlarmStates.FAULT)
        at(15_000)
        receive(AlarmStates.FAULT)
        assertEquals(FAULT_PULSE, policy.evaluate(false, false).action)
    }

    @Test
    fun lastFaultPulseTimeIsExposedForPersistence() {
        assertEquals(NEVER, policy.lastFaultPulseAtElapsed)
        receive(AlarmStates.FAULT)
        at(15_000)
        assertEquals(FAULT_PULSE, receiveAndEval(AlarmStates.FAULT))
        assertEquals(t0 + 15_000, policy.lastFaultPulseAtElapsed)
    }

    @Test
    fun restartShortlyAfterFaultPulseDoesNotPulseAgain() {
        // The process restarted 1 min after a pulse; the phone is still in FAULT.
        policy = newPolicy(lastFaultPulseAt = t0 - 60_000)
        assertEquals(emptyList<Long>(), faultPulsesWhileReceiving(0, 500_000) { AlarmStates.FAULT })
        // Another restart once the interval is over: the continuing fault pulses once.
        at(540_000)
        policy = newPolicy(lastFaultPulseAt = t0 - 60_000)
        assertEquals(listOf(555_000L), faultPulsesWhileReceiving(540_000, 700_000) { AlarmStates.FAULT })
    }

    @Test
    fun restoredLastFaultPulseAtRules() {
        val nowElapsed = 1_000_000L
        assertEquals(NEVER, restoredLastFaultPulseAt(null, 7, 7, nowElapsed))
        // Later than now: from an earlier boot, whatever the boot count says
        assertEquals(NEVER, restoredLastFaultPulseAt(nowElapsed + 1, 7, 7, nowElapsed))
        assertEquals(NEVER, restoredLastFaultPulseAt(nowElapsed + 1, null, null, nowElapsed))
        // Boot count changed: earlier boot, even though uptime is past the stored value
        assertEquals(NEVER, restoredLastFaultPulseAt(500_000, 7, 8, nowElapsed))
        // Same boot
        assertEquals(500_000L, restoredLastFaultPulseAt(500_000, 7, 7, nowElapsed))
        // BOOT_COUNT unreadable now or when stored: only the elapsed test applies
        assertEquals(500_000L, restoredLastFaultPulseAt(500_000, null, 8, nowElapsed))
        assertEquals(500_000L, restoredLastFaultPulseAt(500_000, 7, null, nowElapsed))
    }

    @Test
    fun alarmAndWarningNeverProducePulses() {
        receive(AlarmStates.ALARM)
        assertEquals(NONE, eval().action)
        at(5_000)
        receive(AlarmStates.WARNING)
        assertEquals(NONE, eval().action)
    }

    // --------------------------------------------------------------------- mute

    @Test
    fun localMuteDuringLinkLossSilencesPulsesForItsDuration() {
        receive()
        at(60_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
        at(65_000)
        policy.onPauseRequested(10 * 60_000L)
        assertEquals(t0 + 665_000, eval().mutedUntilElapsedMs)
        assertEquals(emptyList<Long>(), pulsesUntil(664_999, stepMs = 1_000))
        // Mute over and still lost: immediate pulse, then every 60 s.
        at(665_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
        assertEquals(0L, eval().mutedUntilElapsedMs)
        assertEquals(listOf(725_000L, 785_000L), pulsesUntil(800_000, stepMs = 1_000))
    }

    @Test
    fun localMuteBeforeFirstPulseSilencesIt() {
        receive()
        at(35_000)
        policy.onPauseRequested(30 * 60_000L)
        assertEquals(emptyList<Long>(), pulsesUntil(35_000 + 30 * 60_000L - 1, stepMs = 5_000))
        at(35_000 + 30 * 60_000L)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun muteEndingExactlyAtPulseTimeGivesThePulseThen() {
        receive()
        at(10_000)
        policy.onPauseRequested(50_000) // ends at 60 s, when the first pulse is due
        at(59_999)
        assertEquals(NONE, eval().action)
        at(60_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun linkReturningDuringLocalMuteKeepsMuteThenTimesPulsesFromLastMessage() {
        receive()
        at(60_000)
        policy.onPauseRequested(10 * 60_000L)
        // Link back (old phone app: muted_until_ms always 0), then lost again at 300 s.
        at(120_000)
        receive()
        at(300_000)
        receive()
        assertEquals(t0 + 660_000, eval().mutedUntilElapsedMs)
        assertEquals(emptyList<Long>(), pulsesUntil(659_999, stepMs = 1_000))
        // Mute over: the pulse held back since 360 s is due at once, then every 60 s.
        at(660_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
        assertEquals(listOf(720_000L), pulsesUntil(730_000, stepMs = 1_000))
    }

    @Test
    fun phoneZeroDoesNotCancelRunningLocalMute() {
        receive()
        at(60_000)
        policy.onPauseRequested(10 * 60_000L)
        // Link returns; the phone never heard of the mute.
        at(120_000)
        receive(AlarmStates.OK, mutedUntilWall = 0)
        assertEquals(t0 + 660_000, policy.mutedUntilElapsed())
        // Phone dies again within the local mute: still silent.
        assertEquals(emptyList<Long>(), pulsesUntil(659_999))
    }

    @Test
    fun phoneStaleMuteInThePastDoesNotCancelLocalMute() {
        receive()
        at(60_000)
        policy.onPauseRequested(10 * 60_000L)
        at(120_000)
        receive(AlarmStates.OK, mutedUntilWall = wallAt(50_000))
        assertEquals(t0 + 660_000, policy.mutedUntilElapsed())
    }

    @Test
    fun phoneRunningMuteBecomesAuthoritative() {
        receive()
        at(60_000)
        policy.onPauseRequested(10 * 60_000L)
        // The phone has applied a (shorter) mute: it wins and the local one is dropped.
        at(65_000)
        receive(AlarmStates.MUTE, mutedUntilWall = wallAt(300_000))
        assertEquals(t0 + 300_000, policy.mutedUntilElapsed())
        // Later the phone unmutes: 0 is now honoured.
        at(100_000)
        receive(AlarmStates.OK, mutedUntilWall = 0)
        assertEquals(0L, policy.mutedUntilElapsed())
    }

    @Test
    fun unchangedShorterPhoneMuteDoesNotCutLocalMute() {
        // An earlier carer mute with 1 min left; the user asks the watch for 30 min.
        receive(AlarmStates.MUTE, mutedUntilWall = wallAt(60_000))
        policy.onPauseRequested(30 * 60_000L)
        // The phone has not acted yet (or cannot): it repeats the old value.
        at(5_000)
        receive(AlarmStates.MUTE, mutedUntilWall = wallAt(60_000))
        assertEquals(t0 + 30 * 60_000L, policy.mutedUntilElapsed())
        assertTrue(policy.muteIsWatchOnly())
    }

    @Test
    fun changedPhoneMuteAfterRequestTakesOverEvenIfShorter() {
        receive(AlarmStates.MUTE, mutedUntilWall = wallAt(60_000))
        policy.onPauseRequested(30 * 60_000L)
        // The carer sets a new 2 min mute on the phone: it is authoritative.
        at(5_000)
        receive(AlarmStates.MUTE, mutedUntilWall = wallAt(125_000))
        assertEquals(t0 + 125_000, policy.mutedUntilElapsed())
        assertFalse(policy.muteIsWatchOnly())
        at(10_000)
        receive(AlarmStates.OK, mutedUntilWall = 0)
        assertEquals(0L, policy.mutedUntilElapsed())
    }

    @Test
    fun muteIsWatchOnlyUntilThePhoneConfirms() {
        receive()
        assertFalse(eval().muteIsWatchOnly)
        policy.onPauseRequested(10 * 60_000L)
        assertTrue(eval().muteIsWatchOnly)
        at(5_000)
        receive(AlarmStates.MUTE, mutedUntilWall = wallAt(605_000))
        val d = eval()
        assertEquals(t0 + 605_000, d.mutedUntilElapsedMs)
        assertFalse(d.muteIsWatchOnly)
    }

    @Test
    fun phoneMuteAloneSilencesLinkLossPulses() {
        receive(AlarmStates.MUTE, mutedUntilWall = wallAt(300_000))
        assertEquals(emptyList<Long>(), pulsesUntil(299_999))
        at(300_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun cancelPauseEndsLocalAndPhoneMute() {
        receive(AlarmStates.OK, mutedUntilWall = wallAt(300_000))
        policy.onPauseRequested(600_000)
        policy.onPauseCancelled()
        assertEquals(0L, policy.mutedUntilElapsed())
        at(60_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun localMuteExpires() {
        policy.onPauseRequested(600_000)
        at(599_999)
        assertEquals(t0 + 600_000, policy.mutedUntilElapsed())
        at(600_000)
        assertEquals(0L, policy.mutedUntilElapsed())
        assertFalse(policy.muteIsWatchOnly())
    }

    // ------------------------------------------------------------------- clocks

    @Test
    fun wallClockStepBackDuringOutageKeepsLinkLostAndPulsing() {
        receive()
        at(45_000)
        wallStep = -3_600_000
        val d = eval()
        assertTrue(d.linkLost)
        assertFalse(d.phoneConnected)
        assertEquals(45_000L, d.silenceMs)
        assertEquals(listOf(60_000L, 120_000L, 180_000L), pulsesUntil(200_000))
    }

    @Test
    fun wallClockStepForwardWhileConnectedChangesNothing() {
        receive()
        at(5_000)
        wallStep = 3_600_000
        val d = eval()
        assertTrue(d.phoneConnected)
        assertFalse(d.linkLost)
        assertEquals(NONE, d.action)
        assertEquals(t0 + 60_000, d.nextEvaluationAtElapsedMs)
    }

    @Test
    fun wallClockStepDuringLocalMuteLeavesItUnchanged() {
        policy.onPauseRequested(600_000)
        for (step in listOf(-3_600_000L, 3_600_000L)) {
            wallStep = step
            at(300_000)
            assertEquals(t0 + 600_000, policy.mutedUntilElapsed())
        }
    }

    @Test
    fun phoneMuteIsConvertedOnceOnReceiptAndIgnoresLaterWallSteps() {
        receive(AlarmStates.MUTE, mutedUntilWall = wallAt(300_000))
        assertEquals(t0 + 300_000, policy.mutedUntilElapsed())
        wallStep = -3_600_000
        at(100_000)
        assertEquals(t0 + 300_000, policy.mutedUntilElapsed())
        wallStep = 3_600_000
        assertEquals(t0 + 300_000, policy.mutedUntilElapsed())
    }

    @Test
    fun elapsedClockGoingBackwardsCountsAsLinkLost() {
        // Cannot happen with elapsedRealtime; if it ever did, fail safe (as before this PR).
        receive()
        at(-10_000)
        val d = eval()
        assertEquals(0L, d.silenceMs)
        assertTrue(d.linkLost)
        assertFalse(d.phoneConnected)
    }

    // ---------------------------------------------------------- wake scheduling

    @Test
    fun nextEvaluationWhileConnectedIsFirstPulseTime() {
        receive()
        at(5_000)
        assertEquals(t0 + 60_000, eval().nextEvaluationAtElapsedMs)
    }

    @Test
    fun nextEvaluationAfterPulseIsNextPulse() {
        receive()
        at(61_000)
        val d = eval()
        assertEquals(LINK_LOSS_PULSE, d.action)
        assertEquals(t0 + 121_000, d.nextEvaluationAtElapsedMs)
    }

    @Test
    fun nextEvaluationWhileMutedIsMuteEnd() {
        receive()
        at(60_000)
        policy.onPauseRequested(600_000)
        assertEquals(t0 + 660_000, eval().nextEvaluationAtElapsedMs)
    }

    @Test
    fun nextEvaluationWhileChargingRechecksEveryMinute() {
        receive()
        at(70_000)
        assertEquals(t0 + 130_000, eval(charging = true).nextEvaluationAtElapsedMs)
    }

    @Test
    fun nextEvaluationIsAlwaysInTheFuture() {
        receive()
        for (offset in listOf(0L, 30_000L, 59_999L, 60_000L, 60_001L, 600_000L)) {
            at(offset)
            for (charging in listOf(false, true)) {
                for (enabled in listOf(false, true)) {
                    assertTrue(eval(charging, enabled).nextEvaluationAtElapsedMs > now)
                }
            }
        }
    }

    @Test
    fun followingNextEvaluationAloneCatchesEveryPulse() {
        // Simulates a CPU that only wakes for the scheduled alarm.
        receive()
        val pulses = mutableListOf<Long>()
        repeat(6) {
            val d = eval()
            if (d.action == LINK_LOSS_PULSE) pulses += now - t0
            now = d.nextEvaluationAtElapsedMs
        }
        assertEquals(listOf(60_000L, 120_000L, 180_000L, 240_000L, 300_000L), pulses)
    }

    @Test
    fun linkCheckTriggerRules() {
        val min = 1_000L
        // Nothing pending: arm at the next evaluation.
        assertEquals(60_000L, linkCheckTriggerAt(0, 60_000, 5_000, min))
        // Already pending at that time: leave it.
        assertNull(linkCheckTriggerAt(60_000, 60_000, 10_000, min))
        // Next evaluation moved (later or earlier): move the alarm.
        assertEquals(65_000L, linkCheckTriggerAt(60_000, 65_000, 10_000, min))
        assertEquals(40_000L, linkCheckTriggerAt(60_000, 40_000, 10_000, min))
        // Never sooner than the minimum delay.
        assertEquals(11_000L, linkCheckTriggerAt(0, 10_500, 10_000, min))
    }

    @Test
    fun rearmedAlarmNeverFiresWhileConnectedAndFiresAtFirstPulse() {
        // Service wiring: messages every 5 s for 10 min, alarm re-armed after each
        // evaluation; the alarm fires only if its trigger time passes before a message.
        var scheduled = 0L
        var t = 0L
        while (t <= 600_000) {
            at(t)
            receive()
            val d = eval()
            linkCheckTriggerAt(scheduled, d.nextEvaluationAtElapsedMs, now, 1_000)?.let { scheduled = it }
            assertTrue(scheduled > now + 4_999) // would not fire before the next message
            t += 5_000
        }
        // Link lost after the message at 600 s: the pending alarm is exactly the first pulse.
        assertEquals(t0 + 660_000, scheduled)
        now = scheduled
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }
}
