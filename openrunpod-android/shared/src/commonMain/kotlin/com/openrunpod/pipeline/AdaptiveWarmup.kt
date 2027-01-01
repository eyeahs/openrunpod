package com.openrunpod.pipeline

import com.openrunpod.data.SessionSummary
import com.openrunpod.ml.RAW_WINDOW_SECONDS
import com.openrunpod.ml.MAX_EXERCISE_SPEED_KMH
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

internal data class WarmupSetting(val speedTenths: Int, val gradeTenths: Int)
internal data class WarmupStage(
    val setting: WarmupSetting, val startSeconds: Int, val durationSeconds: Int,
    val isStride: Boolean = false,
)
internal val runningTargetRange = 80..120
internal const val DEFAULT_RUNNING_TARGET = 90
internal const val MAX_RUNNING_STRIDES = 5
internal fun maxRunningStrides(minutes: Int) = if (minutes == 10) 4 else MAX_RUNNING_STRIDES
internal data class RunningProgramOptions(
    val targetTenths: Int = DEFAULT_RUNNING_TARGET,
    val strideCount: Int = 1,
    val includeStrides: Boolean = false,
    val strideSpeedTenths: Int? = null,
    val easy: Boolean = true,
)
internal data class WarmupObservation(val session: String, val setting: WarmupSetting, val usableSeconds: Int)

internal fun warmupObservations(records: List<SessionSummary>): List<WarmupObservation> =
    records.sortedBy { it.id }.flatMap { record ->
        treadmillCoverage(listOf(record)).map { capture ->
            WarmupObservation(
                record.gradeCaptureId ?: record.id.substringBefore("_ml_"),
                WarmupSetting((capture.case.speed * 10).roundToInt(), (capture.case.grade * 10).roundToInt()),
                capture.windows * RAW_WINDOW_SECONDS,
            )
        }
    }

internal val adaptiveWarmupMinutes = listOf(10, 12, 15, 20, 30, 40, 50)
internal val walkingMinutes = adaptiveWarmupMinutes.filter { it < 15 }
private const val MAX_BLOCK_SECONDS = 120
private const val LOW_SPEED_LIMIT_TENTHS = 70
private const val MAX_LOW_SPEED_SECONDS = 6 * 60

internal fun adaptiveWarmup(
    minutes: Int, easy: Boolean, seed: Int, history: List<WarmupObservation>, strideSpeedTenths: Int? = null,
    walkingOnly: Boolean = false, targetSpeedTenths: Int? = null, strideCount: Int = 1,
): List<WarmupStage> {
    require(minutes in (if (walkingOnly) walkingMinutes else adaptiveWarmupMinutes))
    require(strideSpeedTenths == null || strideSpeedTenths in 60..(MAX_EXERCISE_SPEED_KMH * 10).toInt())
    require(targetSpeedTenths == null || targetSpeedTenths in runningTargetRange)
    require(strideCount in 0..maxRunningStrides(minutes))
    val random = Random(seed)
    val usable = history.filter { it.usableSeconds > 0 }
    val recent = usable.groupBy { it.session }.values.toList().takeLast(3)
        .map { session -> session.map { it.setting }.toSet() }
    val coverage = mutableMapOf<WarmupSetting, Int>()
    for ((_, setting, seconds) in usable) {
        for (speed in setting.speedTenths - 2..setting.speedTenths + 2) {
            for (grade in setting.gradeTenths - 2..setting.gradeTenths + 2) {
                val neighbor = WarmupSetting(speed, grade)
                coverage[neighbor] = (coverage[neighbor] ?: 0) + seconds
            }
        }
    }
    fun pick(low: Int, high: Int) = random.nextInt(low, high + 1)
    fun candidate(): List<WarmupSetting> = buildList {
        val slowWalk = pick(30, 39)
        val briskWalk = pick(40, 50)
        val walkingIncline = pick(20, 38)
        val walk = pick(52, 59)
        if (walkingOnly) {
            var speed = slowWalk
            var grade = 0
            add(WarmupSetting(speed, grade))
            repeat(minutes - 1) {
                grade = if (grade <= 10) pick(20, 38) else pick(0, 10)
                add(WarmupSetting(speed, grade))
                val next = if (speed < 45) pick(45, 59) else pick(30, 44)
                speed = next
                add(WarmupSetting(speed, grade))
            }
            add(WarmupSetting(speed, if (grade == 0) 5 else 0))
            return@buildList
        }
        val jog = pick(72, 78)
        var speed = targetSpeedTenths ?: pick(83, 89)
        val initial = pick(5, 10)
        // Up to three further speed changes may reach 12 km/h before the next grade change.
        val shallowGrade = speed >= 117
        var grade = if (shallowGrade) pick(2, 4) else pick(14, 22)
        add(WarmupSetting(slowWalk, 0))
        add(WarmupSetting(slowWalk, walkingIncline))
        add(WarmupSetting(briskWalk, walkingIncline))
        add(WarmupSetting(briskWalk, initial))
        add(WarmupSetting(walk, initial))
        add(WarmupSetting(jog, initial))
        add(WarmupSetting(jog, grade))
        add(WarmupSetting(speed, grade))
        add(WarmupSetting(speed, if (shallowGrade) 5 else pick(26, 38)))
        add(WarmupSetting(speed, grade))
        // Reserve a lead-in and one 30-second recovery for every stride.
        val available = minutes * 2 - size - 1 - 2 * maxOf(1, strideCount)
        val middleSteps = minOf(5, available)
        val speedSteps = minOf(3, middleSteps - 1)
        val gradeSteps = middleSteps - speedSteps
        val speeds = List(speedSteps) { i ->
            val low = maxOf(93 + 10 * i, speed + i + 1)
            pick(low, maxOf(low, 99 + 10 * i))
        }.iterator()
        val grades = if (gradeSteps == 1) listOf(if (grade < 5) 0 else pick(0, 5)) else listOf(
            if (grade < 7 || random.nextInt(4) == 0) grade - 1 else pick(6, grade - 1),
            if (grade < 7) 0 else pick(0, 5),
        )
        val nextGrades = grades.iterator()
        for (changeSpeed in (List(speedSteps) { true } + List(gradeSteps) { false }).shuffled(random)) {
            if (changeSpeed) speed = speeds.next() else grade = nextGrades.next()
            add(WarmupSetting(speed, grade))
        }
        if (available > middleSteps) {
            speed = pick(maxOf(122, speed + 1), 127)
            add(WarmupSetting(speed, grade))
        }
        val strideSpeed = strideSpeedTenths ?: if (easy) pick(136, 139) else pick(140, 143)
        val leadIn = if (speed >= 122 && random.nextInt(4) == 0) speed + 1 else pick(130, 134)
        add(WarmupSetting(if (leadIn == strideSpeed) leadIn + 1 else leadIn, grade))
        add(WarmupSetting(strideSpeed, grade))
        val recovery = pick(104, 116)
        add(WarmupSetting(if (recovery == strideSpeed) recovery + 1 else recovery, grade))
    }
    val settings = List(400) { candidate() }.maxBy { plan ->
        val score = plan.sumOf { 1 / sqrt(1 + (coverage[it] ?: 0) / 60.0) - 0.4 * recent.count { session -> it in session } }
        score + 0.2 * plan.map { it.speedTenths / 5 to it.gradeTenths / 5 }.distinct().size
    }
    if (walkingOnly) {
        return settings.mapIndexed { index, setting -> WarmupStage(setting, index * 30, 30) }
    }
    val extraBlocks = when (minutes) {
        20 -> 3
        30 -> 5
        40 -> 8
        50 -> 11
        else -> 0
    }
    val additions = if (extraBlocks == 0) emptyMap() else {
        val used = settings.toMutableSet()
        val speedCounts = settings.groupingBy { it.speedTenths }.eachCount().toMutableMap()
        var addedLowSpeedBlocks = 0
        val lowSpeedReserve = if (strideCount > 0 && settings[settings.lastIndex - 1].speedTenths <= LOW_SPEED_LIMIT_TENTHS) {
            strideCount * 30
        } else 0
        val lowSpeedLimit = minOf(2, (MAX_LOW_SPEED_SECONDS - 5 * 30 - lowSpeedReserve) / 65)
        (1..settings.lastIndex - 2).flatMap { index ->
            val from = settings[index - 1]
            val to = settings[index]
            val distance = maxOf(kotlin.math.abs(to.speedTenths - from.speedTenths),
                kotlin.math.abs(to.gradeTenths - from.gradeTenths))
            (1 until distance).map { step ->
                index to WarmupSetting(
                    from.speedTenths + (to.speedTenths - from.speedTenths) * step / distance,
                    from.gradeTenths + (to.gradeTenths - from.gradeTenths) * step / distance,
                )
            }
        }.sortedWith(compareBy(
            { coverage[it.second] ?: 0 },
            { (index, target) ->
                val from = settings[index - 1]
                val to = settings[index]
                kotlin.math.abs(2 * target.speedTenths - from.speedTenths - to.speedTenths) +
                    kotlin.math.abs(2 * target.gradeTenths - from.gradeTenths - to.gradeTenths)
            },
        )).asSequence().filter { (_, setting) ->
            val lowSpeed = setting.speedTenths <= LOW_SPEED_LIMIT_TENTHS
            // Avoid concentrating extra incline samples at one speed for longer than the target.
            val speed = setting.speedTenths
            val hasRoom = targetSpeedTenths == null || speed == targetSpeedTenths || (speedCounts[speed] ?: 0) < 3
            val accepted = hasRoom && (!lowSpeed || addedLowSpeedBlocks < lowSpeedLimit) && used.add(setting)
            if (accepted) speedCounts[speed] = (speedCounts[speed] ?: 0) + 1
            if (accepted && lowSpeed) addedLowSpeedBlocks++
            accepted
        }.take(extraBlocks).toList().groupBy({ it.first }, { it.second })
    }
    val blocks = buildList {
        for ((index, setting) in settings.withIndex()) {
            val from = settings.getOrNull(index - 1)
            for (extra in additions[index].orEmpty().sortedBy {
                kotlin.math.abs(it.speedTenths - checkNotNull(from).speedTenths) +
                    kotlin.math.abs(it.gradeTenths - from.gradeTenths)
            }) add(extra to 65)
            if (index == settings.lastIndex - 1) {
                repeat(maxOf(1, strideCount)) { repetition ->
                    if (repetition > 0) add(settings.last() to 30)
                    add((if (strideCount == 0) settings[index - 1] else setting) to 30)
                }
            } else add(setting to 30)
        }
    }
    val durations = blocks.map { it.second }.toMutableList()
    val lowSpeed = blocks.map { (setting, _) -> setting.speedTenths <= LOW_SPEED_LIMIT_TENTHS }
    var lowSpeedSeconds = durations.indices.sumOf { if (lowSpeed[it]) durations[it] else 0 }
    var remaining = minutes * 60 - durations.sum()
    val strideStart = blocks.size - 2 * maxOf(1, strideCount)
    val capacity = durations.indices.filter { it < strideStart || it == durations.lastIndex }
    if (targetSpeedTenths != null) {
        val targetBlocks = capacity.filter { it < strideStart && blocks[it].first.speedTenths == targetSpeedTenths && durations[it] == 30 }
        // Give the main running speed the longest holds while retaining the other training conditions.
        val targetSeconds = minOf(remaining, targetBlocks.size * (MAX_BLOCK_SECONDS - 30))
        repeat(targetSeconds) { durations[targetBlocks[it % targetBlocks.size]]++ }
        remaining -= targetSeconds
    }
    val lowSpeedCapacity = capacity.filter { lowSpeed[it] }.sumOf { MAX_BLOCK_SECONDS - durations[it] }
    val fasterCapacity = capacity.filterNot { lowSpeed[it] }.sumOf { MAX_BLOCK_SECONDS - durations[it] }
    check(remaining <= fasterCapacity + minOf(lowSpeedCapacity, MAX_LOW_SPEED_SECONDS - lowSpeedSeconds))
    while (remaining > 0) {
        for (index in durations.indices) {
            if (remaining == 0) break
            if (index !in capacity || durations[index] >= MAX_BLOCK_SECONDS) continue
            if (lowSpeed[index] && lowSpeedSeconds >= MAX_LOW_SPEED_SECONDS) continue
            durations[index]++
            if (lowSpeed[index]) lowSpeedSeconds++
            remaining--
        }
    }
    var elapsed = 0
    return blocks.mapIndexed { index, (setting, _) ->
        val duration = durations[index]
        val isStride = strideCount > 0 && index >= strideStart && (index - strideStart) % 2 == 0
        WarmupStage(setting, elapsed, duration, isStride).also { elapsed += duration }
    }
}
