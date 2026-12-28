package com.openrunpod.intervals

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
import com.garmin.fit.Intensity
import com.garmin.fit.LapMesg
import com.garmin.fit.LapTrigger
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.SessionTrigger
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import com.garmin.fit.WorkoutMesg
import com.garmin.fit.WorkoutStepMesg
import com.garmin.fit.WktStepDuration
import com.garmin.fit.WktStepTarget
import java.io.File
import java.util.Date
import com.openrunpod.data.STAIR_STEPPER
import kotlin.math.floor
import kotlin.math.roundToInt

/** Writes the live one-foot cadence (rpm), slope (%) and speed (m/s) as native FIT fields. */
internal fun RecordedIntervalsRun.writeFit(file: File) {
    fun time(elapsed: Long) = DateTime(Date(startedAtMs + elapsed))
    val stairs = workout.sport == STAIR_STEPPER
    val activitySport = if (stairs) Sport.FITNESS_EQUIPMENT else Sport.RUNNING
    val activitySubSport = if (stairs) SubSport.STAIR_CLIMBING else SubSport.TREADMILL
    val start = time(0)
    val finish = time(elapsedMs)
    val seconds = elapsedMs / 1000f
    val encoder = FileEncoder(file, Fit.ProtocolVersion.V2_0)
    fun timer(at: DateTime, type: EventType) = encoder.write(EventMesg().apply {
        timestamp = at
        event = Event.TIMER
        eventType = type
        eventGroup = 0
    })
    try {
        encoder.write(FileIdMesg().apply {
            type = com.garmin.fit.File.ACTIVITY
            manufacturer = Manufacturer.DEVELOPMENT
            product = 1
            productName = "OpenRunPod"
            serialNumber = 1L
            timeCreated = start
        })
        val developer = DeveloperDataIdMesg().apply {
            developerDataIndex = 0
            applicationVersion = 1
            "OpenRunPod-FIT-v1".toByteArray(Charsets.US_ASCII).forEachIndexed { index, byte -> setApplicationId(index, byte) }
        }
        encoder.write(developer)
        val footpodGrade = FieldDescriptionMesg().apply {
            developerDataIndex = 0
            fieldDefinitionNumber = 5
            fitBaseTypeId = Fit.BASE_TYPE_FLOAT32.toShort()
            setFieldName(0, "footpod_grade_pct")
            setUnits(0, "percent")
        }
        val stairDirection = if (stairs) FieldDescriptionMesg().apply {
            developerDataIndex = 0
            fieldDefinitionNumber = 6
            fitBaseTypeId = Fit.BASE_TYPE_UINT8.toShort()
            setFieldName(0, "footpod_stair_direction")
        }.also(encoder::write) else null
        if (!stairs) encoder.write(footpodGrade)
        if (workout.planned) {
            encoder.write(WorkoutMesg().apply {
                sport = activitySport
                subSport = activitySubSport
                wktName = workout.name
                numValidSteps = workout.steps.size
            })
            workout.steps.forEachIndexed { index, step ->
                encoder.write(WorkoutStepMesg().apply {
                    messageIndex = index
                    wktStepName = step.title
                    intensity = if (step.recovery) Intensity.RECOVERY else Intensity.ACTIVE
                    targetType = WktStepTarget.OPEN
                    targetValue = 0L
                    when {
                        step.distanceM != null -> {
                            durationType = WktStepDuration.DISTANCE
                            durationDistance = step.distanceM.toFloat()
                        }
                        step.durationMs != null -> {
                            durationType = WktStepDuration.TIME
                            durationTime = step.durationMs / 1000f
                        }
                        else -> {
                            durationType = WktStepDuration.OPEN
                            durationValue = 0L
                        }
                    }
                })
            }
        }
        timer(start, EventType.START)
        if (workout.planned && points.firstOrNull()?.let { (startedAtMs + it.elapsedMs) / 1000 != startedAtMs / 1000 } == true) {
            encoder.write(RecordMesg().apply {
                timestamp = start
                setDistance(0f)
            })
        }
        // FIT timestamps have one-second precision. Align selection to the actual FIT timestamps.
        var pointIndex = 0
        laps.forEachIndexed { index, lap ->
            while (pointIndex < points.size && points[pointIndex].elapsedMs <= lap.endMs) {
                val point = points[pointIndex++]
                val next = points.getOrNull(pointIndex)
                if (next != null && (startedAtMs + next.elapsedMs) / 1000 == (startedAtMs + point.elapsedMs) / 1000) continue
                encoder.write(RecordMesg().apply {
                    timestamp = time(point.elapsedMs)
                    if (!stairs) setDistance(point.distanceM.toFloat())
                    point.reading.stairDirection?.let { direction ->
                        if (stairDirection != null) {
                            addDeveloperField(DeveloperField(stairDirection, developer).apply { setValue(direction) })
                        }
                    }
                    point.reading.speedMps?.toFloat()?.let { speed ->
                        setSpeed(speed)
                        enhancedSpeed = speed
                    }
                    point.reading.gradePct?.toFloat()?.let { slope ->
                        grade = slope
                        addDeveloperField(DeveloperField(footpodGrade, developer).apply { setValue(slope) })
                    }
                    point.reading.cadenceRpm?.let { rpm ->
                        val whole = floor(rpm)
                        setCadence(whole.toInt().toShort())
                        fractionalCadence = (rpm - whole).toFloat()
                    }
                    point.reading.heartRate?.let { heartRate = it.toShort() }
                })
            }
            encoder.write(LapMesg().apply {
                messageIndex = index
                if (workout.planned) wktStepIndex = lap.stepIndex
                timestamp = time(lap.endMs)
                startTime = time(lap.startMs)
                event = Event.LAP
                eventType = EventType.STOP
                sport = activitySport
                subSport = activitySubSport
                intensity = if (lap.recovery) Intensity.RECOVERY else Intensity.ACTIVE
                totalElapsedTime = (lap.endMs - lap.startMs) / 1000f
                totalTimerTime = totalElapsedTime
                if (!stairs) totalDistance = lap.distanceM.toFloat()
                lapTrigger = if (index == laps.lastIndex) LapTrigger.SESSION_END else LapTrigger.MANUAL
            })
        }
        timer(finish, EventType.STOP_ALL)
        encoder.write(SessionMesg().apply {
            messageIndex = 0
            timestamp = finish
            startTime = start
            event = Event.SESSION
            eventType = EventType.STOP
            sport = activitySport
            subSport = activitySubSport
            totalElapsedTime = seconds
            totalTimerTime = seconds
            if (!stairs) totalDistance = distanceM.toFloat()
            elevation?.ascentM?.let { totalAscent = it.roundToInt().coerceAtMost(65_534) }
            elevation?.descentM?.let { totalDescent = it.roundToInt().coerceAtMost(65_534) }
            if (distanceM > 0) enhancedAvgSpeed = (distanceM / seconds).toFloat()
            firstLapIndex = 0
            numLaps = laps.size
            trigger = SessionTrigger.ACTIVITY_END
        })
        encoder.write(ActivityMesg().apply {
            timestamp = finish
            totalTimerTime = seconds
            numSessions = 1
            type = Activity.MANUAL
            event = Event.ACTIVITY
            eventType = EventType.STOP
        })
    } finally {
        encoder.close()
    }
    require(file.inputStream().use { Decode().checkFileIntegrity(it) }) { localized("FIT 파일을 검증하지 못했습니다.", "Unable to verify the FIT file.") }
}
