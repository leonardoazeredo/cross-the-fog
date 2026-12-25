package codes.madera.crossfog.platform

import codes.madera.crossfog.link.Ids
import codes.madera.crossfog.link.LedgerStore
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.Spki
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files

/**
 * Replaces `dir/name` with [bytes] in one step: the new content is written and synced under a
 * temporary name, renamed over the old file, and the directory entry is synced, so a crash leaves the
 * old content or the new, never part of either. A step that fails throws. [renamed] runs once the new file
 * has replaced the old one, so a caller of a call that throws can tell which of them is there.
 */
internal fun writeFileAtomically(
  dir: File,
  name: String,
  bytes: ByteArray,
  syncDir: (File) -> Unit,
  // A seam for the test of a file that cannot be written, synced or closed.
  open: (File) -> FileOutputStream = ::FileOutputStream,
  renamed: () -> Unit = {},
) {
  if (!dir.isDirectory) {
    if (!dir.mkdirs()) throw IOException("cannot create the directory")
    syncDir(dir.parentFile!!)
  }
  val tmp = File(dir, "$name.tmp")
  open(tmp).use { out ->
    out.write(bytes)
    out.fd.sync()
  }
  if (!tmp.renameTo(File(dir, name))) throw IOException("cannot rename the file")
  renamed()
  // Every time: the call that made the directory may have failed to sync its entry.
  syncDir(dir.parentFile!!)
  syncDir(dir)
}

/**
 * The one peer this end trusts, as the key hash pairing stored. The hash identifies a public key and
 * is no secret, so the file is plain; a file that is not exactly one hash reads as no pin, which is
 * the safe reading (nothing is trusted). One that cannot be looked up throws and is not "no pin": with no pin a pairing
 * may replace this phone's key.
 */
internal class FilePinStore(private val dir: File, private val syncDir: (File) -> Unit) : PinStore {
  private val file get() = File(dir, StoredNames.LINK_PIN_FILE)

  @Synchronized
  override fun get(): ByteArray? {
    if (Files.notExists(file.toPath())) return null
    val bytes = file.readBytes()
    return if (bytes.size == Spki.HASH_BYTES) bytes else null
  }

  @Synchronized
  override fun put(pin: ByteArray) {
    require(pin.size == Spki.HASH_BYTES) { "a pin is one key hash" }
    writeFileAtomically(dir, StoredNames.LINK_PIN_FILE, pin.copyOf(), syncDir)
  }

  @Synchronized
  override fun clear() {
    // No directory means no pin was ever written, and there is nothing to sync. Not isDirectory or exists():
    // both are also false when the question itself fails, and an unpair must not end well with the pin still there.
    if (Files.notExists(dir.toPath())) return
    if (!file.delete() && !Files.notExists(file.toPath())) throw IOException("cannot delete the pin")
    syncDir(dir)
  }

  @Synchronized
  override fun clearIfStale(keyIsGone: () -> Boolean): Boolean {
    if (!keyIsGone()) return false
    clear()
    return true
  }
}

/** The item ledger's counts, kept as the text the ledger writes (ids and counts only). */
internal class FileLedgerStore(private val dir: File, private val syncDir: (File) -> Unit) : LedgerStore {
  private val file get() = File(dir, StoredNames.LINK_LEDGER_FILE)

  @Synchronized
  override fun read(): String? = if (file.isFile) file.readText(Charsets.UTF_8) else null

  @Synchronized
  override fun write(text: String) = writeFileAtomically(dir, StoredNames.LINK_LEDGER_FILE, text.toByteArray(Charsets.UTF_8), syncDir)
}

/**
 * How many set-asides of each queued route have failed (ids and counts only). Kept apart from the ledger,
 * because a refusal clears the ledger's counts and must not restart this one. A text that is not wholly well
 * formed reads as empty. A write that fails keeps the counts in memory and is made again at the next change
 * or prune, so it does not stop the link; only [clear] throws. Not synchronized: [OutboxRoutes] calls it
 * under its store's monitor.
 */
internal class SetAsideCounts(private val dir: File, private val syncDir: (File) -> Unit) {
  /** The routes the file may hold a count for: after a failed write, more than memory has. */
  private val inFile = mutableSetOf<String>()

  /** The file could not be read, or not even looked up, so it may hold a count for any route. */
  private var unread = false
  private var unwritten = false
  private val counts by lazy { load() }

  fun of(id: String): Int = counts[id] ?: 0

  /** A [count] of zero drops the route's entry. */
  fun set(id: String, count: Int) {
    if (of(id) == count && !unwritten) return
    if (count == 0) counts.remove(id) else counts[id] = count
    saveIfPossible()
  }

  /**
   * Drops [id]'s count and returns what it was, and throws unless no count for it can come back after a
   * restart. A throw leaves the count in memory, to be written at the next change or prune; a restart before
   * that reads whatever the file holds, which is no count when only the sync after the rename failed.
   */
  fun clear(id: String): Int {
    // `counts` first: loading it is what fills `inFile` and `unread`.
    if (id !in counts && id !in inFile && !unread) return 0
    val count = counts.remove(id)
    try {
      save()
    } catch (e: Exception) {
      if (count != null) counts[id] = count
      throw e
    }
    return count ?: 0
  }

  fun keepOnly(ids: Collection<String>) {
    if (counts.keys.retainAll(ids.toSet()) || unwritten) saveIfPossible()
  }

  private fun saveIfPossible() {
    try {
      save()
    } catch (e: Exception) {
      // Kept in memory for this run: a route that always fails must still be given up.
    }
  }

  private fun save() {
    val text = buildString {
      append(HEADER).append('\n')
      for ((id, count) in counts) append(id).append(' ').append(count).append('\n')
    }
    try {
      writeFileAtomically(dir, StoredNames.LINK_SET_ASIDE_FILE, text.toByteArray(Charsets.UTF_8), syncDir)
    } catch (e: Exception) {
      // The failure may be before or after the rename, so the file holds the old counts or these.
      inFile += counts.keys
      unwritten = true
      throw e
    }
    inFile.clear()
    inFile += counts.keys
    unread = false
    unwritten = false
  }

  private fun load(): LinkedHashMap<String, Int> {
    val empty = LinkedHashMap<String, Int>()
    val file = File(dir, StoredNames.LINK_SET_ASIDE_FILE)
    // Not isFile: that is also false when the question itself fails.
    if (Files.notExists(file.toPath())) return empty
    val lines = try {
      file.readText(Charsets.UTF_8).split('\n')
    } catch (e: IOException) {
      unread = true
      return empty
    }
    if (lines.first() != HEADER) return empty
    val loaded = LinkedHashMap<String, Int>()
    for (line in lines.drop(1)) {
      if (line.isEmpty()) continue
      val fields = line.split(' ')
      val count = fields.getOrNull(1)?.toIntOrNull()
      if (fields.size != 2 || !Ids.UUID.matches(fields[0]) || count == null || count < 1) return empty
      loaded[fields[0]] = count
    }
    inFile += loaded.keys
    return loaded
  }

  private companion object {
    const val HEADER = "set-aside1"
  }
}
