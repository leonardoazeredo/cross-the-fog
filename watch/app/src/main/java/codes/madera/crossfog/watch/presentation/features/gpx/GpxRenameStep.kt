package codes.madera.crossfog.watch.presentation.features.gpx

import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.data.repository.GpxFiles
import codes.madera.crossfog.watch.link.UnqueuedWalks
import codes.madera.crossfog.watch.link.bytesIfPresent
import kotlinx.coroutines.flow.first
import java.io.File

/**
 * Puts [gpx] under [newFileName] in place of [sourceFile]; the map's selection and a waiting walk follow it.
 * Names are compared exactly, as the watch's file system does: "walk" and "Walk" are two files. A rename that
 * failed part way can be run again. [read] is replaced by tests, whose files are not on disk.
 */
@Suppress("LongParameterList")
internal suspend fun replaceRenamedGpx(
    sourceFile: File,
    newFileName: String,
    gpx: ByteArray,
    gpxRepository: GpxFiles,
    unqueuedWalks: UnqueuedWalks,
    read: (File) -> ByteArray? = ::bytesIfPresent,
    text: (Int) -> String,
): File {
    val keepsName = newFileName == sourceFile.name
    if (!keepsName && gpxRepository.fileExists(newFileName)) {
        // A file holding exactly these bytes is what an earlier run of this rename wrote.
        val there = runCatching { read(File(sourceFile.parentFile, newFileName)) }.getOrNull()
        if (!there.contentEquals(gpx)) error(text(R.string.gpx_a_gpx_with_that_name_already_exists))
    }
    return unqueuedWalks.renaming(
        fileName = sourceFile.name,
        newFileName = newFileName,
        gpx = gpx,
        write = { gpxRepository.saveGpx(newFileName, gpx) },
    ) {
        val savedFile =
            gpxRepository
                .listGpxFiles()
                .firstOrNull { it.name == newFileName }
                ?: error(text(R.string.gpx_the_renamed_gpx_was_not_found_after_saving))

        val currentActive = gpxRepository.getActiveGpxFiles().first()
        if (sourceFile.path in currentActive || savedFile.absolutePath in currentActive) {
            // The old file is switched off by its delete, so it stays on the map if it cannot be deleted.
            gpxRepository.setActiveGpxFiles(currentActive + savedFile.absolutePath)
        }
        if (!keepsName) gpxRepository.deleteGpxFile(sourceFile.absolutePath)
        savedFile
    }
}
