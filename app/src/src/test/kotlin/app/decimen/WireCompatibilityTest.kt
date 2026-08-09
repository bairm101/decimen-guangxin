// Golden wire-format vectors, ported from the reference JS test suite
// (tests/fountain.test.ts, tests/protocol.test.ts). These pin the Kotlin port
// to the exact bytes the web build produces — a failure here means sender and
// receiver would desynchronize across platforms.

package app.decimen

import app.decimen.core.FrameCapacity
import app.decimen.core.LTDecoder
import app.decimen.core.LTEncoder
import app.decimen.core.Protocol
import app.decimen.core.Protocol.FrameHeader
import app.decimen.core.Protocol.fnv1a
import app.decimen.core.Protocol.packFrame
import app.decimen.core.Protocol.parseFrame
import app.decimen.core.Protocol.splitmix32
import app.decimen.core.Snippet
import app.decimen.core.dlog
import app.decimen.core.frameIndices
import app.decimen.core.solitonCdf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WireCompatibilityTest {

    private fun uhex(v: Int): String = String.format("%08x", v.toLong() and 0xffffffffL)

    private fun doublesLE(values: DoubleArray): ByteArray {
        val bb = ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) bb.putDouble(v)
        return bb.array()
    }

    private fun testPayload(len: Int): ByteArray =
        ByteArray(len) { i -> ((i * 37 + (i ushr 8) * 11) and 0xff).toByte() }

    // ------------------------------------------------------------- dlog

    @Test
    fun dlogIsBitExactAgainstRecordedValues() {
        val golden = arrayOf(
            doubleArrayOf(1.0, 0.0),
            doubleArrayOf(1.5, 0.4054651081081644),
            doubleArrayOf(2.0, 0.6931471805599453),
            doubleArrayOf(2.718281828459045, 1.0),
            doubleArrayOf(10.0, 2.3025850929940455),
            doubleArrayOf(20.0, 2.995732273553991),
            doubleArrayOf(200.0, 5.298317366548036),
            doubleArrayOf(2000.0, 7.600902459542082),
            doubleArrayOf(2986.0, 8.001689978099137),
            doubleArrayOf(44000.0, 10.691944912900398),
            doubleArrayOf(131070.0, 11.78348681061359),
        )
        for ((x, expected) in golden) {
            assertEquals("dlog($x) drifted", expected, dlog(x), 0.0)
        }
    }

    @Test
    fun dlogSweepMatchesTheRecordedFingerprint() {
        // Exhaustive sweep over every input the degree distribution can reach.
        val values = DoubleArray(65535 + 64 * 4096)
        var n = 0
        for (k in 1..65535) values[n++] = dlog(2.0 * k)
        for (i in 64 until 64 * 4096) values[n++] = dlog(i / 64.0)
        val digest = fnv1a(doublesLE(values.copyOfRange(0, n)))
        assertEquals("dlog changed", "0x27b0f3cc", "0x${uhex(digest)}")
    }

    // ------------------------------------------------------ soliton CDF

    @Test
    fun solitonCdfIsAWellFormedDistribution() {
        for (k in intArrayOf(1, 2, 17, 179, 716, 22000)) {
            val cdf = solitonCdf(k)
            assertEquals(k, cdf.size)
            assertEquals("k=$k CDF must terminate at exactly 1", 1.0, cdf[k - 1], 0.0)
            for (i in 1 until k) assertTrue("k=$k CDF is not monotonic at $i", cdf[i] >= cdf[i - 1])
            assertTrue("k=$k degree 1 must have non-zero mass", cdf[0] > 0)
        }
    }

    @Test
    fun solitonCdfMatchesTheRecordedFingerprints() {
        val golden = arrayOf(
            1 to "0x8c6a9878",
            2 to "0x2417b297",
            17 to "0x2ba41e3c",
            179 to "0xe8b6340a",
            716 to "0x28d31438",
            5000 to "0x357a4c9a",
            22000 to "0xfc512a92",
        )
        for ((k, expected) in golden) {
            val cdf = solitonCdf(k)
            val digest = fnv1a(doublesLE(cdf))
            assertEquals("k=$k degree distribution changed", expected, "0x${uhex(digest)}")
        }
    }

    @Test
    fun frameIndicesMatchesRecordedSubsets() {
        val golden = mapOf(
            1 to arrayOf(intArrayOf(0), intArrayOf(0), intArrayOf(0), intArrayOf(0), intArrayOf(0)),
            2 to arrayOf(intArrayOf(1), intArrayOf(1), intArrayOf(1), intArrayOf(0), intArrayOf(1)),
            17 to arrayOf(
                intArrayOf(3, 14), intArrayOf(12, 0), intArrayOf(6, 8),
                intArrayOf(15, 16, 13), intArrayOf(11, 2, 16),
            ),
            179 to arrayOf(
                intArrayOf(27, 39), intArrayOf(30, 55), intArrayOf(155, 125),
                intArrayOf(28, 132, 88), intArrayOf(39, 75, 24),
            ),
            716 to arrayOf(
                intArrayOf(27, 397), intArrayOf(567, 592), intArrayOf(155, 304),
                intArrayOf(386, 311, 625), intArrayOf(39, 433, 382),
            ),
        )
        val seqs = intArrayOf(0, 1, 2, 41, 1000)
        for ((k, expected) in golden) {
            val cdf = solitonCdf(k)
            seqs.forEachIndexed { i, seq ->
                val actual = frameIndices(k, cdf, 4242, seq)
                assertEquals("k=$k seq=$seq subset changed", expected[i].toList(), actual.toList())
            }
        }
    }

    @Test
    fun sameSeqDifferentSessionPicksDifferentSubset() {
        val cdf = solitonCdf(179)
        val a = frameIndices(179, cdf, 1, 0)
        val b = frameIndices(179, cdf, 2, 0)
        assertNotEquals(a.toList(), b.toList())
    }

    // -------------------------------------------------- full encoder stream

    @Test
    fun encodedStreamIsByteIdenticalToRecordedFingerprints() {
        val golden = arrayOf(
            intArrayOf(1, 64, 1) to "k=1 fnv=0xf6a115c5",
            intArrayOf(23, 64, 7) to "k=23 fnv=0x2aafe48d",
            intArrayOf(179, 2933, 4242) to "k=179 fnv=0x83bbd1d7",
            intArrayOf(716, 1445, 65535) to "k=716 fnv=0x15e10360",
        )
        for ((params, expected) in golden) {
            val k = params[0]; val blockLen = params[1]; val sessionId = params[2]
            val encoder = LTEncoder(testPayload(k * blockLen - 7), blockLen, sessionId)
            val stream = ByteArray(64 * blockLen)
            for (seq in 0 until 64) {
                System.arraycopy(encoder.encode(seq), 0, stream, seq * blockLen, blockLen)
            }
            val actual = "k=${encoder.k} fnv=0x${uhex(fnv1a(stream))}"
            assertEquals("stream for k=$k/$blockLen/$sessionId changed", expected, actual)
        }
    }

    @Test
    fun everyFrameIsExactlyBlockLenBytes() {
        val blockLen = 1445
        val encoder = LTEncoder(testPayload(blockLen * 5 + 1), blockLen, 3)
        assertEquals(6, encoder.k)
        for (seq in 0 until 200) assertEquals(blockLen.toLong(), encoder.encode(seq).size.toLong())
    }

    // ------------------------------------------------------------- round trip

    private fun roundTrip(byteLength: Int, blockLen: Int, sessionId: Int, dropRate: Double = 0.0) {
        val payload = testPayload(byteLength)
        val encoder = LTEncoder(payload, blockLen, sessionId)
        val decoder = LTDecoder(encoder.k, blockLen, sessionId, byteLength)
        val rnd = splitmix32(sessionId)
        var seq = 0
        val ceiling = encoder.k * 80 + 5000
        while (!decoder.isComplete && seq < ceiling) {
            if (rnd().toDouble() / 4294967296.0 >= dropRate) {
                decoder.addFrame(seq, encoder.encode(seq))
            }
            seq++
        }
        assertTrue("${byteLength}B did not complete", decoder.isComplete)
        assertTrue(payload.contentEquals(decoder.assemble()))
    }

    @Test
    fun payloadSurvivesTheFountainExactly() {
        roundTrip(7, 2933, 11)
        roundTrip(2933, 2933, 11)
        roundTrip(50_000, 1445, 11)
        roundTrip(512 * 1024, 2933, 11)
        roundTrip(2 * 1024 * 1024, 2933, 11)
    }

    @Test
    fun dropping30PercentCostsTimeNeverCorrectness() {
        val payload = testPayload(512 * 1024)
        val encoder = LTEncoder(payload, 2933, 23)
        val decoder = LTDecoder(encoder.k, 2933, 23, payload.size)
        val rnd = splitmix32(23)
        var seq = 0
        val ceiling = encoder.k * 80 + 5000
        while (!decoder.isComplete && seq < ceiling) {
            if (rnd().toDouble() / 4294967296.0 >= 0.3) decoder.addFrame(seq, encoder.encode(seq))
            seq++
        }
        assertTrue(decoder.isComplete)
        assertTrue(payload.contentEquals(decoder.assemble()))
        assertTrue("unique-frame overhead ${decoder.framesNew.toDouble() / encoder.k} is too high",
            decoder.framesNew.toDouble() / encoder.k < 1.6)
    }

    @Test
    fun singleBlockCompletesOnFirstFrame() {
        val payload = testPayload(900)
        val encoder = LTEncoder(payload, 2933, 5)
        assertEquals(1, encoder.k)
        val decoder = LTDecoder(1, 2933, 5, 900)
        decoder.addFrame(0, encoder.encode(0))
        assertTrue(decoder.isComplete)
        assertTrue(payload.contentEquals(decoder.assemble()))
    }

    // ----------------------------------------------------------- protocol

    @Test
    fun frameHeaderIsByteForByteWhatTheWireExpects() {
        val frame = packFrame(
            FrameHeader(0xbeef, 0x01020304, 0x0111, 6, 0x00fedcba, 0x89abcdef.toInt()),
            byteArrayOf(1, 2, 3, 4, 5, 6),
        )
        val hex = frame.joinToString(" ") { String.format("%02x", it) }
        // 22-byte header (k is u32 now): k 0x00000111 → "11 01 00 00".
        assertEquals(
            "d1 0c ef be 04 03 02 01 11 01 00 00 06 00 ba dc fe 00 ef cd ab 89 01 02 03 04 05 06",
            hex,
        )
        assertEquals(Protocol.HEADER_LEN + 6, frame.size)

        val parsed = parseFrame(frame)!!
        val h = parsed.first
        assertEquals(0xbeef, h.sessionId)
        assertEquals(0x01020304, h.seq)
        assertEquals(0x0111, h.k)
        assertEquals(6, h.blockLen)
        assertEquals(0x00fedcba, h.totalLen)
        assertEquals(0x89abcdef.toInt(), h.payloadFnv)
        assertTrue(byteArrayOf(1, 2, 3, 4, 5, 6).contentEquals(parsed.second))
    }

    @Test
    fun framesThatAreNotOursOrNotSelfConsistentAreRejected() {
        val good = packFrame(
            FrameHeader(1, 2, 3, 4, 10, 0),
            byteArrayOf(9, 9, 9, 9),
        )
        assertTrue(parseFrame(good) != null)

        val wrongMagic = good.copyOf()
        wrongMagic[0] = 0xd2.toByte()
        assertEquals(null, parseFrame(wrongMagic))

        assertEquals(null, parseFrame(good.copyOfRange(0, Protocol.HEADER_LEN)))
        assertEquals(null, parseFrame(good.copyOfRange(0, good.size - 1)))

        val zeroK = good.copyOf()
        ByteBuffer.wrap(zeroK).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 0)
        assertEquals(null, parseFrame(zeroK))
    }

    @Test
    fun streamIdentityTracksEveryHeaderField() {
        val base = FrameHeader(7, 0, 100, 2933, 293_300, 0xdeadbeef.toInt())
        val identity = Protocol.streamIdentity(base)
        assertEquals(identity, Protocol.streamIdentity(base.copy(seq = 9999)))
        for (field in listOf("sessionId", "k", "blockLen", "totalLen", "payloadFnv")) {
            val changed = when (field) {
                "sessionId" -> base.copy(sessionId = base.sessionId + 1)
                "k" -> base.copy(k = base.k + 1)
                "blockLen" -> base.copy(blockLen = base.blockLen + 1)
                "totalLen" -> base.copy(totalLen = base.totalLen + 1)
                else -> base.copy(payloadFnv = base.payloadFnv + 1)
            }
            assertNotEquals(identity, Protocol.streamIdentity(changed))
        }
    }

    @Test
    fun fileContainerRoundTripsWithGzipAndVerification() {
        val text = "decimen optical transfer\n".repeat(4_000)
        val source = text.toByteArray(Charsets.UTF_8)
        val packed = Protocol.packFile("notes.txt", "text/plain", source)
        assertEquals("gzip", packed.compression)
        val recovered = Protocol.unpackFile(packed.container)
        assertEquals("notes.txt", recovered.name)
        assertEquals("gzip", recovered.compression)
        assertTrue(source.contentEquals(recovered.bytes))
        assertTrue(Protocol.verifyFile(recovered))
    }

    @Test
    fun receiverSanitisesFilenamesRatherThanTrustingTheSender() {
        val cases = mapOf(
            "../../etc/passwd" to "passwd",
            "C:\\Windows\\System32\\drivers\\etc\\hosts" to "hosts",
            "évidence.pdf" to "évidence.pdf",
            "report v2 (final).tar.gz" to "report v2 (final).tar.gz",
        )
        for ((sent, expected) in cases) {
            val packed = Protocol.packFile(sent, "application/octet-stream", byteArrayOf(1, 2, 3))
            assertEquals(expected, Protocol.unpackFile(packed.container).name)
        }
        for (sent in listOf("..", ".", "/", "   ", "\u0000\u0007")) {
            val packed = Protocol.packFile(sent, "application/octet-stream", byteArrayOf(1))
            assertEquals("transfer.bin", Protocol.unpackFile(packed.container).name)
        }
    }

    @Test
    fun snippetSurvivesTheContainer() {
        val text = "ssh-ed25519 AAAAC3Nz\u2026 evan@laptop\nand a second line."
        val packed = Snippet.packSnippet(text)
        val file = Protocol.unpackFile(packed.container)
        assertTrue(Protocol.verifyFile(file))
        assertTrue(Snippet.isSnippet(file))
        assertEquals(text, Snippet.snippetText(file))
    }

    @Test
    fun frameCapacityBoundaries() {
        assertEquals(478, FrameCapacity.blockLength(500))
        assertEquals(1, FrameCapacity.sourceBlockCount(1, 2953))
        assertEquals(2, FrameCapacity.sourceBlockCount(2934, 2953))
        // k is u32 now, so the old u16 block-number ceiling is gone: 30 MB at
        // 500 B/frame fits, and so does the full 256 MB max.
        assertEquals(true, FrameCapacity.fitsInOneStream(30 * 1024 * 1024, 500))
        assertEquals(true, FrameCapacity.fitsInOneStream(Protocol.MAX_FILE_BYTES, 2953))
    }

    // ------------------------------------------------- QR encode on the wire

    @Test
    fun videoSizedContainerEncodesAsV40QrFrames() {
        // A video (precompressed, no gzip) at the default 2952 B/frame produces
        // 2952-byte frames — V40 byte capacity at ECC L for the ZXing encoder.
        // This pins the QR path so a real video selection can't silently die at
        // the encoding step.
        val source = ByteArray(30 * 1024 * 1024) { i -> (i * 7 and 0xff).toByte() }
        val packed = Protocol.packFile("movie.mp4", "video/mp4", source)
        assertEquals("none", packed.compression)
        assertEquals(source.size, packed.transmittedSize)

        val frameBytes = 2952
        val blockLen = FrameCapacity.blockLength(frameBytes)
        val encoder = LTEncoder(packed.container, blockLen, 99)
        assertTrue(encoder.k in 9000..12000)
        val header = FrameHeader(99, 0, encoder.k, blockLen, packed.container.size, Protocol.fnv1a(packed.container))

        val writer = com.google.zxing.qrcode.QRCodeWriter()
        val hints = mapOf(
            com.google.zxing.EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.L,
            com.google.zxing.EncodeHintType.CHARACTER_SET to "ISO-8859-1",
            com.google.zxing.EncodeHintType.QR_MASK_PATTERN to 4,
        )
        for (seq in 0 until 5) {
            val frame = Protocol.packFrame(header.copy(seq = seq), encoder.encode(seq))
            assertEquals(frameBytes, frame.size)
            val matrix = writer.encode(
                String(frame, Charsets.ISO_8859_1),
                com.google.zxing.BarcodeFormat.QR_CODE, 0, 0, hints,
            )
            // ZXing 3.5 returns the matrix INCLUDING a 4-module quiet zone, so a
            // V40 symbol (177 modules) reports as 185 wide. Constant across
            // frames so the on-screen size holds.
            assertEquals(185, matrix.width)
            assertEquals(185, matrix.height)
        }

        // The web build streams 2953 B/frame, but the ZXing encoder caps at
        // 2952 content bytes at ECC L — one byte over must fail loudly, never
        // silently.
        val tooBig = ByteArray(frameBytes + 1) { i -> (i * 3 and 0xff).toByte() }
        assertThrows(com.google.zxing.WriterException::class.java) {
            writer.encode(
                String(tooBig, Charsets.ISO_8859_1),
                com.google.zxing.BarcodeFormat.QR_CODE, 0, 0, hints,
            )
        }
    }
}
