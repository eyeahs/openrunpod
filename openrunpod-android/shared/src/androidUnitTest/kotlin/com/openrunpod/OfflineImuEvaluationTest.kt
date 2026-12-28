package com.openrunpod

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.StrideEstimator
import com.openrunpod.algo.Stride
import com.openrunpod.algo.ImuSample
import com.openrunpod.algo.Vec3
import com.openrunpod.data.LabelLog
import com.openrunpod.data.SessionRecorder
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.ml.LandingModel
import com.openrunpod.ml.fitReplayZuptCalibration
import com.openrunpod.pipeline.ArchivedImuTraining
import com.openrunpod.pipeline.ImuTrainingRecording
import com.openrunpod.pipeline.LandingArchive
import com.openrunpod.protocol.ImuConverter
import com.openrunpod.protocol.PodProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class OfflineImuEvaluationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun compareMidstanceReplay() {
        val path = System.getProperty("openrunpod.landingEvaluation").orEmpty()
        assumeTrue(path.isNotBlank())
        val errors = List(2) { mutableListOf<Double>() }
        val counts = IntArray(2)
        println("midstance_session,mode,target_kmh,strides,mean_kmh,contact_count,mean_contact_ms,mean_stride_m")
        for (dir in File(path).listFiles().orEmpty().sortedBy { it.name }) {
            val target = ImuTrainingRecording.speedCase(dir.name) ?: continue
            if (!File(dir, "training_windows.csv").isFile) continue
            val recording = ImuTrainingRecording(dir)
            val converter = ImuConverter(recording.corrections.accel ?: AccelCalibration.IDENTITY,
                recording.corrections.gyroCalibration)
            val estimators = listOf(false, true).map { refine ->
                StrideEstimator(StrideEstimator.Config(refineMidstance = refine))
            }
            val strides = List(2) { mutableListOf<Stride>() }
            recording.forEachSample { index, axes, dt, gap ->
                val sample = converter.sample(index, axes, 0)
                estimators.forEachIndexed { n, estimator ->
                    if (gap) estimator.reset()
                    estimator.push(sample, dt)?.let { strides[n].add(it) }
                }
            }
            for ((n, values) in strides.withIndex()) {
                val speed = values.map { it.zuptSpeed * 3.6 }.average()
                val contact = values.mapNotNull { it.groundContactMs }
                counts[n] += values.size
                if (strides.all { it.isNotEmpty() }) errors[n].add(kotlin.math.abs(speed - target.speed))
                println(listOf(dir.name, if (n == 0) "current" else "wu_midstance", target.speed,
                    values.size, speed, contact.size, contact.average(), values.map { it.lengthM }.average()).joinToString(","))
            }
        }
        assertTrue(errors.first().isNotEmpty())
        println("Midstance replay common sessions=${errors.first().size} strides=${counts.toList()} speed MAE=${errors.map { it.average() }} km/h")
    }

    @Test
    fun compareWuContactReplay() {
        val path = System.getProperty("openrunpod.landingEvaluation").orEmpty()
        assumeTrue(path.isNotBlank())
        println("wu_session,mode,target_kmh,strides,mean_kmh,contacts,mean_contact_ms,swings,crossings")
        var evaluated = 0
        for (dir in File(path).listFiles().orEmpty().sortedBy { it.name }) {
            val target = ImuTrainingRecording.speedCase(dir.name) ?: continue
            if (!File(dir, "training_windows.csv").isFile) continue
            val recording = ImuTrainingRecording(dir)
            val converter = ImuConverter(recording.corrections.accel ?: AccelCalibration.IDENTITY,
                recording.corrections.gyroCalibration)
            val estimators = listOf(false, true).map { StrideEstimator(StrideEstimator.Config(refineMidstance = it)) }
            val strides = List(4) { mutableListOf<Stride>() }
            val samples = mutableListOf<ImuSample>()
            val contactsMs = List(2) { mutableListOf<Double>() }
            val swings = IntArray(2)
            val crossings = IntArray(2)
            var sampleDt = 0.0
            fun finishSegment() {
                if (samples.isEmpty()) return
                for ((index, sign) in listOf(1.0, -1.0).withIndex()) {
                    val result = WuGaitEventReplay.evaluate(samples, sampleDt, pitchSign = sign)
                    strides[index + 2].addAll(result.strides)
                    swings[index] += result.swings
                    crossings[index] += result.crossings
                    contactsMs[index].addAll(result.contacts.map { (it.last - it.first) * sampleDt * 1000 })
                }
                samples.clear()
            }
            recording.forEachSample { index, axes, dt, gap ->
                val sample = converter.sample(index, axes, 0)
                if (gap || samples.lastOrNull()?.let { it.index + 1 != sample.index } == true) {
                    finishSegment()
                    estimators.forEach { it.reset() }
                }
                samples.add(sample)
                sampleDt = dt
                estimators.forEachIndexed { n, estimator ->
                    estimator.push(sample, dt)?.let { strides[n].add(it) }
                }
            }
            finishSegment()
            for ((n, mode) in listOf("current", "wu_midstance", "wu_contacts", "wu_contacts_inverted_x").withIndex()) {
                val values = strides[n]
                val contacts = if (n >= 2) contactsMs[n - 2] else values.mapNotNull { it.groundContactMs }
                println(listOf(dir.name, mode, target.speed, values.size, values.map { it.zuptSpeed * 3.6 }.average(),
                    contacts.size, contacts.average(), if (n >= 2) swings[n - 2] else "", if (n >= 2) crossings[n - 2] else "").joinToString(","))
            }
            evaluated++
        }
        assertTrue(evaluated > 0)
    }

    @Test
    fun compareSpeedModels() {
        val path = System.getProperty("openrunpod.speedEvaluation").orEmpty()
        assumeTrue("Supply -PspeedEvaluation to run this comparison.", path.isNotBlank())
        val result = compareSpeedFiles(File(path))
        println("session,model,windows,mean bias (km/h),MAE (km/h),P95 absolute error (km/h)")
        for (row in result) {
            for ((name, metric) in listOf("ridge baseline" to row.summary, "temporal" to row.temporal)) {
                println(
                    "%s,%s,%d,%+.3f,%.3f,%.3f".format(
                        Locale.US, row.run, name, metric.windows, metric.bias, metric.mae, metric.p95,
                    )
                )
            }
        }
    }

    @Test
    fun compareEndpointCorrections() {
        val path = System.getProperty("openrunpod.endpointEvaluation").orEmpty()
        assumeTrue("Supply -PendpointEvaluation to run this comparison.", path.isNotBlank())
        val rows = evaluateEndpointFiles(File(path))
        println("start index,end index,direct integration error (cm),zero velocity error (cm),gravity and velocity error (cm)")
        rows.forEach { (reference, errors) ->
            println("%d,%d,%.3f,%.3f,%.3f".format(Locale.US, reference.start, reference.end, errors[0], errors[1], errors[2]))
        }
        println("mean,,%.3f,%.3f,%.3f".format(Locale.US, *(0..2).map { i -> rows.map { it.second[i] }.average() }.toTypedArray()))
    }

    @Test
    fun evaluateLandingAndZupt() = runBlocking {
        val path = System.getProperty("openrunpod.landingEvaluation").orEmpty()
        assumeTrue("Supply -PlandingEvaluation to run this evaluation.", path.isNotBlank())
        val store = SessionStore(File(path))
        val archives = LandingArchive.load(store)
        val trainingRows = archives.mapValues { (_, record) -> record.trainingExamples() }
        val metrics = ArchivedImuTraining.load(store).metricExamples
        assertTrue(archives.size >= 3)
        println("session,estimated reference,ML candidates,matches within 40 ms,ML rpm,gyro rpm,raw km/h,corrected km/h,belt km/h")
        for ((id, record) in archives) {
            val held = ImuTrainingRecording.speedCase(id)
            fun otherCase(otherId: String) = otherId != id && ImuTrainingRecording.speedCase(otherId) != held
            val model = checkNotNull(LandingModel.fit(trainingRows.filterKeys(::otherCase).values.flatten()))
            val replay = record.evaluate(model)
            val calibration = fitReplayZuptCalibration(metrics.filterKeys(::otherCase).values)
            val zupt = metrics[id]?.zuptSpeed
            val corrected = zupt?.let { calibration?.predict(doubleArrayOf(it.rawMps))?.times(3.6) }
            println("%s,%d,%d,%d,%.2f,%.2f,%.3f,%.3f,%.3f".format(Locale.US,
                id, replay.referenceSeconds.size, replay.eventsSeconds.size, replay.matchErrorsMs.size,
                replay.cadenceRpm, replay.gyroCadenceRpm, zupt?.rawMps?.times(3.6), corrected, zupt?.referenceMps?.times(3.6)))
        }
    }

    @Test
    fun speedEvaluationReadsRealArchiveFormatAndScoresAFold() {
        val root = temp.newFolder()
        val train = File(root, "train").apply { mkdir() }
        val validation = File(root, "validation").apply { mkdir() }
        saveSpeedArchive(File(train, "slow"), 6.0, 0)
        saveSpeedArchive(File(train, "fast"), 12.0, 10_000)
        saveSpeedArchive(File(validation, "unseen"), 9.0, 20_000)

        val result = compareSpeedFiles(root)
        assertEquals(listOf("overall", "unseen"), result.map { it.run })
        assertTrue(result.all { it.summary.windows == 3 && it.temporal.windows == 3 })
        assertTrue(result.all { it.summary.mae.isFinite() && it.temporal.mae.isFinite() })
    }

    @Test
    fun temporalInputDistinguishesDifferentOrder() {
        val samples = Array(80) { i ->
            DoubleArray(6) { j -> if (i < 32) i * (j + 1.0) else (80 - i) * (j + 0.5) }
        }
        val a = OfflineSpeedComparison.temporal(samples)
        val b = OfflineSpeedComparison.temporal(samples.reversedArray())
        assertTrue(a.indices.any { kotlin.math.abs(a[it] - b[it]) > 1e-6 })
    }

    @Test
    fun endpointEvaluationReadsAnnotationsWithoutUsingThemToFitTheEstimate() {
        val dir = temp.newFolder()
        val gravity = 2049
        val dt = 1.0 / 800
        val start = 240L
        val end = 1040L
        SessionRecorder(dir, mapOf("odr_hz_at_start" to "800.0")).use { rec ->
            for (i in 0L..1280L) {
                val forward = when {
                    i !in start..end -> 0
                    i < 640 -> 280
                    else -> -180
                }
                rec.writeRaw(i, shortArrayOf(0, 0, 0, forward.toShort(), 0, gravity.toShort()), 0)
            }
        }
        val expected = 230.0 * PodProtocol.ACC_G_PER_LSB * 9.80665 * (400 * dt) * (400 * dt)
        val truth = File(dir, "endpoint_reference.csv")
        truth.writeText("start_idx,end_idx,dx_m,dy_m,dz_m\n$start,$end,$expected,0,0\n")
        val errors = evaluateEndpointFiles(dir).single().second
        assertTrue(errors[0] > 10.0)
        assertTrue(errors[1] < 1.0)
        assertTrue(errors[2] < 1.0)

        truth.writeText("start_idx,end_idx,dx_m,dy_m,dz_m\n$start,$end,${expected + 0.20},0,0\n")
        assertTrue(evaluateEndpointFiles(dir).single().second[1] > 19.0)
    }

    private fun compareSpeedFiles(root: File): List<OfflineSpeedComparison.Comparison> {
        fun runs(part: String) = File(root, part).listFiles()?.filter {
            it.isDirectory && !it.isHidden
        }.orEmpty().sortedBy { it.name }.map(OfflineSpeedComparison::load)
        return OfflineSpeedComparison.evaluate(runs("train"), runs("validation"))
    }

    private data class EndpointReference(val start: Long, val end: Long, val truth: Vec3)

    private fun evaluateEndpointFiles(dir: File): List<Pair<EndpointReference, List<Double>>> {
        val truthFile = File(dir, "endpoint_reference.csv")
        require(truthFile.isFile) { "Missing endpoint_reference.csv." }
        val references = truthFile.readLines().drop(1).filter { it.isNotBlank() }.map {
            val c = it.split(',')
            require(c.size == 5) { "Expected endpoint rows in start_idx,end_idx,dx_m,dy_m,dz_m format." }
            val coordinates = c.drop(2).map { axis -> axis.toDouble().also { x -> require(x.isFinite()) } }
            EndpointReference(c[0].toLong(), c[1].toLong(), Vec3(coordinates[0], coordinates[1], coordinates[2]))
        }
        require(references.isNotEmpty())
        val calibration = SessionReplay.readMetaAccelCal(dir) ?: AccelCalibration.IDENTITY
        val odr = SessionReplay.run(dir, calibration, writeCsv = false).odrHz
        val dt = 1 / odr
        val restCount = (0.25 * odr).roundToInt()
        val converter = ImuConverter(calibration, SessionReplay.readMetaGyroCal(dir))
        val raw = File(dir, "raw.csv").useLines { lines ->
            lines.drop(1).map(OfflineSpeedComparison::readSample).map { row ->
                converter.sample(row.index, ShortArray(6) { row.axes[it].toInt().toShort() }, 0)
            }.toList()
        }
        require(raw.zipWithNext().all { (a, b) -> a.index < b.index }) { "Sample indices repeat or restart in this recording." }
        val gapFlags = File(dir, "sync.csv").takeIf { it.isFile }?.useLines { lines ->
            lines.drop(1).mapNotNull {
                val c = it.split(',')
                val flags = c.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
                if (flags and (PodProtocol.FLAG_FIFO_OVERRUN or PodProtocol.FLAG_PACKET_DROP) == 0) null
                else c.getOrNull(2)?.toLongOrNull()
            }.toList()
        }.orEmpty()
        return references.map { ref ->
            val start = raw.binarySearchBy(ref.start, selector = ImuSample::index)
            val end = raw.binarySearchBy(ref.end, selector = ImuSample::index)
            require(start >= restCount && end > start && end + restCount < raw.size) { "${ref.start}–${ref.end}: Insufficient stationary samples around the movement." }
            val before = raw.subList(start - restCount, start)
            val move = raw.subList(start, end + 1)
            val after = raw.subList(end + 1, end + 1 + restCount)
            val all = raw.subList(start - restCount, end + 1 + restCount)
            require(all.none(ImuSample::saturated) && all.zipWithNext().all { (a, b) -> b.index == a.index + 1 } &&
                gapFlags.none { it in all.first().index..all.last().index }
            ) { "${ref.start}–${ref.end}: Sensor saturation or missing samples in this interval." }
            val result = OfflineEndpointComparison.estimate(before, move, after, dt)
            ref to result.estimates().map { (it - ref.truth).norm() * 100 }
        }
    }

    private fun saveSpeedArchive(dir: File, speed: Double, first: Long) {
        SessionRecorder(dir, emptyMap()).use { rec ->
            repeat(600) { i ->
                val gyro = (75 * speed * sin(i * PI * 0.05)).roundToInt().toShort()
                rec.writeRaw(first + i, shortArrayOf(gyro, 0, 0, 0, 0, 2049), 0)
            }
        }
        File(dir, LabelLog.FILE).writeText(LabelLog.line(0, first, speed, speed, 0.0, 0.0, 0))
        File(dir, "training_windows.csv").writeText(buildString {
            appendLine("first_idx,last_idx,seconds")
            repeat(3) { i -> appendLine("${first + i * 200},${first + i * 200 + 199},2.0") }
        })
    }
}
