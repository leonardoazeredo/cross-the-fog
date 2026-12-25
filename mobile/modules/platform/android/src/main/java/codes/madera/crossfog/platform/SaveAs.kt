package codes.madera.crossfog.platform

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class CopyResult(val size: Long, val head: ByteArray)

/** A document that is open for writing, as [SaveAs.save] needs it. Closing it closes [output]. */
internal interface OpenDocument : Closeable {
  val output: OutputStream

  /** The size of a regular file; null for a pipe or anything else that has none. */
  fun fileSize(): Long?

  /** Cuts a regular file to nothing. */
  fun cut()
}

private class DescriptorDocument(private val descriptor: ParcelFileDescriptor) : OpenDocument {
  override val output = ParcelFileDescriptor.AutoCloseOutputStream(descriptor)

  override fun fileSize() = Os.fstat(descriptor.fileDescriptor).takeIf { OsConstants.S_ISREG(it.st_mode) }?.st_size

  override fun cut() = Os.ftruncate(descriptor.fileDescriptor, 0)

  override fun close() = output.close()
}

/**
 * Streams between app-private files and documents the user picked; nothing backup-sized is held in memory.
 * The seams exist for the tests: the default source length, document size and delete, and report are the real ones.
 */
class SaveAs(
  private val resolver: ContentResolver,
  cacheDir: File,
  private val lengthOf: (File) -> Long = { it.length() },
  private val deleteDocument: (Uri) -> Unit = { deleteAt(resolver, it) },
  private val sizeOf: (Uri) -> Long? = { sizeAt(resolver, it) },
  private val report: (String) -> Unit = { Log.w(TAG, it) },
) {
  private val cacheRoot = cacheDir.canonicalFile

  /**
   * Copies a cache file into the document at `uri` and returns the bytes written. Anything that goes wrong,
   * including a copy whose byte count is not the source's length, is rethrown, and the document deleted as [save] says.
   */
  fun copyToUri(sourcePath: String, uri: Uri): Long =
    save(
      source = {
        val source = inCache(sourcePath)
        val expected = lengthOf(source)
        source.inputStream() to expected
      },
      target = { mode -> resolver.openFileDescriptor(uri, mode)?.let(::DescriptorDocument) },
      targetSize = { sizeOf(uri) },
      delete = { deleteQuietly(uri) },
      report = report,
    )

  /** Copies the document at `uri` into a cache file and returns its size and first bytes; a failed copy deletes the file. */
  fun copyFromUri(uri: Uri, destPath: String): CopyResult {
    val dest = inCache(destPath)
    val input = resolver.openInputStream(uri) ?: throw IOException("cannot open the document")
    try {
      return input.use { source -> dest.outputStream().use { sink -> copy(source, sink) } }
    } catch (e: Exception) {
      dest.delete()
      throw e
    }
  }

  /** The provider's display name for the document, or null when it gives none; a file: URI returns its last path segment. */
  fun displayName(uri: Uri): String? {
    if (uri.scheme == "file") return uri.lastPathSegment
    return resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
      if (it.moveToFirst()) it.getString(0) else null
    }
  }

  // JS hands over paths, so one outside the cache directory is refused rather than trusted.
  private fun inCache(path: String): File {
    val file = File(Uri.parse(path).path ?: path).canonicalFile
    require(file.path.startsWith(cacheRoot.path + File.separator)) { "path is outside the cache directory" }
    return file
  }

  // The copy's own failure is what the caller needs, so a delete that fails is only reported, by class: a
  // message or path could name the user's folder.
  private fun deleteQuietly(uri: Uri) {
    try {
      deleteDocument(uri)
    } catch (e: Exception) {
      report("could not delete a document left by a failed save: ${e.javaClass.simpleName}")
    }
  }

  internal companion object {
    private const val TAG = "SaveAs"
    private fun deleteAt(resolver: ContentResolver, uri: Uri) {
      if (uri.scheme == "file") {
        val file = File(uri.path ?: return)
        if (!file.delete() && file.exists()) throw IOException("the document is still there")
      } else {
        // Older Android versions and providers answer false instead of throwing.
        if (!DocumentsContract.deleteDocument(resolver, uri)) throw IOException("the document is still there")
      }
    }

    private fun sizeAt(resolver: ContentResolver, uri: Uri): Long? {
      if (uri.scheme == "file") return uri.path?.let(::File)?.takeIf { it.isFile }?.length()
      return resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
      }
    }

    /**
     * Writes the source, given with its length, into the target, so that a save over a longer file leaves only the
     * new bytes. The document may be a file that the user chose to replace, so a failure deletes it only once a
     * regular file is open with nothing of it remaining, or when it is known to be empty, which is what the picker has
     * just made: a leftover empty file costs less than a lost one. What is no regular file cannot be looked at or cut,
     * and counts as begun when it opens.
     */
    internal fun save(
      source: () -> Pair<InputStream, Long>,
      target: (mode: String) -> OpenDocument?,
      targetSize: () -> Long?,
      delete: () -> Unit,
      report: (String) -> Unit,
    ): Long {
      var begun = false

      fun knownEmpty() =
        try {
          targetSize() == 0L
        } catch (e: Exception) {
          report("could not tell the size of a document after a failed save: ${e.javaClass.simpleName}")
          false
        }

      try {
        val (input, expected) = source()
        input.use {
          // After the source, so that whatever can fail without the target fails while it is still untouched.
          val written = openForWriting(target).use { document ->
            val size = document.fileSize()
            // Looked at after either mode: "w" does not cut, and a provider can accept "wt" and not cut either.
            if (size != null && size != 0L) document.cut()
            begun = true
            copy(input, document.output).size
          }
          if (written != expected) throw IOException("the copy is not the size of the source")
          return written
        }
      } catch (e: Exception) {
        if (begun || knownEmpty()) delete()
        throw e
      }
    }

    /**
     * "wt" first, then "w" if it is refused. Providers refuse a mode in three ways, which Android carries across
     * processes: UnsupportedOperationException is what `DocumentsProvider.openDocument` asks for,
     * FileNotFoundException is what `ContentProvider.openFile` names for an invalid mode, and
     * IllegalArgumentException is what Android's own mode parser throws. Each can also mean something else; trying
     * "w" then changes nothing, and its own failure ends the save.
     */
    private fun openForWriting(target: (mode: String) -> OpenDocument?): OpenDocument {
      val document =
        try {
          target("wt")
        } catch (e: FileNotFoundException) {
          target("w")
        } catch (e: IllegalArgumentException) {
          target("w")
        } catch (e: UnsupportedOperationException) {
          target("w")
        }
      return document ?: throw IOException("cannot open the document")
    }

    private const val BUFFER_BYTES = 1024 * 1024
    private const val HEAD_BYTES = 16

    fun copy(input: InputStream, output: OutputStream): CopyResult {
      val buffer = ByteArray(BUFFER_BYTES)
      val head = ByteArray(HEAD_BYTES)
      var size = 0L
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        if (size < HEAD_BYTES) buffer.copyInto(head, size.toInt(), 0, minOf(n, HEAD_BYTES - size.toInt()))
        output.write(buffer, 0, n)
        size += n
      }
      return CopyResult(size, head.copyOf(minOf(size, HEAD_BYTES.toLong()).toInt()))
    }
  }
}
