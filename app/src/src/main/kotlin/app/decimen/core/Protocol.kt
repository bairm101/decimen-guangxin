// Frame protocol: every QR frame is fully self-describing, so there is NO
// handshake — the receiver locks onto a stream mid-flight, and a new session
// id on any frame simply starts a fresh transfer.
//
// Layout (little-endian), 22 bytes, followed by `blockLen` payload bytes:
//   0   u8   magic 0xD1
//   1   u8   magic 0x0C
//   2   u16  sessionId   random per sender start
//   4   u32  seq         drives the fountain PRNG (see Fountain.kt)
//   8   u32  k           source block count   (u16 in releases ≤0.7.x — this is
//                        a BREAKING wire-format change: old ends reject frames
//                        with a 22-byte header)
//  12   u16  blockLen    payload bytes per frame
//  14   u32  totalLen    protected file-container length in bytes
//  18   u32  payloadFnv  FNV-1a of the whole container — verified on completion
//
// This is a faithful port of the reference web implementation's wire format.
// Any change here is a breaking wire-format change.

package app.decimen.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

object Protocol {
    const val HEADER_LEN = 22
    const val MAX_FILE_BYTES = 256 * 1024 * 1024
    const val MAX_FILE_LABEL = "${MAX_FILE_BYTES / 1024 / 1024} MB"
    const val FILE_HEADER_LEN = 49
    const val MAGIC0 = 0xd1
    const val MAGIC1 = 0x0c
    private val FILE_MAGIC = byteArrayOf(0x44, 0x43, 0x46, 0x32) // DCF2

    data class PackedOpticalFile(
        val container: ByteArray,
        val compression: String,
        val originalSize: Int,
        val transmittedSize: Int,
    )

    data class OpticalFile(
        val name: String,
        val type: String,
        val bytes: ByteArray,
        val sha256: ByteArray,
        val compression: String,
        val transmittedSize: Int,
    )

    data class FrameHeader(
        val sessionId: Int,
        val seq: Int,
        val k: Int,
        val blockLen: Int,
        val totalLen: Int,
        val payloadFnv: Int,
    )

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    /** Inflate with a hard output ceiling — the gzip trailer's declared size is
     *  attacker-controlled over the optical channel, so count bytes as they
     *  come off the stream and abort the moment they exceed `maxBytes`. */
    private fun gunzip(bytes: ByteArray, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(bytes.inputStream()).use { input ->
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw IllegalArgumentException(
                    "恢复的文件膨胀超过声明长度。"
                )
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    /** Reduce a name to a bare basename. Applied on BOTH ends — the receiver
     *  has no reason to take the sender's word for a path. */
    fun safeFileName(name: String): String {
        val base = name.split(Regex("[\\\\/]")).lastOrNull() ?: ""
        val cleaned = base.replace(Regex("[\u0000-\u001f\u007f]"), "").trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "transfer.bin" else cleaned
    }

    private val PRECOMPRESSED_TYPES = setOf(
        "application/gzip", "application/java-archive", "application/vnd.rar",
        "application/x-7z-compressed", "application/x-brotli", "application/x-bzip",
        "application/x-bzip2", "application/x-gzip", "application/x-lzma",
        "application/x-rar-compressed", "application/x-xz", "application/x-zip-compressed",
        "application/zip", "application/zstd",
    )

    private val COMPRESSIBLE_IMAGES = Regex("^image/(bmp|x-ms-bmp|svg\\+xml|tiff|x-icon|vnd\\.microsoft\\.icon)$")
    private val COMPRESSIBLE_AUDIO = Regex("^audio/(wav|x-wav|wave|vnd\\.wave|aiff|x-aiff|basic|l16)$")

    fun isPrecompressedType(type: String): Boolean {
        val media = type.substringBefore(";").trim().lowercase()
        if (media.startsWith("video/")) return true
        if (media.startsWith("image/")) return !COMPRESSIBLE_IMAGES.matches(media)
        if (media.startsWith("audio/")) return !COMPRESSIBLE_AUDIO.matches(media)
        if (media.startsWith("application/vnd.openxmlformats-officedocument.")) return true
        if (media.startsWith("application/vnd.oasis.opendocument.")) return true
        if (media.endsWith("+zip")) return true
        return PRECOMPRESSED_TYPES.contains(media)
    }

    fun packFile(name: String, type: String, bytes: ByteArray): PackedOpticalFile {
        if (bytes.isEmpty()) throw IllegalArgumentException("请选择非空文件。")
        if (bytes.size > MAX_FILE_BYTES) {
            throw IllegalArgumentException("本应用限制文件最大为 $MAX_FILE_LABEL。")
        }
        val nameBytes = safeFileName(name).toByteArray(Charsets.UTF_8)
        val typeBytes = (type.ifEmpty { "application/octet-stream" }).toByteArray(Charsets.UTF_8)
        if (nameBytes.size > 0xffff || typeBytes.size > 0xffff) {
            throw IllegalArgumentException("文件名或媒体类型过长。")
        }

        val tryGzip = bytes.size >= 768 && !isPrecompressedType(type)
        val sha = sha256(bytes)
        val compressed = if (tryGzip) gzip(bytes) else null
        val useGzip = compressed != null && compressed.size + 64 < bytes.size
        val transmitted = if (useGzip) compressed else bytes
        val compression = if (useGzip) "gzip" else "none"

        val out = ByteBuffer
            .allocate(FILE_HEADER_LEN + nameBytes.size + typeBytes.size + transmitted.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        out.put(FILE_MAGIC)
        out.put(if (useGzip) 1 else 0)
        out.putShort(nameBytes.size.toShort())
        out.putShort(typeBytes.size.toShort())
        out.putInt(bytes.size)
        out.putInt(transmitted.size)
        out.put(sha)
        out.put(nameBytes)
        out.put(typeBytes)
        out.put(transmitted)

        return PackedOpticalFile(out.array(), compression, bytes.size, transmitted.size)
    }

    fun unpackFile(container: ByteArray): OpticalFile {
        if (container.size < FILE_HEADER_LEN) throw IllegalArgumentException("恢复的文件头不完整。")
        for (i in FILE_MAGIC.indices) {
            if (container[i] != FILE_MAGIC[i]) throw IllegalArgumentException("恢复的文件头无效。")
        }
        val view = ByteBuffer.wrap(container).order(ByteOrder.LITTLE_ENDIAN)
        val compressionByte = container[4].toInt() and 0xff
        if (compressionByte > 1) throw IllegalArgumentException("恢复的文件使用了不支持的压缩。")
        val compression = if (compressionByte == 1) "gzip" else "none"
        val nameLength = view.getShort(5).toInt() and 0xffff
        val typeLength = view.getShort(7).toInt() and 0xffff
        val fileLength = view.getInt(9)
        val transmittedLength = view.getInt(13)
        val dataOffset = FILE_HEADER_LEN + nameLength + typeLength
        if (
            fileLength <= 0 ||
            fileLength > MAX_FILE_BYTES ||
            transmittedLength <= 0 ||
            transmittedLength > MAX_FILE_BYTES ||
            dataOffset + transmittedLength != container.size
        ) {
            throw IllegalArgumentException("恢复的文件长度与头部不一致。")
        }

        val transmitted = container.copyOfRange(dataOffset, container.size)
        if (compression == "gzip") {
            if (transmitted.size < 18) throw IllegalArgumentException("恢复的 gzip 数据不完整。")
            val trailer = ByteBuffer.wrap(transmitted, transmitted.size - 4, 4).order(ByteOrder.LITTLE_ENDIAN)
            if (trailer.getInt() != fileLength) {
                throw IllegalArgumentException("gzip 数据长度与文件头不一致。")
            }
        }
        val bytes = if (compression == "gzip") gunzip(transmitted, fileLength) else transmitted
        if (bytes.size != fileLength) {
            throw IllegalArgumentException("解压后的文件长度与头部不一致。")
        }

        val name = String(container, FILE_HEADER_LEN, nameLength, Charsets.UTF_8)
        val type = String(container, FILE_HEADER_LEN + nameLength, typeLength, Charsets.UTF_8)
            .ifEmpty { "application/octet-stream" }

        return OpticalFile(
            name = safeFileName(name),
            type = type,
            bytes = bytes,
            sha256 = container.copyOfRange(17, 49),
            compression = compression,
            transmittedSize = transmittedLength,
        )
    }

    fun verifyFile(file: OpticalFile): Boolean {
        val actual = sha256(file.bytes)
        return actual.contentEquals(file.sha256)
    }

    fun packFrame(h: FrameHeader, block: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(HEADER_LEN + block.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put(MAGIC0.toByte())
        out.put(MAGIC1.toByte())
        out.putShort((h.sessionId and 0xffff).toShort())
        out.putInt(h.seq)
        out.putInt(h.k)
        out.putShort((h.blockLen and 0xffff).toShort())
        out.putInt(h.totalLen)
        out.putInt(h.payloadFnv)
        out.put(block)
        return out.array()
    }

    fun parseFrame(bytes: ByteArray): Pair<FrameHeader, ByteArray>? {
        if (bytes.size <= HEADER_LEN) return null
        if ((bytes[0].toInt() and 0xff) != MAGIC0 || (bytes[1].toInt() and 0xff) != MAGIC1) return null
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val header = FrameHeader(
            sessionId = view.getShort(2).toInt() and 0xffff,
            seq = view.getInt(4),
            k = view.getInt(8),
            blockLen = view.getShort(12).toInt() and 0xffff,
            totalLen = view.getInt(14),
            payloadFnv = view.getInt(18),
        )
        if (header.k == 0 || header.blockLen == 0 || header.totalLen == 0) return null
        if (bytes.size != HEADER_LEN + header.blockLen) return null
        return Pair(header, bytes.copyOfRange(HEADER_LEN, bytes.size))
    }

    /** Everything about a frame that has to hold constant for a decoder to keep
     *  accepting frames into it. `seq` is deliberately absent. */
    fun streamIdentity(h: FrameHeader): String =
        "${h.sessionId}:${h.k}:${h.blockLen}:${h.totalLen}:${h.payloadFnv}"

    fun fnv1a(bytes: ByteArray): Int {
        var h = 0x811c9dc5.toInt()
        for (b in bytes) {
            h = h xor (b.toInt() and 0xff)
            h = h * 0x01000193
        }
        return h
    }

    /** Low 32 bits of a×b — JS Math.imul. Kotlin Int multiplication wraps mod 2^32. */
    fun imul(a: Int, b: Int): Int = a * b

    /** splitmix32 — deterministic across runtimes (integer ops only). */
    fun splitmix32(seed: Int): () -> Long {
        var s = seed
        return {
            s += 0x9e3779b9.toInt()
            var t = s xor (s ushr 16)
            t *= 0x21f0aaad.toInt()
            t = t xor (t ushr 15)
            t *= 0x735a2d97.toInt()
            t = t xor (t ushr 15)
            t.toLong() and 0xffffffffL
        }
    }
}
