package codes.madera.crossfog.watch.presentation.features.gpx

import codes.madera.crossfog.watch.R
import codes.madera.crossfog.watch.data.repository.GpxFiles
import codes.madera.crossfog.watch.link.UnqueuedWalks
import kotlinx.coroutines.flow.first
import java.io.File

/**
 * Puts [gpx] under [newFileName] in place of [sourceFile]; the map's selection and a waiting walk follow it.
 * Names are compared exactly, as the watch's file system does: "walk" and "Walk" are two files.
 */
@Suppress("LongParameterList")
internal suspend fun replaceRenamedGpx(
    sourceFile: File,
    newFileName: String,
    gpx: ByteArray,
    gpxRepository: GpxFiles,
    unqueuedWalks: UnqueuedWalks,
    text: (Int) -> String,
): File {
    val keepsName = newFileName == sourceFile.name
    if (!keepsName && gpxRepository.fileExists(newFileName)) {
        error(text(R.string.gpx_a_gpx_with_that_name_already_exists))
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
            gpxRepository.setActiveGpxFiles((currentActive - sourceFile.path) + savedFile.absolutePath)
        }
        if (!keepsName) gpxRepository.deleteGpxFile(sourceFile.absolutePath)
        savedFile
    }
}
