package com.openrunpod.pipeline

import com.openrunpod.data.SessionSummary
import com.openrunpod.ml.RAW_WINDOW_SECONDS
import com.openrunpod.ml.MAX_EXERCISE_SPEED_KMH
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

internal data class WarmupSetting(val speedTenths: Int, val gradeTenths: Int)
internal data class WarmupStage(val setting: WarmupSetting, val startSeconds: Int, val durationSeconds: Int)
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
    walkingOnly: Boolean = false,
): List<WarmupStage> {
    require(minutes in (if (walkingOnly) walkingMinutes else adaptiveWarmupMinutes))
    require(strideSpeedTenths == null || strideSpeedTenths in 60..(MAX_EXERCISE_SPEED_KMH * 10).toInt())
    val baseMinutes = minOf(minutes, 15)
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
        var speed = pick(83, 89)
        val initial = pick(5, 10)
        var grade = pick(14, 22)
        add(WarmupSetting(slowWalk, 0))
        add(WarmupSetting(slowWalk, walkingIncline))
        add(WarmupSetting(briskWalk, walkingIncline))
        add(WarmupSetting(briskWalk, initial))
        add(WarmupSetting(walk, initial))
        add(WarmupSetting(jog, initial))
        add(WarmupSetting(jog, grade))
        add(WarmupSetting(speed, grade))
        add(WarmupSetting(speed, pick(26, 38)))
        add(WarmupSetting(speed, grade))
        val speeds = listOf(pick(93, 99), pick(103, 109), pick(113, 119)).iterator()
        val grades = listOf(if (random.nextInt(4) == 0) grade - 1 else pick(6, grade - 1), pick(0, 5)).iterator()
        for (changeSpeed in listOf(true, true, true, false, false).shuffled(random)) {
            if (changeSpeed) speed = speeds.next() else grade = grades.next()
            add(WarmupSetting(speed, grade))
        }
        speed = pick(122, 127)
        add(WarmupSetting(speed, grade))
        val strideSpeed = strideSpeedTenths ?: if (easy) pick(136, 139) else pick(140, 143)
        val leadIn = if (random.nextInt(4) == 0) speed + 1 else pick(130, 134)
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
    val middle = when (baseMinutes) {
        10 -> 32
        12 -> 43
        else -> 57
    }
    val walkingDurations = List(5) { 30 }
    val runDurations = List(11) { middle } + listOf(if (baseMinutes == 15) 40 else 35, 30)
    val baseDurations = walkingDurations + runDurations +
        (baseMinutes * 60 - walkingDurations.sum() - runDurations.sum())
    val extraBlocks = when (minutes) {
        20 -> 3
        30 -> 5
        40 -> 8
        50 -> 11
        else -> 0
    }
    val additions = if (extraBlocks == 0) emptyMap() else {
        val used = settings.toMutableSet()
        var addedLowSpeedBlocks = 0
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
            val accepted = (!lowSpeed || addedLowSpeedBlocks < 2) && used.add(setting)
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
            add(setting to baseDurations[index])
        }
    }
    val durations = blocks.map { it.second }.toMutableList()
    val lowSpeed = blocks.map { (setting, _) -> setting.speedTenths <= LOW_SPEED_LIMIT_TENTHS }
    var lowSpeedSeconds = durations.indices.sumOf { if (lowSpeed[it]) durations[it] else 0 }
    var remaining = minutes * 60 - durations.sum()
    val capacity = durations.indices.filter { it != durations.lastIndex - 1 }
    val lowSpeedCapacity = capacity.filter { lowSpeed[it] }.sumOf { MAX_BLOCK_SECONDS - durations[it] }
    val fasterCapacity = capacity.filterNot { lowSpeed[it] }.sumOf { MAX_BLOCK_SECONDS - durations[it] }
    check(remaining <= fasterCapacity + minOf(lowSpeedCapacity, MAX_LOW_SPEED_SECONDS - lowSpeedSeconds))
    while (remaining > 0) {
        for (index in durations.indices) {
            if (remaining == 0) break
            if (index == durations.lastIndex - 1 || durations[index] >= MAX_BLOCK_SECONDS) continue
            if (lowSpeed[index] && lowSpeedSeconds >= MAX_LOW_SPEED_SECONDS) continue
            durations[index]++
            if (lowSpeed[index]) lowSpeedSeconds++
            remaining--
        }
    }
    var elapsed = 0
    return blocks.zip(durations) { (setting, _), duration ->
        WarmupStage(setting, elapsed, duration).also { elapsed += duration }
    }
}
