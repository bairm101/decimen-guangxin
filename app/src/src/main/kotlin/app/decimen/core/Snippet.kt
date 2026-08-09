// A text snippet rides the same optical container a file does — it is just
// UTF-8 bytes with a media type the receiver recognises.

package app.decimen.core

object Snippet {
    const val SNIPPET_MEDIA_TYPE = "application/vnd.decimen.snippet"
    const val SNIPPET_FILE_NAME = "snippet.txt"
    const val MAX_SNIPPET_BYTES = 4 * 1024 * 1024
    const val MAX_SNIPPET_LABEL = "${MAX_SNIPPET_BYTES / 1024 / 1024} MB"

    fun isSnippet(file: Protocol.OpticalFile): Boolean = file.type == SNIPPET_MEDIA_TYPE

    fun packSnippet(text: String): Protocol.PackedOpticalFile {
        if (text.trim().isEmpty()) throw IllegalArgumentException("发送前请先粘贴或输入一些文本。")
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_SNIPPET_BYTES) {
            throw IllegalArgumentException("文本最多 $MAX_SNIPPET_LABEL。")
        }
        return Protocol.packFile(SNIPPET_FILE_NAME, SNIPPET_MEDIA_TYPE, bytes)
    }

    /** Decode an already-unpacked, already-verified snippet container. */
    fun snippetText(file: Protocol.OpticalFile): String {
        if (!isSnippet(file)) throw IllegalArgumentException("该流不是文本片段。")
        try {
            return String(file.bytes, Charsets.UTF_8)
        } catch (_: Exception) {
            throw IllegalArgumentException("恢复的片段不是有效的 UTF-8。")
        }
    }
}
