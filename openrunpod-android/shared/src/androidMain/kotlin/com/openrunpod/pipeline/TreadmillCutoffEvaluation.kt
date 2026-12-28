package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.data.isStairActivity
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.platform.formatUs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

internal data class CutoffRule(val stopKmh: Double = 10.0, val widthKmh: Double = 1.0) {
    val startKmh get() = stopKmh - widthKmh
    fun weight(speedKmh: Double) = ((stopKmh - speedKmh) / widthKmh).coerceIn(0.0, 1.0)
}

internal data class HighSpeedCorrection(val onsetKmh: Double, val offsetKmh: Double) {
    fun delta(speedKmh: Double) = ((speedKmh - onsetKmh) / 1.0).coerceIn(0.0, 1.0) * offsetKmh
}

internal data class TreadmillCutoffs(
    val speed: CutoffRule = CutoffRule(),
    val grade: CutoffRule = CutoffRule(),
    val highSpeed: HighSpeedCorrection? = null,
) {
    fun apply(base: TemporalEstimate, delta: TemporalEstimate) = TemporalEstimate(
        base.speedKmh + speed.weight(base.speedKmh) * delta.speedKmh + (highSpeed?.delta(base.speedKmh) ?: 0.0),
        base.settingGradePct + grade.weight(base.speedKmh) * delta.settingGradePct,
    )

    fun encode() = buildList {
        addAll(listOf(speed.stopKmh, speed.widthKmh, grade.stopKmh, grade.widthKmh))
        highSpeed?.let { add(it.onsetKmh); add(it.offsetKmh) }
    }.joinToString(",")

    companion object {
        fun decode(value: String?): TreadmillCutoffs? {
            val fields = value?.split(',')?.map { it.toDoubleOrNull() ?: return null } ?: return null
            if (fields.size !in setOf(4, 6)) return null
            fun rule(index: Int): CutoffRule? {
                val stop = fields[index]
                val width = fields[index + 1]
                if ((stop != 0.0 && stop !in 8.5..11.0) || width !in 0.5..1.5) return null
                return CutoffRule(stop, width)
            }
            val highSpeed = if (fields.size == 6) {
                if (fields[4] !in 13.0..14.0 || fields[5] !in -2.0..2.0) return null
                HighSpeedCorrection(fields[4], fields[5])
            } else null
            return TreadmillCutoffs(rule(0) ?: return null, rule(2) ?: return null, highSpeed)
        }
    }
}

internal class TreadmillCutoffEvaluation(private val store: SessionStore) {
    internal data class Trial(val reference: TemporalEstimate, val base: TemporalEstimate, val delta: TemporalEstimate)
    internal data class Record(
        val id: String, val case: RawSpeedCase, val validation: Boolean, val trials: List<Trial>,
        val validationEligible: Boolean = true,
    )
    internal data class Result(val cutoffs: TreadmillCutoffs, val detail: String)

    private data class Cached(val modified: Long, val size: Long, val record: Record?)
    private val cache = ConcurrentHashMap<String, Cached>()
    private var exclusionFingerprint = ""

    fun clear() = cache.clear()

    suspend fun evaluate(model: TemporalTreadmillModel, current: TreadmillCutoffs): Result {
        val context = currentCoroutineContext()
        val exclusions = WorkoutBlockExclusions.fingerprint(store.root)
        if (exclusionFingerprint != exclusions) {
            cache.clear()
            exclusionFingerprint = exclusions
        }
        val fresh = mutableListOf<Record>()
        val directories = store.root.listFiles().orEmpty().sortedBy { it.name }
        cache.keys.retainAll(directories.map { it.name }.toSet())
        for (dir in directories) {
            if (dir.isStairActivity()) continue
            val case = ImuTrainingRecording.speedCase(dir.name) ?: continue
            val gradeRole = SessionReplay.meta(dir, "grade_capture_role")
            if (GradeCaptureRole.entries.any { it.key == gradeRole && it.isEvaluation }) continue
            if (dir.name in model.knownSessions || ImuTrainingRecording.isWalking(dir) || case.speed <= 6.5 &&
                SessionReplay.meta(dir, "gait") != TreadmillGait.Running.title
            ) continue
            context.ensureActive()
            val raw = File(dir, "raw.csv")
            val stamp = raw.lastModified()
            val size = raw.length()
            val saved = cache[dir.name]?.takeIf { it.modified == stamp && it.size == size }
            if (saved != null) {
                saved.record?.let(fresh::add)
                continue
            }
            try {
                val record = read(dir, case, model, context::ensureActive)
                cache[dir.name] = Cached(stamp, size, record)
                record?.let(fresh::add)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                // A partial or older archive can lack the raw window metadata.
            }
        }
        return compare(fresh, current)
    }

    private fun read(dir: File, case: RawSpeedCase, model: TemporalTreadmillModel, check: () -> Unit): Record? {
        val recording = ImuTrainingRecording(dir, respectTrainingExclusions = true)
        val incline = recording.treadmillIncline ?: return null
        val speed = recording.labels.events.firstOrNull()?.labelKmh ?: return null
        if (!speed.isFinite() || abs(speed - case.speed) > 0.001 ||
            recording.labels.events.any { it.labelKmh != speed } || recording.labels.voids.isNotEmpty()
        ) return null
        val window = TemporalImuWindow()
        val trials = mutableListOf<Trial>()
        val reference = TemporalEstimate(speed, incline.settingPct)
        var readInBlock = 0
        var invalidBlock = false
        recording.forEachSample(onWindowEnd = {
            if (!invalidBlock) window.acceptBlock()?.let { wave ->
                model.predict(wave, incline.initialAngleDegrees)?.let { base ->
                    trials += Trial(reference, base, model.correction(base))
                }
            }
            if (invalidBlock) window.reset()
            readInBlock = 0
            invalidBlock = false
        }) { _, axes, _, gap ->
            check()
            if (gap) {
                window.reset()
                invalidBlock = readInBlock > 0
            }
            readInBlock++
            if (!invalidBlock) window.append(axes, 0)
        }
        if (trials.size < 8) return null
        return Record(dir.name, case, ImuTrainingRecording.purpose(dir) == TreadmillCapture.Validation, trials,
            validationEligible = SessionReplay.meta(dir, "source_workout_id") == null)
    }

    companion object {
        private val candidates = listOf(CutoffRule(0.0)) + (17..22).flatMap { speed ->
            listOf(0.5, 1.0, 1.5).map { width -> CutoffRule(speed / 2.0, width) }
        }

        fun compare(records: List<Record>, current: TreadmillCutoffs): Result {
            val highSpeed = selectHighSpeed(records)
            val validation = records.filter { it.validation && it.validationEligible }
            val validationCases = validation.map { it.case }.toSet()
            val training = records.filterNot { it.validation || it.case in validationCases }
            val explicitHoldout = validation.any { it.case.speed < 10 } && validation.any { it.case.speed >= 10 }
            val holdoutCases = if (explicitHoldout) validationCases else {
                training.filter { it.validationEligible }.map { it.case }.distinct().sortedBy { it.key }.groupBy { it.speed >= 10 }
                    .values.mapNotNull { cases -> cases.lastOrNull()?.takeIf { cases.size >= 2 } }.toSet()
            }
            val development = training.filter { it.case !in holdoutCases }
            val held = if (explicitHoldout) validation else training.filter { it.validationEligible && it.case in holdoutCases }
            if (development.map { it.case }.distinct().size < 2 || held.none { it.case.speed < 10 } ||
                held.none { it.case.speed >= 10 }
            ) {
                return Result(current.copy(highSpeed = highSpeed), localized("저속 기준 유지 · 새 기록 ${records.size}개 · 미사용 저속·고속 검증 조건 필요", "Low-speed threshold retained · ${records.size} new recordings · Reserve separate low- and high-speed validation settings"))
            }

            val fast = held.filter { it.case.speed >= 10 }
            fun select(previous: CutoffRule, grade: Boolean): CutoffRule {
                val winner = (candidates + previous).distinct().minBy { mae(development, it, grade) }
                val unchanged = mae(held, previous, grade)
                val candidate = mae(held, winner, grade)
                val uncorrectedFast = mae(fast, CutoffRule(0.0), grade)
                return winner.takeIf {
                    candidate + 0.001 <= unchanged &&
                        mae(fast, winner, grade) <= uncorrectedFast + 1e-6
                } ?: previous
            }

            val chosen = TreadmillCutoffs(select(current.speed, false), select(current.grade, true), highSpeed)
            val outcome = if (chosen == current) localized("기존 기준 유지", "Kept current thresholds") else localized("새 기준 적용", "Applied new thresholds")
            val speedError = mae(held, chosen.speed, false)
            val gradeError = mae(held, chosen.grade, true)
            return Result(chosen, formatUs(
                localized("%s · 기준 선택 %d개 / 별도 확인 %d개 · 검증 MAE %.2f km/h / %.2f%%p", "%s · Selection %d / independent checks %d · Validation MAE %.2f km/h / %.2f pp"),
                outcome, development.size, held.size, speedError, gradeError,
            ))
        }

        private fun selectHighSpeed(records: List<Record>): HighSpeedCorrection? {
            val fast = records.filter { it.case.speed >= 13 && it.trials.isNotEmpty() }
            val held = fast.filter { it.validation && it.validationEligible }
            val heldCases = held.map { it.case }.toSet()
            val training = fast.filterNot { it.validation || it.case in heldCases || it in held }
            if (training.size < 2 || held.isEmpty()) return null

            fun error(row: Record, correction: HighSpeedCorrection?) = row.trials.map {
                val corrected = it.base.speedKmh + (correction?.delta(it.base.speedKmh) ?: 0.0)
                abs(corrected - it.reference.speedKmh)
            }.average()
            fun mae(rows: List<Record>, correction: HighSpeedCorrection?) =
                rows.groupBy { trainingBucket(it.case) }.values.map { bucket ->
                    bucket.map { error(it, correction) }.average()
                }.average()

            val candidates = listOf(null) + listOf(13.0, 13.5, 14.0).flatMap { onset ->
                (-8..8).filter { it != 0 }.map { offset -> HighSpeedCorrection(onset, offset * 0.25) }
            }
            val best = candidates.minBy { mae(training, it) } ?: return null
            return best.takeIf {
                mae(held, it) <= mae(held, null) - 0.05 &&
                    held.all { row -> error(row, it) <= error(row, null) } &&
                    records.filter { row -> row.case.speed < 13 && row.trials.isNotEmpty() }
                        .all { row -> error(row, it) <= error(row, null) + 0.01 }
            }
        }

        private fun mae(rows: List<Record>, rule: CutoffRule, grade: Boolean): Double =
            rows.groupBy { trainingBucket(it.case) }.values.map { bucket ->
                bucket.map { row ->
                    row.trials.map { t ->
                        val weight = rule.weight(t.base.speedKmh)
                        if (grade) abs(t.base.settingGradePct + weight * t.delta.settingGradePct - t.reference.settingGradePct)
                        else abs(t.base.speedKmh + weight * t.delta.speedKmh - t.reference.speedKmh)
                    }.average()
                }.average()
            }.average()
    }
}
