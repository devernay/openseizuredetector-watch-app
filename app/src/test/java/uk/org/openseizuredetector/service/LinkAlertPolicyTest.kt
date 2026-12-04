package uk.org.openseizuredetector.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uk.org.openseizuredetector.service.LinkAlertAction.FAULT_PULSE
import uk.org.openseizuredetector.service.LinkAlertAction.LINK_LOSS_PULSE
import uk.org.openseizuredetector.service.LinkAlertAction.NONE

class LinkAlertPolicyTest {

    private val t0 = 1_700_000_000_000L
    private var now = t0
    private lateinit var policy: LinkAlertPolicy

    @Before
    fun setUp() {
        now = t0
        policy = LinkAlertPolicy { now }
    }

    private fun at(offsetMs: Long) {
        now = t0 + offsetMs
    }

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

    private fun receive(state: Int = AlarmStates.OK, mutedUntil: Long = 0L) =
        policy.onAlarmState(state, mutedUntil)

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
    fun settingOffStillReportsLinkLost() {
        receive()
        at(45_000)
        val d = eval(enabled = false)
        assertTrue(d.linkLost)
        assertFalse(d.phoneConnected)
    }

    // ------------------------------------------------------------------- faults

    @Test
    fun onePulseOnEnteringFault() {
        receive(AlarmStates.OK)
        assertEquals(NONE, eval().action)
        at(5_000)
        receive(AlarmStates.FAULT)
        assertEquals(FAULT_PULSE, eval().action)
        // The phone keeps sending FAULT: no repeat.
        for (i in 2..20) {
            at(i * 5_000L)
            receive(AlarmStates.FAULT)
            assertEquals(NONE, eval().action)
        }
    }

    @Test
    fun netFaultAlsoPulsesOnce() {
        receive(AlarmStates.NETFAULT)
        assertEquals(FAULT_PULSE, eval().action)
        at(5_000)
        receive(AlarmStates.NETFAULT)
        assertEquals(NONE, eval().action)
    }

    @Test
    fun switchingBetweenFaultAndNetFaultIsNotANewEntry() {
        receive(AlarmStates.FAULT)
        assertEquals(FAULT_PULSE, eval().action)
        at(5_000)
        receive(AlarmStates.NETFAULT)
        assertEquals(NONE, eval().action)
    }

    @Test
    fun reEnteringFaultAfterRecoveryPulsesAgain() {
        receive(AlarmStates.FAULT)
        assertEquals(FAULT_PULSE, eval().action)
        at(5_000)
        receive(AlarmStates.OK)
        assertEquals(NONE, eval().action)
        at(10_000)
        receive(AlarmStates.FAULT)
        assertEquals(FAULT_PULSE, eval().action)
    }

    @Test
    fun faultPulseIsNotRepeatedAfterLinkLossAndReturn() {
        receive(AlarmStates.FAULT)
        assertEquals(FAULT_PULSE, eval().action)
        at(40_000)
        assertTrue(eval().linkLost)
        at(45_000)
        receive(AlarmStates.FAULT)
        assertEquals(NONE, eval().action)
    }

    @Test
    fun faultPulseDroppedWhenMutedAndNotDeferred() {
        receive(AlarmStates.OK, mutedUntil = t0 + 600_000)
        at(5_000)
        receive(AlarmStates.FAULT, mutedUntil = t0 + 600_000)
        assertEquals(NONE, eval().action)
        at(600_000)
        receive(AlarmStates.FAULT, mutedUntil = 0)
        assertEquals(NONE, eval().action)
    }

    @Test
    fun faultPulseNotGatedByChargingOrLinkLossSetting() {
        receive(AlarmStates.FAULT)
        assertEquals(FAULT_PULSE, policy.evaluate(true, false).action)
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
        assertEquals(t0 + 665_000, eval().mutedUntilMs)
        assertEquals(emptyList<Long>(), pulsesUntil(664_999, stepMs = 1_000))
        // Mute over and still lost: immediate pulse, then every 60 s.
        at(665_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
        assertEquals(0L, eval().mutedUntilMs)
        assertEquals(listOf(725_000L, 785_000L), pulsesUntil(800_000, stepMs = 1_000))
    }

    @Test
    fun localMuteBeforeFirstPulseSilencesIt() {
        receive()
        at(35_000)
        policy.onPauseRequested(30 * 60_000L)
        assertEquals(emptyList<Long>(), pulsesUntil(35_000 + 30 * 60_000L - 1, stepMs = 5_000))
    }

    @Test
    fun phoneZeroDoesNotCancelRunningLocalMute() {
        receive()
        at(60_000)
        policy.onPauseRequested(10 * 60_000L)
        // Link returns; the phone never heard of the mute.
        at(120_000)
        receive(AlarmStates.OK, mutedUntil = 0)
        assertEquals(t0 + 660_000, policy.mutedUntilMs())
        // Phone dies again within the local mute: still silent.
        assertEquals(emptyList<Long>(), pulsesUntil(659_999))
    }

    @Test
    fun phoneStaleMuteInThePastDoesNotCancelLocalMute() {
        receive()
        at(60_000)
        policy.onPauseRequested(10 * 60_000L)
        at(120_000)
        receive(AlarmStates.OK, mutedUntil = t0 + 50_000)
        assertEquals(t0 + 660_000, policy.mutedUntilMs())
    }

    @Test
    fun phoneRunningMuteBecomesAuthoritative() {
        receive()
        at(60_000)
        policy.onPauseRequested(10 * 60_000L)
        // The phone has applied a (shorter) mute: it wins and the local one is dropped.
        at(65_000)
        receive(AlarmStates.MUTE, mutedUntil = t0 + 300_000)
        assertEquals(t0 + 300_000, policy.mutedUntilMs())
        // Later the phone unmutes: 0 is now honoured.
        at(100_000)
        receive(AlarmStates.OK, mutedUntil = 0)
        assertEquals(0L, policy.mutedUntilMs())
    }

    @Test
    fun phoneMuteAloneSilencesLinkLossPulses() {
        receive(AlarmStates.MUTE, mutedUntil = t0 + 300_000)
        assertEquals(emptyList<Long>(), pulsesUntil(299_999))
        at(300_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun cancelPauseEndsLocalAndPhoneMute() {
        receive(AlarmStates.OK, mutedUntil = t0 + 300_000)
        policy.onPauseRequested(600_000)
        policy.onPauseCancelled()
        assertEquals(0L, policy.mutedUntilMs())
        at(60_000)
        assertEquals(LINK_LOSS_PULSE, eval().action)
    }

    @Test
    fun localMuteExpires() {
        policy.onPauseRequested(600_000)
        at(599_999)
        assertEquals(t0 + 600_000, policy.mutedUntilMs())
        at(600_000)
        assertEquals(0L, policy.mutedUntilMs())
    }

    // ---------------------------------------------------------- wake scheduling

    @Test
    fun nextEvaluationWhileConnectedIsFirstPulseTime() {
        receive()
        at(5_000)
        assertEquals(t0 + 60_000, eval().nextEvaluationAtMs)
    }

    @Test
    fun nextEvaluationAfterPulseIsNextPulse() {
        receive()
        at(61_000)
        val d = eval()
        assertEquals(LINK_LOSS_PULSE, d.action)
        assertEquals(t0 + 121_000, d.nextEvaluationAtMs)
    }

    @Test
    fun nextEvaluationWhileMutedIsMuteEnd() {
        receive()
        at(60_000)
        policy.onPauseRequested(600_000)
        assertEquals(t0 + 660_000, eval().nextEvaluationAtMs)
    }

    @Test
    fun nextEvaluationWhileChargingRechecksEveryMinute() {
        receive()
        at(70_000)
        assertEquals(t0 + 130_000, eval(charging = true).nextEvaluationAtMs)
    }

    @Test
    fun nextEvaluationIsAlwaysInTheFuture() {
        receive()
        for (offset in listOf(0L, 30_000L, 59_999L, 60_000L, 60_001L, 600_000L)) {
            at(offset)
            for (charging in listOf(false, true)) {
                for (enabled in listOf(false, true)) {
                    assertTrue(eval(charging, enabled).nextEvaluationAtMs > now)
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
            now = d.nextEvaluationAtMs
        }
        assertEquals(listOf(60_000L, 120_000L, 180_000L, 240_000L, 300_000L), pulses)
    }

    @Test
    fun clockGoingBackwardsDoesNotProduceNegativeSilence() {
        receive()
        at(-10_000)
        val d = eval()
        assertEquals(0L, d.silenceMs)
        assertTrue(d.phoneConnected)
    }
}
