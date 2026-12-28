package com.openrunpod.pipeline

import com.openrunpod.ui.MlComparison
import com.openrunpod.ui.MlComparisonStatus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.json.JSONArray
import kotlin.math.abs

/** Matched windows only: a missing estimate from either model excludes both. */
internal class ComparisonScores {
    private val records = mutableSetOf<String>()
    private var count = 0
    private var beforeSpeed = 0.0
    private var afterSpeed = 0.0
    private var beforeGrade = 0.0
    private var afterGrade = 0.0

    fun add(source: String, speed: Float, grade: Float, before: TemporalEstimate?, after: TemporalEstimate?) {
        if (before == null || after == null) return
        records += source
        count++
        beforeSpeed += abs(before.speedKmh - speed)
        afterSpeed += abs(after.speedKmh - speed)
        beforeGrade += abs(before.settingGradePct - grade)
        afterGrade += abs(after.settingGradePct - grade)
    }

    fun result(): MlComparison? = if (count == 0) null else MlComparison(
        records.size, count, beforeSpeed / count, afterSpeed / count, beforeGrade / count, afterGrade / count,
    )
}

internal data class ComparisonBasis(
    val previous: String,
    val appliedAt: Long,
    val trainingIds: Set<String>,
    val result: MlComparison? = null,
    val status: MlComparisonStatus = MlComparisonStatus.NoWindows,
    val digest: String? = null,
) {
    fun accepts(ids: Set<String>, startedAt: Long?): Boolean =
        startedAt != null && startedAt > appliedAt && startedAt <= System.currentTimeMillis() &&
            ids.none { it in trainingIds }
}

internal object MlModelComparison {
    /** Cache only a result for the exact approved windows, labels and input data. */
    private suspend fun digest(data: PhoneTrainingData, rows: List<PhoneTrainingData.Row>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val bytes = ByteBuffer.allocate(GradePhysics.INPUT_SIZE * 4)
        for (row in rows) {
            currentCoroutineContext().ensureActive()
            hash.update("${row.source}\u0000${row.speed}\u0000${row.grade}\n".encodeToByteArray())
            bytes.clear()
            bytes.asFloatBuffer().put(data.read(row))
            hash.update(bytes.array())
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun compare(
        repository: MlModelRepository,
        active: MlModelRepository.ModelFiles,
        data: PhoneTrainingData,
        basis: ComparisonBasis,
    ): ComparisonBasis {
        val rows = data.comparisonRows
        if (rows.isEmpty()) return basis.copy(status = MlComparisonStatus.NoWindows, digest = null)
        val digest = digest(data, rows)
        if (basis.status == MlComparisonStatus.Ready && basis.digest == digest) return basis
        val context = currentCoroutineContext()
        val scores = ComparisonScores()
        val previous = repository.previous(basis.previous).load()
        try {
            val current = active.load()
            try {
                for (row in rows) {
                    context.ensureActive()
                    val input = data.read(row)
                    val observation = MambaE23Model.Observation(input, GradePhysics.compute(input), row.p05)
                    scores.add(row.source, row.speed, row.grade, previous.predict(observation), current.predict(observation))
                }
            } finally {
                current.close()
            }
        } finally {
            previous.close()
        }
        val result = scores.result()
        return if (result == null) basis.copy(status = MlComparisonStatus.NoWindows, digest = null)
        else basis.copy(result = result, status = MlComparisonStatus.Ready, digest = digest)
    }

    fun encode(basis: ComparisonBasis): ByteArray = JSONObject().apply {
        put("previous", basis.previous)
        put("applied_at", basis.appliedAt)
        put("training_ids", JSONArray(basis.trainingIds.sorted()))
        put("status", basis.status.name)
        put("digest", basis.digest)
        basis.result?.let { result ->
            put("records", result.records)
            put("windows", result.windows)
            put("before_speed", result.beforeSpeed)
            put("after_speed", result.afterSpeed)
            put("before_grade", result.beforeGrade)
            put("after_grade", result.afterGrade)
        }
    }.toString().encodeToByteArray()

    fun read(bytes: ByteArray): ComparisonBasis {
        val json = JSONObject(bytes.decodeToString())
        val status = MlComparisonStatus.valueOf(json.getString("status"))
        val result = if (json.has("windows")) {
            val values = listOf("before_speed", "after_speed", "before_grade", "after_grade").map(json::getDouble)
            val records = json.getInt("records")
            val windows = json.getInt("windows")
            require(records in 1..windows && values.all { it.isFinite() && it >= 0 })
            MlComparison(records, windows, values[0], values[1], values[2], values[3])
        } else null
        val ids = json.getJSONArray("training_ids")
        val time = json.getLong("applied_at")
        require(time > 0 && (status != MlComparisonStatus.Ready || result != null))
        return ComparisonBasis(json.getString("previous"), time, (0 until ids.length()).mapTo(mutableSetOf()) {
            ids.getString(it)
        }, result, status, json.optString("digest").ifEmpty { null })
    }
}
