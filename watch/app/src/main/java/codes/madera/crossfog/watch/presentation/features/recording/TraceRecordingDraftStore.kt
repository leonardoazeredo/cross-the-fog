package codes.madera.crossfog.watch.presentation.features.recording

import android.content.Context
import android.util.Log
import codes.madera.crossfog.watch.data.repository.SettingsRepository
import codes.madera.crossfog.watch.link.fsyncDirectory
import codes.madera.crossfog.watch.link.writeFileAtomically
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.mapsforge.core.model.LatLong
import java.io.File
import java.io.IOException
import java.nio.file.Files

private const val DRAFT_NAME = "current.json"

// Neither is a draft's name: a damaged one is never read again, an unread one only once there is no draft.
private const val DAMAGED_PREFIX = "damaged-"
private const val UNREAD_PREFIX = "unread-"

data class TraceRecordingDraftPersistStats(
    val jsonBytesWritten: Int,
    val gpxBytesWritten: Int,
    val pointCount: Int,
)

/**
 * The draft of the running recording, as `current.json`. One that cannot be read is renamed beside it and
 * never deleted, since it may be a walk.
 */
class TraceRecordingDraftStore internal constructor(
    private val draftDir: File,
    private val syncDir: (File) -> Unit = ::fsyncDirectory,
    private val readText: (File) -> String = { it.readText() },
    private val rename: (File, File) -> Boolean = File::renameTo,
    private val log: (String) -> Unit,
) {
    constructor(context: Context) : this(
        draftDir = context.getDir("recording_drafts", Context.MODE_PRIVATE),
        log = { Log.w("TraceRecording", it) },
    )

    private val metadataFile = File(draftDir, DRAFT_NAME)

    // The name writeFileAtomically writes under. A kill can leave it behind; it is never read.
    private val metadataTempFile = File(draftDir, "$DRAFT_NAME.tmp")
    private val legacyGpxFile = File(draftDir, "current.gpx")
    private val legacyGpxTempFile = File(draftDir, "current.gpx.tmp")

    // load() is under it too, so that a recording started while it runs cannot write before it has looked.
    private val lock = Mutex()

    // Set while current.json holds a draft that could not be read and could not be renamed: it stays as it is.
    private var unreadError: Throwable? = null

    suspend fun load(): TraceRecordingDraft? =
        lock.withLock {
            withContext(Dispatchers.IO) {
                val draft =
                    if (Files.notExists(metadataFile.toPath())) takeBackUnread() else loadCurrent()
                draft.also { if (it != null) deleteLegacyGpxArtifacts() }
            }
        }

    private fun loadCurrent(): TraceRecordingDraft? =
        readTwice(metadataFile).getOrElse { error ->
            unreadError = error
            freeDraftName()
            null
        }

    private fun takeBackUnread(): TraceRecordingDraft? {
        val unread = draftDir.listFiles { file -> file.name.startsWith(UNREAD_PREFIX) }.orEmpty().sorted()
        for (file in unread) {
            val draft =
                readTwice(file).getOrElse { error ->
                    if (isDamaged(error)) setAside(file, error) else logFailure("draft_still_unread", error)
                    null
                } ?: continue
            // Only as current.json is it cleared by a save or a discard, so one that stays is not restored:
            // it would come back after it was saved.
            if (rename(file, metadataFile)) return draft
            log("event=draft_take_back_failure")
            return null
        }
        return null
    }

    private fun readTwice(file: File): Result<TraceRecordingDraft> =
        runCatching { readDraft(file) }.recoverCatching { error ->
            logFailure("draft_read_failure", error)
            readDraft(file)
        }

    private fun readDraft(file: File): TraceRecordingDraft =
        with(TraceRecordingDraftJson) {
            JSONObject(readText(file)).toTraceRecordingDraft()
        }

    // Only what the content itself throws. Anything else (I/O, memory) may pass, so the file is read again later.
    private fun isDamaged(error: Throwable): Boolean = error is JSONException || error is IllegalArgumentException

    /** Whether current.json may be written or deleted. */
    private fun freeDraftName(): Boolean {
        val error = unreadError ?: return true
        // One look that failed can have set this with no draft there: then there is nothing to move.
        if (Files.notExists(metadataFile.toPath()) || setAside(metadataFile, error)) unreadError = null
        return unreadError == null
    }

    private fun setAside(
        file: File,
        error: Throwable,
    ): Boolean {
        val prefix = if (isDamaged(error)) DAMAGED_PREFIX else UNREAD_PREFIX
        // A free name each time: a rename would replace one that was set aside before.
        val target =
            generateSequence(1) { it + 1 }
                .map { File(draftDir, "$prefix$it.json") }
                .first { !it.exists() }
        val moved = rename(file, target)
        logFailure(if (moved) "draft_set_aside" else "draft_set_aside_failure", error)
        return moved
    }

    // By class only, since a message can hold the path or a piece of the content.
    private fun logFailure(
        event: String,
        error: Throwable,
    ) = log("event=$event error=${error.javaClass.simpleName}")

    suspend fun save(
        state: TraceRecordingUiState,
        lastUiAction: String?,
    ) = lock.withLock { withContext(Dispatchers.IO) { write(state, lastUiAction) } }

    private fun write(
        state: TraceRecordingUiState,
        lastUiAction: String?,
    ): TraceRecordingDraftPersistStats {
        if (!freeDraftName()) throw IOException("cannot set the unread draft aside")
        val json =
            JSONObject()
                .put("active", state.active)
                .put("paused", state.paused)
                .put("autoPaused", state.autoPaused)
                .put("activityProfile", state.activityProfile)
                .put("trackSmoothingMode", state.trackSmoothingMode)
                .put("distanceSource", state.distanceSource)
                .put("recordingMetadata", state.recordingMetadata?.toJson() ?: JSONObject.NULL)
                .put("startedAtMillis", state.startedAtMillis ?: 0L)
                .put("pausedAtMillis", state.pausedAtMillis ?: 0L)
                .put("accumulatedPausedMillis", state.accumulatedPausedMillis)
                .put("distanceMeters", state.distanceMeters)
                .put("gpsActiveDurationMillis", state.gpsActiveDurationMillis)
                .put("recordingGapCount", state.recordingGapCount)
                .put("recordingMaxGapMillis", state.recordingMaxGapMillis)
                .put("externalRawDistanceUnits", state.externalRawDistanceUnits ?: JSONObject.NULL)
                .put("externalDistanceMeters", state.externalDistanceMeters ?: JSONObject.NULL)
                .put("externalIntegratedDistanceMeters", state.externalIntegratedDistanceMeters ?: JSONObject.NULL)
                .put("stepCount", state.stepCount ?: JSONObject.NULL)
                .put(
                    "heartRateStatistics",
                    state.heartRateStatistics?.let { JSONObject(encodeRecordingHeartRateStatistics(it)) }
                        ?: JSONObject.NULL,
                ).put("lastUiAction", lastUiAction ?: JSONObject.NULL)
                .put(
                    "points",
                    JSONArray().also { array ->
                        state.points.forEach { point ->
                            array.put(point.toJson())
                        }
                    },
                )
        val jsonBytes = json.toString().toByteArray(Charsets.UTF_8)
        writeFileAtomically(draftDir, DRAFT_NAME, jsonBytes, syncDir, rename)
        deleteLegacyGpxArtifacts()
        return TraceRecordingDraftPersistStats(
            jsonBytesWritten = jsonBytes.size,
            gpxBytesWritten = 0,
            pointCount = state.points.size,
        )
    }

    /**
     * A draft that stays is logged and not thrown: it comes back as a running recording at the next start, but
     * no caller can do more about it. By class only, since the message holds the path.
     */
    suspend fun clear(reason: String) {
        lock.withLock {
            withContext(Dispatchers.IO) {
                if (freeDraftName()) {
                    runCatching { Files.deleteIfExists(metadataFile.toPath()) }
                        .onFailure { log("event=draft_clear_failure reason=$reason error=${it.javaClass.simpleName}") }
                }
                metadataTempFile.delete()
                deleteLegacyGpxArtifacts()
            }
        }
    }

    private fun deleteLegacyGpxArtifacts() {
        legacyGpxFile.delete()
        legacyGpxTempFile.delete()
    }
}

private object TraceRecordingDraftJson {
    fun JSONObject.toTraceRecordingDraft(): TraceRecordingDraft =
        TraceRecordingDraft(
            active = optBoolean("active", true),
            paused = optBoolean("paused", false),
            autoPaused = optBoolean("autoPaused", false),
            activityProfile = optionalString("activityProfile"),
            trackSmoothingMode = optionalString("trackSmoothingMode").toRecordingTrackSmoothingMode(),
            distanceSource = optionalString("distanceSource"),
            startedAtMillis = optLong("startedAtMillis", 0L).takeIf { it > 0L },
            pausedAtMillis = optLong("pausedAtMillis", 0L).takeIf { it > 0L },
            accumulatedPausedMillis = optLong("accumulatedPausedMillis", 0L).coerceAtLeast(0L),
            distanceMeters = optDouble("distanceMeters", 0.0).takeIf { it.isFinite() } ?: 0.0,
            gpsActiveDurationMillis = optLong("gpsActiveDurationMillis", 0L).coerceAtLeast(0L),
            recordingGapCount = optInt("recordingGapCount", 0).coerceAtLeast(0),
            recordingMaxGapMillis = optLong("recordingMaxGapMillis", 0L).coerceAtLeast(0L),
            externalRawDistanceUnits = optionalLong("externalRawDistanceUnits"),
            externalDistanceMeters = optionalDouble("externalDistanceMeters"),
            externalIntegratedDistanceMeters = optionalDouble("externalIntegratedDistanceMeters"),
            stepCount = optionalInt("stepCount"),
            lastUiAction = optionalString("lastUiAction"),
            // Every draft has the list, so a file without it is not one and must not pass for an empty walk.
            points = getJSONArray("points").toRecordedTracePoints(),
            recordingMetadata = optJSONObject("recordingMetadata")?.toRecordingCaptureMetadata(),
            heartRateStatistics = decodeRecordingHeartRateStatistics(optJSONObject("heartRateStatistics")?.toString()),
        )

    private fun JSONArray.toRecordedTracePoints(): List<RecordedTracePoint> =
        buildList {
            for (index in 0 until length()) {
                optJSONObject(index)?.toRecordedTracePoint()?.let(::add)
            }
        }

    private fun JSONObject.toRecordedTracePoint(): RecordedTracePoint? {
        val latLong = LatLong(getDouble("lat"), getDouble("lon"))
        val timeMillis = optLong("timeMillis", 0L).takeIf { it > 0L } ?: return null
        val rawAccuracyMeters = optionalFloat("accuracyMeters")
        val accuracyProvenance =
            restoreRecordingAccuracyProvenance(
                rawAccuracyMeters = rawAccuracyMeters,
                effectiveAccuracyMeters = optionalFloat("effectiveAccuracyMeters"),
                accuracyInterpretation = optionalString("accuracyInterpretation"),
            )
        return RecordedTracePoint(
            latLong = latLong,
            elevationMeters = optionalDouble("elevationMeters"),
            timeMillis = timeMillis,
            accuracyMeters = rawAccuracyMeters,
            speedMps = optionalFloat("speedMps"),
            effectiveAccuracyMeters = accuracyProvenance.effectiveAccuracyMeters,
            accuracyInterpretation = accuracyProvenance.interpretation,
            elevationSource = optionalString("elevationSource"),
            heartRateBpm = optionalInt("heartRateBpm"),
            stepCount = optionalInt("stepCount"),
            cadenceSpm = optionalInt("cadenceSpm"),
            powerWatts = optionalInt("powerWatts"),
            barometricPressureHpa = optionalDouble("barometricPressureHpa"),
            startsNewSegment = optBoolean("startsNewSegment", false),
            segmentStartReason = optionalString("segmentStartReason"),
            gapDistanceMeters = optionalDouble("gapDistanceMeters"),
            trajectoryFinalized = optBoolean("trajectoryFinalized", false),
            locationQuality = optJSONObject("locationQuality")?.toRecordedLocationQuality(),
        )
    }
}

internal fun restoreRecordingAccuracyProvenance(
    rawAccuracyMeters: Float?,
    effectiveAccuracyMeters: Float?,
    accuracyInterpretation: String?,
): RecordingAccuracyProvenance =
    RecordingAccuracyProvenance(
        effectiveAccuracyMeters = effectiveAccuracyMeters ?: rawAccuracyMeters,
        interpretation = accuracyInterpretation?.takeIf { it.isNotBlank() } ?: RECORDING_ACCURACY_INTERPRETATION_RAW,
    )

data class TraceRecordingDraft(
    val active: Boolean,
    val paused: Boolean,
    val autoPaused: Boolean,
    val activityProfile: String?,
    val trackSmoothingMode: String,
    val distanceSource: String?,
    val startedAtMillis: Long?,
    val pausedAtMillis: Long?,
    val accumulatedPausedMillis: Long,
    val distanceMeters: Double,
    val gpsActiveDurationMillis: Long,
    val recordingGapCount: Int,
    val recordingMaxGapMillis: Long,
    val externalRawDistanceUnits: Long?,
    val externalDistanceMeters: Double?,
    val externalIntegratedDistanceMeters: Double?,
    val stepCount: Int?,
    val lastUiAction: String?,
    val points: List<RecordedTracePoint>,
    val recordingMetadata: RecordingCaptureMetadata? = null,
    val heartRateStatistics: RecordingHeartRateStatisticsState? = null,
)

private fun RecordedTracePoint.toJson(): JSONObject =
    JSONObject()
        .put("lat", latLong.latitude)
        .put("lon", latLong.longitude)
        .put("elevationMeters", elevationMeters ?: JSONObject.NULL)
        .put("timeMillis", timeMillis)
        .put("accuracyMeters", accuracyMeters ?: JSONObject.NULL)
        .put("speedMps", speedMps ?: JSONObject.NULL)
        .put("effectiveAccuracyMeters", effectiveAccuracyMeters ?: JSONObject.NULL)
        .put("accuracyInterpretation", accuracyInterpretation)
        .put("elevationSource", elevationSource ?: JSONObject.NULL)
        .put("heartRateBpm", heartRateBpm ?: JSONObject.NULL)
        .put("stepCount", stepCount ?: JSONObject.NULL)
        .put("cadenceSpm", cadenceSpm ?: JSONObject.NULL)
        .put("powerWatts", powerWatts ?: JSONObject.NULL)
        .put("barometricPressureHpa", barometricPressureHpa ?: JSONObject.NULL)
        .put("startsNewSegment", startsNewSegment)
        .put("segmentStartReason", segmentStartReason ?: JSONObject.NULL)
        .put("gapDistanceMeters", gapDistanceMeters ?: JSONObject.NULL)
        .put("trajectoryFinalized", trajectoryFinalized)
        .put("locationQuality", locationQuality?.toJson() ?: JSONObject.NULL)

private fun JSONObject.optionalDouble(key: String): Double? =
    if (isNull(key)) {
        null
    } else {
        optDouble(key).takeIf { it.isFinite() }
    }

private fun JSONObject.optionalFloat(key: String): Float? = optionalDouble(key)?.toFloat()

private fun JSONObject.optionalInt(key: String): Int? =
    if (isNull(key)) {
        null
    } else {
        optInt(key).takeIf { it >= 0 }
    }

private fun JSONObject.optionalLong(key: String): Long? =
    if (isNull(key)) {
        null
    } else {
        optLong(key).takeIf { it >= 0L }
    }

internal fun String?.toRecordingTrackSmoothingMode(): String =
    when (this) {
        SettingsRepository.RECORDING_TRACK_SMOOTHING_OFF -> this
        SettingsRepository.RECORDING_TRACK_SMOOTHING_STRONG -> this
        else -> SettingsRepository.DEFAULT_RECORDING_TRACK_SMOOTHING_MODE
    }

private fun JSONObject.optionalString(key: String): String? =
    if (isNull(key)) {
        null
    } else {
        optString(key).takeIf { it.isNotBlank() }
    }
