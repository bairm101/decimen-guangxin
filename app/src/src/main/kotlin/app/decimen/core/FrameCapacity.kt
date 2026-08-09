// How much payload fits in a stream at a given frame size.
//
// `k` is now a u32 on the wire (was u16 in ≤0.7.x), so the block-count ceiling
// is effectively gone for file sizes the app allows — the real limit is the
// 256 MB MAX_FILE_BYTES. The sender still validates that the chosen bytes/frame
// can carry the payload before streaming.

package app.decimen.core

object FrameCapacity {
    /** `k` is a u32 in the frame header now; 256 MB at 500 B/frame needs
     *  ~560k blocks, so anything up to Int.MAX_VALUE is fine. */
    const val MAX_SOURCE_BLOCKS = 0x7fffffff

    /** Payload bytes per frame, once the header has taken its cut. */
    fun blockLength(frameBytes: Int): Int = frameBytes - Protocol.HEADER_LEN

    /** Source blocks a payload splits into at this frame size. */
    fun sourceBlockCount(payloadBytes: Int, frameBytes: Int): Int {
        val block = blockLength(frameBytes)
        return (payloadBytes + block - 1) / block
    }

    fun fitsInOneStream(payloadBytes: Int, frameBytes: Int): Boolean =
        sourceBlockCount(payloadBytes, frameBytes) <= MAX_SOURCE_BLOCKS

    /** The smallest bytes-per-frame that can carry this payload at all. */
    fun minimumFrameBytes(payloadBytes: Int): Int =
        (payloadBytes + MAX_SOURCE_BLOCKS - 1) / MAX_SOURCE_BLOCKS + Protocol.HEADER_LEN

    /** The smallest offered setting that works, so the sender can name a value
     *  that is actually on offer. Null when none is large enough. */
    fun smallestSufficientFrameSize(payloadBytes: Int, options: IntArray): Int? {
        val minimum = minimumFrameBytes(payloadBytes)
        return options.filter { it >= minimum }.minOrNull()
    }
}
