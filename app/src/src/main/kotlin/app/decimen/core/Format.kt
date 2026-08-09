package app.decimen.core

/** Byte counts for humans. Deliberately coarse — these land in a status line
 *  next to a filename, not in a report. */
object Format {
    fun bytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return "${"%.1f".format(bytes / 1024.0)} KB"
        return "${"%.1f".format(bytes / 1024.0 / 1024.0)} MB"
    }
}
