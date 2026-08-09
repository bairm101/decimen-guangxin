// Transfer progress estimation, ported from the reference implementation.
// The often-quoted ~1.15 fountain overhead is asymptotic; `1.1 + 2.45/sqrt(k)`
// tracks the measured p50 closely from k≈50 up and sits just above it.

package app.decimen.core

object Progress {
    fun expectedFountainOverhead(sourceBlocks: Int): Double {
        val k = maxOf(1, sourceBlocks)
        return minOf(1.6, maxOf(1.15, 1.1 + 2.45 / Math.sqrt(k.toDouble())))
    }

    data class Estimate(
        val fraction: Double,
        val expectedFrames: Int,
        val etaSeconds: Double?,
        val phase: String,
    )

    fun estimateTransferProgress(
        sourceBlocks: Int,
        uniqueFrames: Int,
        elapsedSeconds: Double,
        solvedBlocks: Int = 0,
    ): Estimate {
        val minimumFrames = maxOf(1, sourceBlocks)
        val expectedFrames = maxOf(
            minimumFrames + 1,
            Math.ceil(minimumFrames * expectedFountainOverhead(minimumFrames)).toInt(),
        )
        val expectedRedundancy = expectedFrames - minimumFrames

        val frameFraction: Double
        if (uniqueFrames < minimumFrames) {
            frameFraction = 0.86 * (uniqueFrames.toDouble() / minimumFrames)
        } else if (uniqueFrames <= expectedFrames) {
            frameFraction =
                0.86 + 0.1 * ((uniqueFrames - minimumFrames).toDouble() / expectedRedundancy)
        } else {
            val extra = (uniqueFrames - expectedFrames).toDouble() / expectedRedundancy
            frameFraction = 0.96 + 0.03 * (1 - Math.exp(-extra))
        }
        val decodedFraction = 0.99 * minOf(1.0, solvedBlocks.toDouble() / minimumFrames)
        val fraction = minOf(0.99, maxOf(frameFraction, decodedFraction))
        val phase = if (uniqueFrames < minimumFrames) "collecting" else "decoding"
        val rate = if (elapsedSeconds > 0) uniqueFrames / elapsedSeconds else 0.0

        val overshoot = uniqueFrames - expectedFrames
        val target =
            if (overshoot < 0) expectedFrames
            else expectedFrames + expectedRedundancy * (overshoot / expectedRedundancy + 1)
        val etaSeconds =
            if (uniqueFrames >= 3 && elapsedSeconds >= 1 && rate > 0) (target - uniqueFrames) / rate
            else null
        return Estimate(fraction, expectedFrames, etaSeconds, phase)
    }

    fun formatDuration(seconds: Double): String {
        val rounded = maxOf(1, Math.ceil(seconds).toInt())
        if (rounded < 60) return "${rounded}s"
        val minutes = rounded / 60
        val remainder = rounded % 60
        if (minutes < 60) return if (remainder == 0) "${minutes}m" else "${minutes}m ${remainder}s"
        val hours = minutes / 60
        val remainingMinutes = minutes % 60
        return if (remainingMinutes == 0) "${hours}h" else "${hours}h ${remainingMinutes}m"
    }
}
