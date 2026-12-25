package codes.madera.crossfog.platform

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * A document provider that takes "w" and "r" only, and whose "w" does not cut. Under [PIPE] its "r" is a pipe that ends
 * at once, as `openPipeHelper` leaves one when it could fetch nothing. For [SaveAsTest], which owns the files.
 */
class RefusesWtProvider : ContentProvider() {
  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    if (mode == "r" && uri.pathSegments.first() == PIPE) {
      val (read, write) = ParcelFileDescriptor.createPipe()
      write.close()
      return read
    }
    if (mode != "w" && mode != "r") throw UnsupportedOperationException("only w and r")
    val file = File(context!!.cacheDir, "saveas-test/${uri.lastPathSegment}")
    val access = if (mode == "r") ParcelFileDescriptor.MODE_READ_ONLY else ParcelFileDescriptor.MODE_WRITE_ONLY
    return ParcelFileDescriptor.open(file, access)
  }

  override fun onCreate() = true

  override fun getType(uri: Uri): String? = null

  override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? =
    null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

  override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

  companion object {
    const val AUTHORITY = "codes.madera.crossfog.platform.test.refuseswt"
    const val PIPE = "pipe"
  }
}
