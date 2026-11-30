package io.mszymanski.orknux.server.plugin

import org.apache.pdfbox.Loader
import org.apache.pdfbox.io.RandomAccessRead
import org.apache.pdfbox.io.RandomAccessReadBuffer
import org.apache.pdfbox.io.RandomAccessReadBufferedFile
import org.apache.pdfbox.pdmodel.PDDocument
import java.io.InputStream
import java.nio.file.Path
import java.security.MessageDigest

/**
 * A PDF to open, wherever it is.
 *
 * Bytes in hand are opened as they are. A file on disk is opened in place:
 * PDFBox reads a document by seeking, so asking what pages 3 and 4 of a 30 MB
 * attachment say reads those pages' objects and not the 30 MB - where the
 * document handed over as base64 JSON, parsed, decoded and loaded was held four
 * times over. A stream, from a storage with no file, is read once into
 * PDFBox's own buffer.
 *
 * [inMemory] is whether the caller already holds the whole document, which is
 * what the renderer's size bound is about; a file the upload limit admitted is
 * not held, and that limit is its bound.
 */
class PdfSource private constructor(
    val size: Long,
    val inMemory: Boolean,
    private val identity: String?,
    private val bytes: ByteArray?,
    private val opener: () -> RandomAccessRead,
) {
    /** The document, opened; closing it closes what it was read from. */
    fun load(): PDDocument {
        val read = opener()
        return try {
            Loader.loadPDF(read)
        } catch (failure: Throwable) {
            runCatching { read.close() }
            throw failure
        }
    }

    /** What tells this document apart from another: the name it was given, else its content's hash. */
    fun identity(): String = identity ?: MessageDigest.getInstance("SHA-256")
        .digest(requireNotNull(bytes))
        .joinToString("") { "%02x".format(it) }

    companion object {
        fun of(bytes: ByteArray): PdfSource =
            PdfSource(bytes.size.toLong(), inMemory = true, identity = null, bytes = bytes) { RandomAccessReadBuffer(bytes) }

        fun of(file: Path, size: Long, identity: String): PdfSource =
            PdfSource(size, inMemory = false, identity = identity, bytes = null) { RandomAccessReadBufferedFile(file.toFile()) }

        fun of(size: Long, identity: String, open: () -> InputStream): PdfSource =
            PdfSource(size, inMemory = false, identity = identity, bytes = null) { open().use { RandomAccessReadBuffer(it) } }
    }
}

/**
 * Why an opened document may not be read here, or null where it may.
 *
 * "Encrypted" is not the line. Most PDFs that carry encryption carry only an
 * owner password: the user password is empty, every viewer opens them without
 * asking, and PDFBox has already opened this one the same way. Refusing all of
 * those refused ordinary reports that anybody could read - a consultancy's
 * PDF, read out of a Slack thread, came back "that pdf is encrypted" to the
 * person who had just opened it. What such a document does restrict is in its
 * permissions, and those are kept: text is taken out only where the author
 * allowed copying it, and a picture of a page is a view, which none forbid.
 * A document that needs a real password never gets here - [PDF_NEEDS_PASSWORD].
 */
fun PDDocument.refusedFor(text: Boolean): String? = when {
    !isEncrypted -> null
    text && !currentAccessPermission.canExtractContent() ->
        "that pdf's author does not allow its text to be copied out, and this keeps to that"
    else -> null
}

/** What a document that will not open without its password is told, rather than "damaged". */
const val PDF_NEEDS_PASSWORD = "that pdf needs a password to open, and this has none"

