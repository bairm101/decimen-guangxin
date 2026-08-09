// The sender's transmit tuning, in one place — mirrors the web build's
// dropdown lists so the no-signal hint can point at values that exist.

package app.decimen.core

object SendSettings {
    /** What the no-signal hint tells the user to turn the sender down to. */
    const val NO_SIGNAL_HINT_FRAME_BYTES = 1465
    const val NO_SIGNAL_HINT_TX_FPS = 24

    // With the zxing-cpp decoder (same engine as the web's WASM) the receiver
    // keeps up with dense, fast streams — but V40 (2952 B/frame, 177 modules)
    // is too dense for typical phone-to-phone scan distances — the camera
    // sees blurred modules and recognizes ~1 fps. V28 (1465 B/frame, 129
    // modules) is the practical sweet spot and gives the receiver plenty of
    // contrast, so it's the default. Users who hold the phones very close can
    // still bump up to 2952 via the dropdown.
    const val DEFAULT_TX_FPS = 30
    const val DEFAULT_FRAME_BYTES = 1465

    val TX_FPS_OPTIONS = intArrayOf(10, 15, 20, NO_SIGNAL_HINT_TX_FPS, 30, DEFAULT_TX_FPS)
    val FRAME_BYTES_OPTIONS =
        intArrayOf(500, 1000, NO_SIGNAL_HINT_FRAME_BYTES, 1850, 2331, DEFAULT_FRAME_BYTES)

    /** Largest QR content the ZXing encoder accepts at a given ECC level. */
    fun maxContentBytesForEcc(ecc: String): Int = when (ecc) {
        "M" -> 2330
        "Q" -> 1662
        "H" -> 1272
        else -> 2952
    }
}
