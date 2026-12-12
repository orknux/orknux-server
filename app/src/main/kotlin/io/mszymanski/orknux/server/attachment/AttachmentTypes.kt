package io.mszymanski.orknux.server.attachment

/**
 * What an uploaded file is filed as, where the browser's word for it is known
 * to be wrong.
 *
 * The type an upload arrives with is the multipart part's Content-Type, which
 * a browser fills from `File.type` - and that is whatever the operating system
 * maps the extension to. On Windows a .csv is `application/vnd.ms-excel`
 * wherever Excel is installed (the registry's mapping), `text/plain` on some
 * machines, and nothing at all on others, which a browser sends as
 * `application/octet-stream`. Filed as it came, a CSV was kept for the agent as
 * base64 under a type no tool reads.
 *
 * So for the few extensions listed here, a type in that extension's list of
 * known-wrong answers is replaced by the right one; any other type the browser
 * gave is kept, since it said something we have no grounds to overrule. The
 * one place this is decided - every door that files an upload asks here.
 *
 * Sound is the same story: Windows' registry calls a MIDI file `audio/mid`, a
 * WAV `audio/x-wav` or `audio/wave`, a FLAC `audio/x-flac`, and a machine that
 * has never heard of `.mid` sends nothing. Filed under one word each, so the
 * chat plays an mp3, wav or flac, a model that takes audio is sent one, and a
 * `.mid` is handed to midi_read rather than kept as bytes nothing reads.
 */
object AttachmentTypes {

    const val CSV = "text/csv"
    const val TSV = "text/tab-separated-values"
    const val XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    const val XLS = "application/vnd.ms-excel"
    const val ODS = "application/vnd.oasis.opendocument.spreadsheet"
    const val MP3 = "audio/mpeg"
    const val WAV = "audio/wav"
    const val FLAC = "audio/flac"
    const val MIDI = "audio/midi"
    const val OGG = "audio/ogg"
    const val M4A = "audio/mp4"
    const val AAC = "audio/aac"
    const val SQLITE = "application/vnd.sqlite3"

    /** What every browser sends for a file whose type it does not know. */
    private const val UNKNOWN = "application/octet-stream"

    /** Per extension: the type it is filed as, and the answers a browser gives that are replaced by it. */
    private val CORRECTED: Map<String, Pair<String, Set<String>>> = mapOf(
        "csv" to (CSV to setOf("", UNKNOWN, XLS, "text/plain", "application/csv", "text/x-csv", "application/x-csv", "text/comma-separated-values")),
        "tsv" to (TSV to setOf("", UNKNOWN, "text/plain")),
        "xlsx" to (XLSX to setOf("", UNKNOWN, "application/zip", "application/x-zip-compressed")),
        "xls" to (XLS to setOf("", UNKNOWN)),
        "ods" to (ODS to setOf("", UNKNOWN, "application/zip", "application/x-zip-compressed")),
        "mp3" to (MP3 to setOf("", UNKNOWN, "audio/mp3", "audio/x-mp3", "audio/mpeg3", "audio/x-mpeg")),
        "wav" to (WAV to setOf("", UNKNOWN, "audio/x-wav", "audio/wave", "audio/vnd.wave")),
        "flac" to (FLAC to setOf("", UNKNOWN, "audio/x-flac")),
        "mid" to (MIDI to setOf("", UNKNOWN, "audio/mid", "audio/x-mid", "audio/x-midi")),
        "midi" to (MIDI to setOf("", UNKNOWN, "audio/mid", "audio/x-mid", "audio/x-midi")),
        // Played in a chat as well, which is all these three are listed for.
        "ogg" to (OGG to setOf("", UNKNOWN, "application/ogg", "audio/x-ogg", "audio/vorbis")),
        "oga" to (OGG to setOf("", UNKNOWN, "application/ogg", "audio/x-ogg", "audio/vorbis")),
        "m4a" to (M4A to setOf("", UNKNOWN, "audio/x-m4a", "audio/m4a")),
        "aac" to (AAC to setOf("", UNKNOWN, "audio/x-aac", "audio/aacp")),
        // A database is read by sqlite_tables and sqlite_query, which go by the file's first bytes anyway.
        "sqlite" to (SQLITE to setOf("", UNKNOWN, "application/x-sqlite3")),
        "sqlite3" to (SQLITE to setOf("", UNKNOWN, "application/x-sqlite3")),
        "db" to (SQLITE to setOf("", UNKNOWN, "application/x-sqlite3")),
    )

    /** The type [filename] is filed under, given what the browser [declared]. */
    fun of(filename: String, declared: String?): String {
        val said = declared?.trim().orEmpty()
        val bare = said.substringBefore(';').trim().lowercase()
        val extension = filename.substringAfterLast('.', "").lowercase()
        val (right, wrong) = CORRECTED[extension] ?: return said.ifEmpty { UNKNOWN }
        return if (bare in wrong) right else said
    }
}
