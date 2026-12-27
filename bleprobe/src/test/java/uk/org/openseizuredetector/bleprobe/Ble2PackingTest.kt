package uk.org.openseizuredetector.bleprobe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class Ble2PackingTest {

    @Test
    fun framesPerNotification_isCappedAtPineTimeSize() {
        assertEquals(3, Ble2Packing.framesPerNotification(23))
        assertEquals(3, Ble2Packing.framesPerNotification(185))
        assertEquals(3, Ble2Packing.framesPerNotification(517))
    }

    @Test
    fun framesPerNotification_neverZero() {
        assertEquals(1, Ble2Packing.framesPerNotification(5))
    }

    @Test
    fun pack_isLittleEndianInt16XyzPerFrame() {
        val frames = listOf(
            shortArrayOf(1000, -1, 0x1234),
            shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, -1000),
        )
        val expected = byteArrayOf(
            0xE8.toByte(), 0x03, 0xFF.toByte(), 0xFF.toByte(), 0x34, 0x12,
            0x00, 0x80.toByte(), 0xFF.toByte(), 0x7F, 0x18, 0xFC.toByte(),
        )
        assertArrayEquals(expected, Ble2Packing.pack(frames))
    }

    @Test
    fun phoneLoopBug_costsOneFramePerWindowAtCappedSize() {
        // 4 windows' worth of frames, sent with the probe's notification size
        val lost = framesLostPerWindow(Ble2Packing.framesPerNotification(185), windows = 4)
        assertEquals(listOf(1, 1, 1, 1), lost)
    }

    @Test
    fun phoneLoopBug_wouldCost25FramesPerWindowAtMtu185Uncapped() {
        // Documents why the cap exists: (185 - 3) / 6 = 30 frames per notification
        assertEquals(listOf(25, 25, 25, 25), framesLostPerWindow(30, windows = 4))
    }

    /**
     * Model of SdDataSourceBLE2.onCharacteristicUpdate() for ACC_FMT_3D (phone 023d815),
     * including the reuse of the loop variable `i` by the copy loop when the buffer is
     * full. Returns, for each analysed window, how many frames were received but
     * discarded since the previous window.
     */
    private fun framesLostPerWindow(framesPerPacket: Int, windows: Int): List<Int> {
        val maxRawData = 125
        var nRawData = 0
        var stored = 0
        var sent = 0
        val lost = mutableListOf<Int>()
        while (lost.size < windows) {
            val nVals = framesPerPacket * 3
            sent += framesPerPacket
            var i = 0
            while (i < nVals) {
                if (nRawData < maxRawData) {
                    if (i + 2 < nVals && i % 3 == 0) {
                        nRawData++
                        stored++
                    }
                } else {
                    // for (i = 0; i < rawData.length; i++) {...} leaves i == 125
                    i = maxRawData
                    nRawData = 0
                    lost += sent - stored
                    sent = 0
                    stored = 0
                    if (lost.size == windows) break
                }
                i++
            }
        }
        return lost
    }
}
