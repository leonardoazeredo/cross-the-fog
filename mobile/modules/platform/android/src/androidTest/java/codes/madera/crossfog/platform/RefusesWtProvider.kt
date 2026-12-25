package codes.madera.crossfog.platform

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/** A document provider that takes "w" only, and whose "w" does not cut. For [SaveAsTest], which owns the files. */
class RefusesWtProvider : ContentProvider() {
  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    if (mode != "w") throw UnsupportedOperationException("only w")
    val file = File(context!!.cacheDir, "saveas-test/${uri.lastPathSegment}")
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)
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
  }
}
