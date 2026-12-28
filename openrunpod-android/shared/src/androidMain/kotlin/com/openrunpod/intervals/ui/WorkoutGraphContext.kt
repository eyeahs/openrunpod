package com.openrunpod.intervals.ui

import kotlin.math.abs

internal fun List<RoutineBlock>.withRunningGraphContext(
    description: String?,
    name: String,
): List<RoutineBlock> {
    val contexts = runningTargetContextSequence(description, size)
    if (contexts.size == size) {
        return mapIndexed { index, block ->
            val context = contexts[index]
            if (context.isBlank() || block.targetText.contains(context, ignoreCase = true)) {
                block
            } else {
                block.copy(targetText = listOf(block.targetText, context).filter { it.isNotBlank() }.joinToString(" · "))
            }
        }
    }

    val context = listOf(description.orEmpty(), name)
        .firstNotNullOfOrNull { it.runningPaceOrSpeedContext() }
        ?: return this
    val hasExplicitTargets = any { it.targetText.isNotBlank() }
    val contextSpeedKmh = context.runningContextSpeedKmh()
    return map { block ->
        val blockSpeedKmh = block.graphTargetSpeedKmh()
        val shouldApply = if (hasExplicitTargets) {
            block.targetText.isNotBlank()
        } else {
            !block.isRecovery
        }
        val shouldAppendContext = when {
            !shouldApply -> false
            block.targetText.contains(context, ignoreCase = true) -> false
            blockSpeedKmh == null -> true
            contextSpeedKmh == null -> false
            else -> abs(blockSpeedKmh - contextSpeedKmh) <= 0.25f
        }
        if (shouldAppendContext) {
            block.copy(targetText = listOf(block.targetText, context).filter { it.isNotBlank() }.joinToString(" · "))
        } else {
            block
        }
    }
}

private fun String.runningContextSpeedKmh(): Float? {
    return RoutineBlock(
        index = -1,
        title = "",
        kind = "",
        targetText = this,
        durationSeconds = 0,
        startSecond = 0,
        endSecond = 0,
        isRecovery = false
    ).graphTargetSpeedKmh()
}

internal fun String.runningPaceOrSpeedContext(): String? {
    val paceMatch = Regex("""\d{1,2}:\d{2}\s*(?:/km|pace)?""", RegexOption.IGNORE_CASE).find(this)
    val speedMatch = Regex("""\d+(?:\.\d+)?\s*km\s*/?\s*h""", RegexOption.IGNORE_CASE).find(this)
    val match = speedMatch ?: paceMatch ?: return null
    val segment = runningContextSegment(match.range.first, match.range.last + 1)
    return if (Regex("""\d+(?:\.\d+)?\s*%""").containsMatchIn(segment)) {
        segment
    } else {
        match.value.trim()
    }
}

private fun String.runningContextSegment(matchStart: Int, matchEnd: Int): String {
    val startDelimiters = listOf(
        lastIndexOf('\n', startIndex = matchStart.coerceAtLeast(0)),
        lastIndexOf(';', startIndex = matchStart.coerceAtLeast(0)),
        lastIndexOf('·', startIndex = matchStart.coerceAtLeast(0)),
        lastIndexOf('(', startIndex = matchStart.coerceAtLeast(0))
    )
    val endDelimiters = listOf(
        indexOf('\n', startIndex = matchEnd.coerceAtMost(length)),
        indexOf(';', startIndex = matchEnd.coerceAtMost(length)),
        indexOf('·', startIndex = matchEnd.coerceAtMost(length)),
        indexOf(')', startIndex = matchEnd.coerceAtMost(length))
    ).filter { it >= 0 }
    val start = ((startDelimiters.maxOrNull() ?: -1) + 1).coerceIn(0, length)
    val end = (endDelimiters.minOrNull() ?: length).coerceIn(start, length)
    return substring(start, end).trim()
}

internal fun runningTargetContextSequence(description: String?, blockCount: Int): List<String> {
    if (description.isNullOrBlank() || blockCount <= 0) return emptyList()

    val lines = description.lineSequence().toList()
    val contexts = mutableListOf<String>()
    var index = 0
    while (index < lines.size) {
        val repeatCount = lines[index].runningRepeatCount()
        if (repeatCount != null) {
            index += 1
            val group = mutableListOf<String>()
            while (index < lines.size) {
                val line = lines[index]
                if (line.runningRepeatCount() != null || line.isWorkoutSectionHeader()) break
                val stepContext = line.runningStepContext()
                if (stepContext != null) {
                    group += stepContext
                    index += 1
                    continue
                }
                if (group.isNotEmpty() && line.isBlank()) break
                index += 1
            }
            if (repeatCount > 0 && group.isNotEmpty()) {
                if (repeatCount > (blockCount - contexts.size) / group.size) return emptyList()
                repeat(repeatCount) { contexts += group }
            }
            continue
        }

        lines[index].runningStepContext()?.let { contexts += it }
        index += 1
    }
    return contexts.takeIf { it.size == blockCount }.orEmpty()
}

private fun String.runningRepeatCount(): Int? {
    return Regex("""^\s*(\d+)\s*x\s*$""", RegexOption.IGNORE_CASE)
        .find(this)
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()
}

private fun String.isWorkoutSectionHeader(): Boolean {
    return trimStart().startsWith("#")
}

private fun String.runningStepContext(): String? {
    val stepBody = Regex("""^\s*(?:[-*+]\s+|\d+[.)]\s+)(.+)$""")
        .find(this)
        ?.groupValues
        ?.getOrNull(1)
        ?.trim()
        ?: return null
    val bracketContexts = Regex("""[\[(]([^\]\)]*)[\])]""")
        .findAll(stepBody)
        .map { it.groupValues[1].trim() }
        .toList()
    val bracketContext = bracketContexts.firstOrNull { context ->
        context.containsRunningSpeedTarget()
    } ?: bracketContexts.firstOrNull { context ->
        Regex("""\d+(?:\.\d+)?\s*%""").containsMatchIn(context)
    }
    return bracketContext ?: stepBody.runningPaceOrSpeedContext().orEmpty()
}

internal fun List<RoutineBlock>.withCyclingGraphContext(description: String?): List<RoutineBlock> {
    if (description.isNullOrBlank() || isEmpty()) return this
    val contexts = cyclingPowerContextSequence(description, size).takeIf { it.size == size } ?: return this
    return mapIndexed { index, block ->
        val context = contexts[index]
        if (context.isBlank() || block.targetText.contains(context, ignoreCase = true)) {
            block
        } else {
            block.copy(targetText = listOf(block.targetText, context).filter { it.isNotBlank() }.joinToString(" · "))
        }
    }
}

internal fun cyclingPowerContextSequence(description: String?, blockCount: Int): List<String> {
    if (description.isNullOrBlank() || blockCount <= 0) return emptyList()

    val repeatCount = Regex("""(?m)^\s*(\d+)\s*x\s*$""", RegexOption.IGNORE_CASE)
        .find(description)
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()
    val stepContexts = description.lineSequence()
        .map { line ->
            Regex("""(\d+(?:\.\d+)?)\s*%\s*(?:ftp)?""", RegexOption.IGNORE_CASE)
                .find(line)
                ?.let { "${it.groupValues[1]}%ftp" }
                ?: Regex("""(\d+(?:\.\d+)?)\s*w\b""", RegexOption.IGNORE_CASE)
                    .find(line)
                    ?.value
                    ?.trim()
        }
        .filterNotNull()
        .toList()
    if (stepContexts.isEmpty()) return emptyList()

    val repeated = repeatCount
        ?.takeIf { it in 1..blockCount / stepContexts.size }
        ?.let { count -> List(count) { stepContexts }.flatten() }
    if (repeatCount != null) {
        return repeated.takeIf { it?.size == blockCount }.orEmpty()
    }
    return when {
        stepContexts.size == blockCount -> stepContexts
        blockCount % stepContexts.size == 0 -> List(blockCount / stepContexts.size) { stepContexts }.flatten()
        else -> emptyList()
    }
}
