package codes.madera.crossfog.platform

import java.io.File
import java.io.RandomAccessFile
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The page count in the header of a SQLCipher file. The header is encrypted, so it is read here with
 * the platform's AES rather than by JS, and the key never takes a new path through the page.
 *
 * SQLCipher 4 with its defaults, which is what the app's database uses: 4096-byte pages, each ending in
 * a reserve of a 16-byte IV and a 64-byte HMAC. Page 1 starts with the 16-byte salt where SQLite's header
 * has its magic string, so the first encrypted block holds the header's bytes 16 to 31: the page size
 * (16-17), the file format versions (18-19), the reserved bytes per page (20), the payload fractions
 * (21-23) and the size of the database in pages (28-31).
 */
internal object DatabaseHeader {
  private const val PAGE = 4096
  private const val RESERVE = 80

  /**
   * The size in pages that the header of [firstPage] records, or null when the bytes do not decrypt to
   * a header (another cipher configuration, a wrong key, a damaged first page). The fixed header bytes
   * are what tells a header from noise.
   */
  fun pages(firstPage: ByteArray, key: ByteArray): Long? {
    if (firstPage.size < PAGE) return null
    val cipher = Cipher.getInstance("AES/CBC/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(firstPage, PAGE - RESERVE, 16))
    val h = cipher.doFinal(firstPage, 16, 16)
    fun u(i: Int) = h[i].toInt() and 0xff
    val isHeader = u(0) * 256 + u(1) == PAGE &&
      u(2) == u(3) && (u(2) == 1 || u(2) == 2) &&
      u(4) == RESERVE && u(5) == 64 && u(6) == 32 && u(7) == 32
    if (!isHeader) return null
    val pages = (u(12).toLong() shl 24) or (u(13).toLong() shl 16) or (u(14).toLong() shl 8) or u(15).toLong()
    return pages.takeIf { it > 0 }
  }

  /**
   * Whether [file] holds fewer bytes than the page count in its header says (a copy cut short, at a
   * page boundary or not), or null when the header cannot be read, which is no verdict. A file longer
   * than the header says is not short: pages added since the header was last written still count. With
   * a non-empty `-wal` beside it there is no answer either: a checkpoint writes page 1 before the pages
   * past the old end, so a process killed midway leaves a sound database with a main file shorter than
   * its header.
   */
  fun isShort(file: File, key: ByteArray): Boolean? {
    if (File(file.path + "-wal").length() > 0) return null
    val first = ByteArray(PAGE)
    val size = RandomAccessFile(file, "r").use { f ->
      if (f.length() < PAGE) return null
      f.readFully(first)
      f.length()
    }
    val pages = pages(first, key) ?: return null
    return size < pages * PAGE
  }
}
