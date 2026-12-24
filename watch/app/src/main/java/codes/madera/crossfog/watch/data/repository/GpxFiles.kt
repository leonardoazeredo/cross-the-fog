package codes.madera.crossfog.watch.data.repository

import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * What a rename needs of [GpxRepositoryImpl]. An interface so that a test can stand in for the watch's
 * file system, where names that differ only in case are two files; on a Mac they are one.
 */
interface GpxFiles {
    suspend fun listGpxFiles(): List<File>

    suspend fun saveGpx(
        fileName: String,
        gpx: ByteArray,
    )

    suspend fun fileExists(fileName: String): Boolean

    suspend fun deleteGpxFile(path: String)

    fun getActiveGpxFiles(): Flow<Set<String>>

    suspend fun setActiveGpxFiles(paths: Set<String>)
}
