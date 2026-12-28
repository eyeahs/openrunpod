package com.openrunpod.data

import com.openrunpod.ui.localized

import com.garmin.fit.Activity
import com.garmin.fit.ActivityMesg
import com.garmin.fit.DateTime
import com.garmin.fit.Decode
import com.garmin.fit.DeveloperDataIdMesg
import com.garmin.fit.DeveloperField
import com.garmin.fit.Event
import com.garmin.fit.EventMesg
import com.garmin.fit.EventType
import com.garmin.fit.FieldDescriptionMesg
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.LapMesg
import com.garmin.fit.LapTrigger
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.SessionTrigger
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.openrunpod.protocol.PodProtocol
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.floor

/** FIT counts cycles per minute on one foot. The app counts both feet. Omit GPS coordinates. */
object SessionFitExporter {
    private data class Heart(
        val elapsedMs: Long,
        val bpm: Int?,
    )

    fun export(dir: File): File {
        val meta =
            File(dir, "meta.txt")
                .takeIf { it.exists() }
                ?.readLines()
                ?.mapNotNull {
                    val split = it.indexOf('=')
                    if (split < 0) null else it.substring(0, split) to it.substring(split + 1)
                }?.toMap()
                .orEmpty()
        val startMs =
            meta["recording_started_at_ms"]?.toLongOrNull() ?: run {
                val format = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { isLenient = false }
                requireNotNull(runCatching { format.parse(dir.name.take(15))?.time }.getOrNull()) { localized("기록 시작 시각을 찾을 수 없습니다.", "Could not determine the recording start time.") }
            }
        val samples = RunningSample.read(dir).ifEmpty { legacySamples(dir) }.sortedBy { it.elapsedMs }
        require(
            samples.all {
                it.elapsedMs >= 0 && it.durationSec.isFinite() && it.durationSec > 0 &&
                    it.strideLengthM.isFinite() && it.strideLengthM > 0 && it.speedMps.isFinite() && it.speedMps > 0 &&
                    it.cadenceSpm.isFinite() && it.cadenceSpm > 0
            },
        ) { localized("러닝 지표에 유효하지 않은 값이 있습니다.", "Invalid running metrics.") }
        val hearts = readHearts(dir).sortedBy { it.elapsedMs }
        val recordedProgram = meta["source"] == TREADMILL_PROGRAM_ACTIVITY_SOURCE &&
            File(dir, "raw.csv").length() > "idx,gx,gy,gz,ax,ay,az\n".length
        require(samples.isNotEmpty() || hearts.any { it.bpm != null } || recordedProgram) {
            localized("내보낼 걸음이나 심박 데이터가 없습니다.", "No strides or heart rate data to export.")
        }
        val measuredEnd = maxOf(samples.lastOrNull()?.elapsedMs ?: 0, hearts.lastOrNull()?.elapsedMs ?: 0)
        val durationMs = maxOf(meta["recording_duration_ms"]?.toLongOrNull() ?: measuredEnd, measuredEnd)
        require(durationMs in 1_000..86_400_000) { localized("기록 시간은 1초~24시간이어야 합니다.", "Recording duration must be between 1 second and 24 hours.") }
        val destination = File(dir, "activity.fit")
        val temp = File.createTempFile("activity-", ".fit", dir)
        try {
            encode(temp, startMs, durationMs, samples, hearts)
            require(temp.inputStream().use { Decode().checkFileIntegrity(it) }) { localized("FIT 파일 무결성 검증에 실패했습니다.", "FIT file integrity check failed.") }
            Files.move(temp.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        return destination
    }

    private fun encode(
        file: File,
        startMs: Long,
        durationMs: Long,
        samples: List<RunningSample>,
        hearts: List<Heart>,
    ) {
        val encoder = FileEncoder(file, Fit.ProtocolVersion.V2_0)
        val start = fitTime(startMs)
        val finish = fitTime(startMs + durationMs)
        val seconds = durationMs / 1000f
        val movementSeconds = samples.sumOf { it.durationSec }
        val averageCycles = if (movementSeconds > 0) samples.sumOf { it.cadenceSpm * it.durationSec } / movementSeconds / 2 else null
        val averageStep =
            samples
                .takeIf { it.isNotEmpty() }
                ?.map { it.stepLengthM * 1000 }
                ?.average()
                ?.toFloat()
        val averageContact =
            samples
                .mapNotNull { it.groundContactMs }
                .takeIf { it.isNotEmpty() }
                ?.average()
                ?.toFloat()
        val recordedHearts = ArrayList<Int>()
        try {
            encoder.write(
                FileIdMesg().apply {
                    type = com.garmin.fit.File.ACTIVITY
                    manufacturer = Manufacturer.DEVELOPMENT
                    product = 1
                    productName = "OpenRunPod"
                    serialNumber = 1L
                    timeCreated = start
                },
            )
            val developer =
                DeveloperDataIdMesg().apply {
                    developerDataIndex = 0
                    applicationVersion = 1
                    "OpenRunPod-FIT-v1".toByteArray(Charsets.US_ASCII).forEachIndexed { index, byte -> setApplicationId(index, byte) }
                }
            encoder.write(developer)
            val fields =
                listOf(
                    "stride_length_m" to "m",
                    "foot_vertical_excursion" to "mm",
                    "foot_vertical_ratio" to "percent",
                    "pace_seconds_per_km" to "s/km",
                    "gct_estimate_ms" to "ms",
                    "footpod_grade_pct" to "percent",
                ).mapIndexed { index, (name, unit) ->
                    FieldDescriptionMesg()
                        .apply {
                            developerDataIndex = 0
                            fieldDefinitionNumber = index.toShort()
                            fitBaseTypeId = Fit.BASE_TYPE_FLOAT32.toShort()
                            setFieldName(0, name)
                            setUnits(0, unit)
                        }.also(encoder::write)
                }
            encoder.write(timer(start, EventType.START))
            var distance = 0.0
            var sampleIndex = 0
            var heartIndex = 0
            var heart: Heart? = null
            var previousEnd = 0L
            val lastSecond = durationMs / 1000
            for (second in 0..lastSecond) {
                val end = if (second == lastSecond) durationMs else second * 1000
                val from = previousEnd
                var coverage = 0.0
                var binDistance = 0.0
                var cadence = 0.0
                val weighted = DoubleArray(5)
                val weights = DoubleArray(5)
                while (sampleIndex < samples.size && samples[sampleIndex].elapsedMs <= from) sampleIndex++
                var index = sampleIndex
                while (index < samples.size) {
                    val sample = samples[index]
                    val begins = sample.elapsedMs - sample.durationSec * 1000
                    if (begins >= end) break
                    val overlap =
                        (minOf(end.toDouble(), sample.elapsedMs.toDouble()) - maxOf(from.toDouble(), begins)).coerceAtLeast(0.0) / 1000.0
                    if (overlap > 0) {
                        coverage += overlap
                        binDistance += sample.strideLengthM * overlap / sample.durationSec
                        cadence += sample.cadenceSpm * overlap
                        listOf(
                            sample.stepLengthM * 1000,
                            sample.groundContactMs,
                            sample.footVerticalM?.times(1000),
                            sample.footVerticalRatioPct,
                            sample.gradePct?.takeIf { it in -327.0..327.0 },
                        ).forEachIndexed { field, value ->
                            if (value != null && value.isFinite()) {
                                weighted[field] += value * overlap
                                weights[field] += overlap
                            }
                        }
                    }
                    index++
                }
                distance += binDistance
                while (heartIndex < hearts.size && hearts[heartIndex].elapsedMs <= end) heart = hearts[heartIndex++]
                val currentHeart = heart?.takeIf { end - it.elapsedMs <= 5000 }?.bpm?.takeIf { it in 1..254 }
                val record =
                    RecordMesg().apply {
                        timestamp = fitTime(startMs + end)
                        setDistance(distance.toFloat())
                        currentHeart?.let { heartRate = it.toShort() }
                        if (coverage > 0) {
                            val speed = binDistance / coverage
                            enhancedSpeed = speed.toFloat()
                            setSpeed(speed.toFloat())
                            val cycles = cadence / coverage / 2.0
                            if (cycles < 255) {
                                setCadence(floor(cycles).toInt().toShort())
                                fractionalCadence = (cycles - floor(cycles)).toFloat()
                            }

                            fun average(field: Int): Float? = if (weights[field] > 0) (weighted[field] / weights[field]).toFloat() else null
                            average(0)?.let { stepLength = it }
                            average(1)?.let { stanceTime = it }
                            val slope = average(4)
                            slope?.let { grade = it }
                            val extra =
                                listOf(
                                    average(0)?.div(500f),
                                    average(2),
                                    average(3),
                                    (1000 / speed).toFloat(),
                                    average(1),
                                    slope,
                                )
                            extra.forEachIndexed { field, value ->
                                if (value != null) addDeveloperField(DeveloperField(fields[field], developer).apply { setValue(value) })
                            }
                        }
                    }
                encoder.write(record)
                previousEnd = end
            }
            encoder.write(timer(finish, EventType.STOP_ALL))
            encoder.write(
                LapMesg().apply {
                    messageIndex = 0
                    timestamp = finish
                    startTime = start
                    event = Event.LAP
                    eventType = EventType.STOP
                    sport = Sport.RUNNING
                    subSport = SubSport.TREADMILL
                    totalElapsedTime = seconds
                    totalTimerTime = seconds
                    totalDistance = distance.toFloat()
                    enhancedAvgSpeed = (distance / seconds).toFloat()
                    lapTrigger = LapTrigger.SESSION_END
                },
            )
            encoder.write(
                SessionMesg().apply {
                    messageIndex = 0
                    timestamp = finish
                    startTime = start
                    event = Event.SESSION
                    eventType = EventType.STOP
                    sport = Sport.RUNNING
                    subSport = SubSport.TREADMILL
                    totalElapsedTime = seconds
                    totalTimerTime = seconds
                    totalDistance = distance.toFloat()
                    enhancedAvgSpeed = (distance / seconds).toFloat()
                    averageCycles?.takeIf { it < 255 }?.let {
                        avgCadence = floor(it).toInt().toShort()
                        avgFractionalCadence = (it - floor(it)).toFloat()
                    }
                    averageStep?.let { avgStepLength = it }
                    averageContact?.let { avgStanceTime = it }
                    if (recordedHearts.isNotEmpty()) {
                        avgHeartRate = recordedHearts.average().toInt().toShort()
                        maxHeartRate = recordedHearts.max().toShort()
                    }
                    firstLapIndex = 0
                    numLaps = 1
                    trigger = SessionTrigger.ACTIVITY_END
                },
            )
            encoder.write(
                ActivityMesg().apply {
                    timestamp = finish
                    totalTimerTime = seconds
                    numSessions = 1
                    type = Activity.MANUAL
                    event = Event.ACTIVITY
                    eventType = EventType.STOP
                },
            )
        } finally {
            encoder.close()
        }
    }

    private fun timer(
        time: DateTime,
        kind: EventType,
    ) = EventMesg().apply {
        timestamp = time
        event = Event.TIMER
        eventType = kind
        eventGroup = 0
    }

    private fun fitTime(epochMs: Long) = DateTime(Date(epochMs))

    private fun readHearts(dir: File): List<Heart> {
        val file = File(dir, "heart_rate.csv")
        if (!file.exists()) return emptyList()
        return file.useLines { lines ->
            lines
                .drop(1)
                .map { line ->
                    val c = line.split(',')
                    require(c.size >= 3) { localized("심박 파일의 형식이 올바르지 않습니다.", "Invalid heart rate file.") }
                    Heart(c[1].toLong(), c[2].toIntOrNull()?.takeIf { c.getOrNull(3) != "false" })
                }.toList()
        }
    }

    /** Export only stride length, cadence and speed for legacy records. Derive time from sample indices. */
    private fun legacySamples(dir: File): List<RunningSample> {
        val strides = StrideCsv.read(dir).map { it.first }
        if (strides.isEmpty()) return emptyList()
        val odr = SessionReplay.estimateOdr(dir).odrHz
        val firstIndex =
            File(dir, "raw.csv").takeIf { it.exists() }?.useLines { lines ->
                lines
                    .drop(1)
                    .firstOrNull()
                    ?.substringBefore(',')
                    ?.toLongOrNull()
            } ?: strides.first().startIndex
        var lastIndex = firstIndex
        var elapsed = 0.0
        return strides.map { stride ->
            elapsed += if (stride.endIndex >= lastIndex) (stride.endIndex - lastIndex) / odr else stride.timeSec
            lastIndex = stride.endIndex
            RunningSample(
                (elapsed * 1000).toLong(),
                stride.timeSec,
                stride.lengthM,
                stride.cadenceSpm,
                stride.zuptSpeed,
                stride.groundContactMs,
            )
        }
    }
}
