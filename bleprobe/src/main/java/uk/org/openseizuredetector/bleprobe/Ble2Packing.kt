package uk.org.openseizuredetector.bleprobe

/**
 * Packing of BLE2 acceleration notifications (ACC_FMT 3: int16 little-endian x,y,z in
 * milli-g, 6 bytes per frame). Kept free of Android types so it can be unit-tested.
 */
internal object Ble2Packing {

    const val BYTES_PER_FRAME = 6

    /**
     * Frames per notification are capped at what a PineTime sends (3 frames, 18 bytes,
     * at the default 23-byte MTU) and do not grow with the MTU.
     *
     * The phone's SdDataSourceBLE2 (Android_Pebble_SD 023d815, ~line 1267/1303) reuses
     * the outer loop variable `i` when its 125-sample buffer fills. It then discards the
     * rest of that notification, including the frame that triggered the analysis. With
     * at most 3 frames per notification that costs 1 frame per window. At MTU 185
     * (30 frames) it would cost 25 frames, so 1 s of every 6 s would be lost and the
     * "phone accepts the data" result would hide it.
     */
    const val MAX_FRAMES_PER_NOTIFICATION = 3

    /** Number of whole frames per notification for the negotiated ATT MTU. */
    fun framesPerNotification(mtu: Int): Int =
        ((mtu - 3) / BYTES_PER_FRAME).coerceIn(1, MAX_FRAMES_PER_NOTIFICATION)

    /** Packs x,y,z int16 frames as little-endian bytes, frame after frame. */
    fun pack(frames: List<ShortArray>): ByteArray {
        val bytes = ByteArray(frames.size * BYTES_PER_FRAME)
        frames.forEachIndexed { i, f ->
            for (j in 0 until 3) {
                val v = f[j].toInt()
                bytes[i * BYTES_PER_FRAME + j * 2] = (v and 0xff).toByte()
                bytes[i * BYTES_PER_FRAME + j * 2 + 1] = ((v shr 8) and 0xff).toByte()
            }
        }
        return bytes
    }
}
