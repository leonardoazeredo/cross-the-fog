package codes.madera.crossfog.watch.link

import android.system.Os
import android.system.OsConstants
import codes.madera.crossfog.link.LedgerStore
import codes.madera.crossfog.link.PinStore
import codes.madera.crossfog.link.Spki
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.file.Files

/**
 * Replaces `dir/name` with [bytes] in one step: the new content is written and synced under a
 * temporary name, renamed over the old file, and the directory entry is synced, so a crash leaves the
 * old content or the new, never part of either. [onRenamed] runs once `name` is the new content,
 * also when the directory sync after it then throws.
 */
internal fun writeFileAtomically(
    dir: File,
    name: String,
    bytes: ByteArray,
    syncDir: (File) -> Unit,
    onRenamed: () -> Unit = {},
) {
    if (!dir.isDirectory) {
        if (!dir.mkdirs()) throw IOException("cannot create the link directory")
        syncDir(dir.parentFile!!)
    }
    val tmp = File(dir, "$name.tmp")
    FileOutputStream(tmp).use { out ->
        out.write(bytes)
        out.fd.sync()
    }
    if (!tmp.renameTo(File(dir, name))) throw IOException("cannot rename the link file")
    onRenamed()
    syncDir(dir)
}

/** Deletes `dir/name` for good. One that is not there is no error; one that may still be there is. */
private fun deleteLinkFile(
    dir: File,
    name: String,
    syncDir: (File) -> Unit,
) {
    // No directory means nothing was ever written, and there is nothing to sync. Not isDirectory or exists(): both are
    // also false when the question itself fails, and an unpair must not end well with the pin still there.
    if (Files.notExists(dir.toPath())) return
    val file = File(dir, name)
    if (!file.delete() && !Files.notExists(file.toPath())) throw IOException("cannot delete the link file")
    syncDir(dir)
}

/** Flushes a directory's entries; a rename is not durable until this runs. */
internal fun fsyncDirectory(dir: File) {
    val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
    try {
        Os.fsync(fd)
    } finally {
        Os.close(fd)
    }
}

/**
 * The one phone this watch trusts, as the key hash pairing stored. The hash identifies a public key
 * and is no secret, so the file is plain; a file that is not exactly one hash reads as no pin, which
 * is the safe reading (nothing is trusted). One that cannot be looked up throws and is not "no pin": with
 * no pin a pairing may replace this watch's key.
 */
internal class FilePinStore(
    private val dir: File,
    private val syncDir: (File) -> Unit,
) : PinStore {
    private val file get() = File(dir, WatchLinkNames.PIN_FILE)

    @Synchronized
    override fun get(): ByteArray? {
        if (Files.notExists(file.toPath())) return null
        val bytes = file.readBytes()
        return if (bytes.size == Spki.HASH_BYTES) bytes else null
    }

    @Synchronized
    override fun put(pin: ByteArray) {
        require(pin.size == Spki.HASH_BYTES) { "a pin is one key hash" }
        writeFileAtomically(dir, WatchLinkNames.PIN_FILE, pin.copyOf(), syncDir)
    }

    @Synchronized
    override fun clear() = deleteLinkFile(dir, WatchLinkNames.PIN_FILE, syncDir)

    @Synchronized
    override fun clearIfStale(keyIsGone: () -> Boolean): Boolean {
        if (!keyIsGone()) return false
        clear()
        return true
    }
}

/** The item ledger's counts, kept as the text the ledger writes (ids and counts only). */
internal class FileLedgerStore(
    private val dir: File,
    private val syncDir: (File) -> Unit,
) : LedgerStore {
    private val file get() = File(dir, WatchLinkNames.LEDGER_FILE)

    @Synchronized
    override fun read(): String? = if (file.isFile) file.readText(Charsets.UTF_8) else null

    @Synchronized
    override fun write(text: String) = writeFileAtomically(dir, WatchLinkNames.LEDGER_FILE, text.toByteArray(Charsets.UTF_8), syncDir)
}

/**
 * The last address the phone answered on, as four bytes and two for the port, so that no name is ever looked up. It
 * only saves a search: a file that cannot be read, or is not exactly one address, reads as none, and the next [put]
 * replaces it or throws.
 *
 * @param dir asked for at each use, as getting it touches the disk.
 */
internal class FileAddressStore(
    private val dir: () -> File,
    private val syncDir: (File) -> Unit,
) : AddressStore {
    override fun get(): InetSocketAddress? {
        val bytes =
            try {
                bytesIfPresent(File(dir(), WatchLinkNames.ADDRESS_FILE))
            } catch (ignored: IOException) {
                null
            }
        if (bytes?.size != IP_BYTES + Short.SIZE_BYTES) return null
        val port = ByteBuffer.wrap(bytes).getShort(IP_BYTES).toInt() and 0xFFFF
        return InetSocketAddress(InetAddress.getByAddress(bytes.copyOf(IP_BYTES)), port)
    }

    override fun put(address: InetSocketAddress) {
        val ip = requireNotNull(address.address as? Inet4Address) { "not an IPv4 address" }
        val bytes = ByteBuffer.allocate(IP_BYTES + Short.SIZE_BYTES).put(ip.address).putShort(address.port.toShort())
        writeFileAtomically(dir(), WatchLinkNames.ADDRESS_FILE, bytes.array(), syncDir)
    }

    override fun clear() = deleteLinkFile(dir(), WatchLinkNames.ADDRESS_FILE, syncDir)

    private companion object {
        const val IP_BYTES = 4
    }
}
