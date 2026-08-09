// LT (Luby transform) fountain code — the trick that makes a one-way optical
// channel practical.
//
// The sender emits an endless stream of frames; frame `seq` is the XOR of a
// pseudorandom subset of the file's blocks, with both the subset size
// (degree, drawn from a robust-soliton distribution) and the block indices
// derived deterministically from `seq`. The receiver rebuilds the file from
// ANY ~K·1.15 distinct frames, in any order. No back-channel, no
// retransmission.
//
// Determinism warning: sender and receiver must build bit-identical degree
// distributions. The reference implementation's dlog() uses only exactly
// specified IEEE-754 ops so that it agrees across JS engines; this Kotlin
// port reproduces that algorithm exactly (JVM doubles are IEEE-754 exact for
// +,-,*,/). The golden vectors in the JVM tests pin this to the web wire
// format — changing it desynchronizes senders and receivers that share an
// engine.

package app.decimen.core

private const val LN2 = 0.6931471805599453

/**
 * Deterministic natural log: exact-ops range reduction + atanh series.
 * A byte-exact port of the reference implementation's dlog().
 */
fun dlog(x: Double): Double {
    var e = 0
    var m = x
    while (m >= 1.5) {
        m /= 2.0
        e++
    }
    while (m < 0.75) {
        m *= 2.0
        e--
    }
    val z = (m - 1) / (m + 1)
    val z2 = z * z
    var term = z
    var sum = 0.0
    var n = 1
    while (n <= 21) {
        sum += term / n
        term *= z2
        n += 2
    }
    return e * LN2 + 2 * sum
}

const val SOLITON_C = 0.1
const val SOLITON_DELTA = 0.5

/** Robust-soliton degree CDF for k source blocks — bit-identical to the web. */
fun solitonCdf(k: Int): DoubleArray {
    val cdf = DoubleArray(k)
    if (k == 1) {
        cdf[0] = 1.0
        return cdf
    }
    val R = maxOf(1.0, SOLITON_C * dlog(k / SOLITON_DELTA) * Math.sqrt(k.toDouble()))
    val spike = minOf(k, Math.ceil(k / R).toInt())
    var total = 0.0
    for (d in 1..k) {
        val rho = if (d == 1) 1.0 / k else 1.0 / (d.toLong() * (d - 1).toLong())
        var tau = 0.0
        if (d < spike) tau = R / (d * k)
        else if (d == spike) tau = (R * maxOf(0.0, dlog(R / SOLITON_DELTA))) / k
        total += rho + tau
        cdf[d - 1] = total
    }
    for (i in 0 until k) cdf[i] = cdf[i] / total
    cdf[k - 1] = 1.0
    return cdf
}

private fun frameSeed(sessionId: Int, seq: Int): Int {
    var h = (Protocol.imul(sessionId + 1, 0x9e3779b1.toInt())) xor (seq + 0x85ebca6b.toInt())
    h = Protocol.imul(h xor (h ushr 13), 0xc2b2ae35.toInt())
    return h xor (h ushr 16)
}

/**
 * The block indices XORed into frame `seq` — identical on both ends.
 * A byte-exact port of the reference frameIndices().
 */
fun frameIndices(k: Int, cdf: DoubleArray, sessionId: Int, seq: Int): IntArray {
    val rnd = Protocol.splitmix32(frameSeed(sessionId, seq))
    val u = rnd().toDouble() / 4294967296.0
    var lo = 0
    var hi = k - 1
    while (lo < hi) {
        val mid = (lo + hi) shr 1
        if (cdf[mid] >= u) hi = mid else lo = mid + 1
    }
    val d = minOf(k, lo + 1)
    if (d > k shr 3) {
        // large degree: partial Fisher–Yates over an identity array
        val scratch = IntArray(k) { it }
        val out = IntArray(d)
        for (i in 0 until d) {
            val j = i + (rnd() % (k - i)).toInt()
            val t = scratch[i]
            scratch[i] = scratch[j]
            scratch[j] = t
            out[i] = scratch[i]
        }
        return out
    }
    val set = LinkedHashSet<Int>()
    while (set.size < d) set.add((rnd() % k).toInt())
    return set.toIntArray()
}

private fun xorInto(dst: ByteArray, src: ByteArray) {
    for (i in dst.indices) dst[i] = (dst[i].toInt() xor src[i].toInt()).toByte()
}

class LTEncoder(
    val payload: ByteArray,
    val blockLen: Int,
    val sessionId: Int,
) {
    val k: Int = maxOf(1, (payload.size + blockLen - 1) / blockLen)
    private val words = (blockLen + 3) / 4
    private val blocks = ByteArray(k * words * 4)
    private val cdf = solitonCdf(k)

    init {
        for (b in 0 until k) {
            val start = b * blockLen
            val end = minOf(start + blockLen, payload.size)
            System.arraycopy(payload, start, blocks, b * words * 4, end - start)
        }
    }

    fun encode(seq: Int): ByteArray {
        val idx = frameIndices(k, cdf, sessionId, seq)
        val out = ByteArray(words * 4)
        for (b in idx) {
            val off = b * words * 4
            for (i in out.indices) out[i] = (out[i].toInt() xor blocks[off + i].toInt()).toByte()
        }
        return out.copyOfRange(0, blockLen)
    }
}

private class PendingFrame(val idx: MutableSet<Int>, val words: ByteArray)

class LTDecoder(
    val k: Int,
    val blockLen: Int,
    val sessionId: Int,
    val totalLen: Int,
) {
    private val words = (blockLen + 3) / 4
    private val cdf = solitonCdf(k)
    private val solved: Array<ByteArray?> = arrayOfNulls(k)
    private val byBlock = HashMap<Int, MutableSet<PendingFrame>>()
    private val seen = HashSet<Int>()

    var solvedCount = 0
    var framesNew = 0
    var framesDup = 0

    val isComplete: Boolean get() = solvedCount >= k

    fun addFrame(seq: Int, block: ByteArray) {
        if (!seen.add(seq)) {
            framesDup++
            return
        }
        framesNew++
        if (isComplete) return

        val idx = LinkedHashSet<Int>(frameIndices(k, cdf, sessionId, seq).toList())
        val w = ByteArray(words * 4)
        System.arraycopy(block, 0, w, 0, blockLen)
        val it = idx.iterator()
        while (it.hasNext()) {
            val b = it.next()
            val s = solved[b]
            if (s != null) {
                xorInto(w, s)
                it.remove()
            }
        }
        if (idx.isEmpty()) return // fully redundant
        if (idx.size == 1) {
            resolve(idx.iterator().next(), w)
            return
        }
        val pf = PendingFrame(idx, w)
        for (b in idx) byBlock.getOrPut(b) { LinkedHashSet() }.add(pf)
    }

    /** Peeling cascade: solve a block, reduce every frame waiting on it, repeat. */
    private fun resolve(b0: Int, w0: ByteArray) {
        val queue = ArrayDeque<Pair<Int, ByteArray>>()
        queue.add(Pair(b0, w0))
        while (queue.isNotEmpty()) {
            val (b, w) = queue.removeLast()
            if (solved[b] != null) continue
            solved[b] = w
            solvedCount++
            val waiting = byBlock.remove(b) ?: continue
            for (pf in waiting) {
                xorInto(pf.words, w)
                pf.idx.remove(b)
                if (pf.idx.size == 1) {
                    val r = pf.idx.first()
                    byBlock[r]?.remove(pf)
                    if (solved[r] == null) queue.add(Pair(r, pf.words))
                }
            }
        }
    }

    fun assemble(): ByteArray? {
        if (!isComplete) return null
        val out = ByteArray(totalLen)
        for (b in 0 until k) {
            val start = b * blockLen
            val len = minOf(blockLen, totalLen - start)
            if (len > 0) System.arraycopy(solved[b]!!, 0, out, start, len)
        }
        return out
    }
}
