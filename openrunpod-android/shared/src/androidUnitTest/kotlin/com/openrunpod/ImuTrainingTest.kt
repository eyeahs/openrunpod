package com.openrunpod

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.GyroCalibration
import com.openrunpod.algo.ImuCadenceEstimator
import com.openrunpod.algo.Quat
import com.openrunpod.algo.Vec3
import com.openrunpod.data.LabelLog
import com.openrunpod.data.ModelStore
import com.openrunpod.data.Prefs
import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.data.TrainingFoot
import com.openrunpod.ml.LEGACY_RAW_FEATURE_COUNT
import com.openrunpod.ml.MAGNITUDE_RAW_FEATURE_COUNT
import com.openrunpod.ml.HistorySpeedWindows
import com.openrunpod.ml.LiveRawSpeedWindows
import com.openrunpod.ml.ImuMetricExample
import com.openrunpod.ml.ImuMetricModels
import com.openrunpod.ml.ML_MODEL_VERSION
import com.openrunpod.ml.MOTION_FEATURE_COUNT
import com.openrunpod.ml.MotionClassifier
import com.openrunpod.ml.MotionLabel
import com.openrunpod.ml.LandingExample
import com.openrunpod.ml.LandingFrame
import com.openrunpod.ml.LandingFrames
import com.openrunpod.ml.LandingModel
import com.openrunpod.ml.ZuptCalibrationExample
import com.openrunpod.ml.landingCandidates
import com.openrunpod.ml.NeuralSpeedModel
import com.openrunpod.ml.NeuralStrideModel
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.ml.StrideMotion
import com.openrunpod.ml.StrideMotionExample
import com.openrunpod.ml.RAW_FEATURE_COUNT
import com.openrunpod.ml.RAW_PREPARE_MS
import com.openrunpod.ml.RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedExample
import com.openrunpod.ml.RawSpeedWindow
import com.openrunpod.ml.Ridge
import com.openrunpod.ml.SpeedInput
import com.openrunpod.ml.TEMPORAL_RAW_FEATURE_COUNT
import com.openrunpod.ml.Trainer
import com.openrunpod.ml.hasRunningSignal
import com.openrunpod.ml.legacyRawSpeedCases
import com.openrunpod.pipeline.createImuTraining
import com.openrunpod.pipeline.ArchivedImuTraining
import com.openrunpod.pipeline.HistorySpeedArchive
import com.openrunpod.pipeline.ImuSpeedPredictor
import com.openrunpod.pipeline.TreadmillCapture
import com.openrunpod.pipeline.TreadmillGait
import com.openrunpod.pipeline.ImuTrainingArchive
import com.openrunpod.pipeline.MotionTrainingData
import com.openrunpod.pipeline.MotionImuArchive
import com.openrunpod.pipeline.SpeedCorrections
import com.openrunpod.pipeline.TREADMILL_STRIDE_TITLE
import com.openrunpod.pipeline.TrainingSpeedReplayReader
import com.openrunpod.protocol.PodProtocol
import com.openrunpod.platform.formatUs
import com.openrunpod.ui.trainingListTitle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class ImuTrainingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun legacyLabeledMotionWindowsCanStillBeLoaded() {
        val prefs = Prefs(MemoryPreferences())
        val store = SessionStore(temp.newFolder())
        val dt = 0.00125
        val raw = shortArrayOf(300, 100, 0, 0, 0, 2049)
        val labels = listOf(MotionLabel.Other, MotionLabel.Walking, MotionLabel.StairsUp, MotionLabel.StairsDown)
        // Recreate records written by the previous app version to check read compatibility.
        for (label in labels) {
            val archive = MotionImuArchive(store, label)
            val extractor = RawSpeedWindow(includeMotionFeatures = true)
            val features = mutableListOf<DoubleArray>()
            val axes = DoubleArray(6) { raw[it].toDouble() }
            repeat(16_000) { index ->
                archive.push(index.toLong(), raw, 0, dt)
                extractor.push(axes, dt)?.let {
                    archive.acceptWindow()
                    features += it
                }
            }
            archive.close(publish = true)
            prefs.saveMotionWindows(label, features)
        }
        val restored = createImuTraining(prefs).state(30_000)
        assertEquals(labels.associateWith { 10 }, restored.motionCounts)
        assertFalse(restored.motionDetectorReady)
        assertFalse(restored.busy)

        val recovered = runBlocking { MotionTrainingData.load(store) }
        assertEquals(labels.associateWith { 10 }, recovered.other.mapValues { it.value.size })
        for (label in labels) {
            val rawFeatures = recovered.other.getValue(label)
            val stored = prefs.loadMotionWindows().getValue(label)
            assertTrue(rawFeatures.zip(stored).all { (rebuilt, saved) -> rebuilt.contentEquals(saved) })
        }

        val archives = File(store.root, "motion-training").listFiles()!!.toList()
        assertEquals(labels.size, archives.size)
        assertEquals(labels.map { it.name }.toSet(), archives.map {
            File(it, "meta.txt").readLines().single { line -> line.startsWith("motion=") }.substringAfter('=')
        }.toSet())
        for (dir in archives) {
            val metadata = File(dir, "meta.txt").readLines()
            if ("motion=Walking" in metadata) {
                assertTrue("reference_grade_pct=0" in metadata)
            } else {
                assertFalse(metadata.any { it.startsWith("reference_grade_pct=") })
            }
            val rawLines = File(dir, "raw.csv").readLines()
            assertEquals(16001, rawLines.size)
            assertEquals("idx,gx,gy,gz,ax,ay,az,dt_sec", rawLines.first())
            assertEquals("0,300,100,0,0,0,2049,0.00125", rawLines[1])
            assertEquals("15999,300,100,0,0,0,2049,0.00125", rawLines.last())
            assertEquals(11, File(dir, "training_windows.csv").readLines().size)
        }
    }

    @Test
    fun motionFeaturesKeepSignedSlopesAndPreserveTheSpeedFeaturePrefix() {
        val speed = RawSpeedWindow()
        val motion = RawSpeedWindow(includeMotionFeatures = true)
        var base: DoubleArray? = null
        var extended: DoubleArray? = null
        for (index in 0..79) {
            val gyro = doubleArrayOf(0.0, 100.0, 50.0, 51.0)[index.coerceAtMost(3)]
            val accel = doubleArrayOf(2049.0, 2249.0, 2149.0, 2150.0)[index.coerceAtMost(3)]
            val axes = doubleArrayOf(gyro, 0.0, 0.0, 0.0, 0.0, accel)
            base = speed.push(axes, 0.025)
            extended = motion.push(axes, 0.025)
        }
        val features = checkNotNull(extended)
        assertEquals(MOTION_FEATURE_COUNT, features.size)
        assertTrue(checkNotNull(base).contentEquals(features.copyOf(RAW_FEATURE_COUNT)))
        assertEquals(100 * PodProtocol.GYRO_DPS_PER_LSB / 0.025, features[RAW_FEATURE_COUNT], 1e-9)
        assertEquals(-50 * PodProtocol.GYRO_DPS_PER_LSB / 0.025, features[RAW_FEATURE_COUNT + 1], 1e-9)
        assertEquals(200 * PodProtocol.ACC_G_PER_LSB / 0.025, features[RAW_FEATURE_COUNT + 2], 1e-9)
        assertEquals(-100 * PodProtocol.ACC_G_PER_LSB / 0.025, features[RAW_FEATURE_COUNT + 3], 1e-9)
    }

    @Test
    fun motionClassifierDistinguishesWalkingAndOtherFromRunning() {
        fun rows(center: Double) = List(5) { index -> doubleArrayOf(center + index * 0.1) }
        val other = mapOf(MotionLabel.Walking to rows(3.0), MotionLabel.Other to rows(0.0))
        assertNull(MotionClassifier.fit(emptyList(), other))
        val classifier = checkNotNull(MotionClassifier.fit(rows(8.0), other))
        assertEquals(MotionLabel.Walking, classifier.classify(doubleArrayOf(3.2)))
        assertEquals(MotionLabel.Other, classifier.classify(doubleArrayOf(0.2)))
        assertEquals(MotionLabel.Running, classifier.classify(doubleArrayOf(8.2)))
    }

    @Test
    fun motionClassifierDefersAmbiguousLocomotionAndKeepsLegacyLabels() {
        val run = List(4) { DoubleArray(MOTION_FEATURE_COUNT) { 10.0 } }
        val walking = List(4) { DoubleArray(RAW_FEATURE_COUNT) { 6.0 } }
        val handling = List(4) { DoubleArray(RAW_FEATURE_COUNT) { 0.0 } }
        val classifier = checkNotNull(MotionClassifier.fit(run, mapOf(
            MotionLabel.Walking to walking,
            MotionLabel.Other to handling,
        )))
        assertFalse(classifier.usesTemporalFeatures)
        assertNull(classifier.classify(DoubleArray(MOTION_FEATURE_COUNT) { 8.0 }))
        assertEquals(MotionLabel.Walking, classifier.classify(DoubleArray(MOTION_FEATURE_COUNT) { 6.0 }))
        assertEquals(MotionLabel.Other, classifier.classify(DoubleArray(MOTION_FEATURE_COUNT)))
    }

    @Test
    fun liveStationaryDetectionRequiresContinuousStillnessAndClearsOnMovementOrReset() {
        val predictor = ImuSpeedPredictor()
        val gravity = Vec3(0.0, 0.0, 2049.0)
        val swing = Vec3(800.0, 0.0, 0.0)
        repeat(3) {
            repeat(100) { predictor.push(gravity, Vec3.ZERO, 0.01) }
            assertNull(predictor.detectedMotion)
            predictor.push(gravity, swing, 0.01)
        }
        repeat(149) { predictor.push(gravity, Vec3.ZERO, 0.01) }
        assertNull(predictor.detectedMotion)
        predictor.push(gravity, Vec3.ZERO, 0.01)
        assertEquals(MotionLabel.Stationary, predictor.detectedMotion)
        repeat(200) { predictor.push(gravity, Vec3.ZERO, 0.01) }
        assertEquals(MotionLabel.Stationary, predictor.detectedMotion)
        predictor.push(gravity, swing, 0.01)
        assertNull(predictor.detectedMotion)
        repeat(150) { predictor.push(gravity, Vec3.ZERO, 0.01) }
        predictor.reset()
        assertNull(predictor.detectedMotion)
    }

    @Test
    fun magnitudeFeaturesAndMotionGateAreStableUnderSensorRotation() {
        val original = RawSpeedWindow()
        val rotated = RawSpeedWindow()
        val mounting = Quat.axisAngle(Vec3.EZ, Math.PI / 4)
        var base: DoubleArray? = null
        var changed: DoubleArray? = null
        for (i in 0 until 400) {
            val time = i * 0.005
            val gyro = Vec3(500 * sin(2 * Math.PI * time), 0.0, 0.0)
            val acc = Vec3(200 * sin(6 * Math.PI * time), 380 * cos(2 * Math.PI * time), 2049.0)
            val g = mounting.rotate(gyro)
            val a = mounting.rotate(acc)
            base = original.push(doubleArrayOf(gyro.x, gyro.y, gyro.z, acc.x, acc.y, acc.z), 0.005)
            changed = rotated.push(doubleArrayOf(g.x, g.y, g.z, a.x, a.y, a.z), 0.005)
        }
        val first = checkNotNull(base)
        val second = checkNotNull(changed)
        assertTrue(first[6] > second[6])
        for (i in TEMPORAL_RAW_FEATURE_COUNT until first.size) assertEquals(first[i], second[i], 1e-8)
        assertTrue(hasRunningSignal(first))
        assertTrue(hasRunningSignal(second))
        assertTrue(second.slice(6..8).all { it * 0.07 < 20.0 }) // previous per-axis check would reject it
    }

    @Test
    fun spacedDifferencesDistinguishSignalsWithTheSameLegacyFeatures() {
        fun features(pattern: String): DoubleArray {
            val window = RawSpeedWindow()
            var result: DoubleArray? = null
            for (i in 0 until 400) {
                val value = pattern[(i / 5) % pattern.length].digitToInt() * 1_000.0
                window.push(doubleArrayOf(value, 0.0, 0.0, 0.0, 0.0, 2049.0), 0.005)?.let { result = it }
            }
            return checkNotNull(result)
        }
        val a = features("00110011")
        val b = features("00010111")
        assertEquals(a.take(LEGACY_RAW_FEATURE_COUNT), b.take(LEGACY_RAW_FEATURE_COUNT))
        assertTrue(a[LEGACY_RAW_FEATURE_COUNT] < b[LEGACY_RAW_FEATURE_COUNT])
    }

    @Test
    fun olderFeatureRowsRemainReadableAsTrainingHistory() {
        val prefs = Prefs(MemoryPreferences())
        legacyRawSpeedCases.forEach { case ->
            val rows = List(RAW_WINDOWS_PER_CASE) {
                RawSpeedExample(DoubleArray(LEGACY_RAW_FEATURE_COUNT) { case.speed.toDouble() }, case.speed / 3.6)
            }
            prefs.saveRawSpeedCase(case, mapOf(SpeedInput.RAW to rows))
        }
        val trainer = createImuTraining(prefs)
        assertEquals(legacyRawSpeedCases.toSet(), trainer.state(0L).completed)
        assertFalse(trainer.modelReady)
    }

    @Test
    fun liveWindowsEmitAfterTwoSecondsAndThenTwicePerSecond() {
        val windows = LiveRawSpeedWindows()
        val samples = doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 2049.0)
        val updates = (1..400).filter { windows.push(samples, 0.01) != null }
        assertEquals(listOf(200, 250, 300, 350, 400), updates)

        windows.reset()
        repeat(199) { assertNull(windows.push(samples, 0.01)) }
        assertNotNull(windows.push(samples, 0.01))
    }

    @Test
    fun rawVectorJerkUsesOriginalSamplesAndDoesNotSpanAReset() {
        val window = RawSpeedWindow(0.008)
        val rest = doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 2049.0)
        val impact = doubleArrayOf(0.0, 0.0, 0.0, 3_000.0, 4_000.0, 2049.0)
        assertNull(window.push(rest, 0.002))
        assertNull(window.push(impact, 0.003))
        val features = checkNotNull(window.push(impact, 0.003))
        assertEquals(5_000 * PodProtocol.ACC_G_PER_LSB / 0.002, features.last(), 1e-9)
        window.push(impact, 0.002)
        window.reset()
        assertNull(window.push(rest, 0.004))
        assertEquals(0.0, checkNotNull(window.push(rest, 0.004)).last(), 1e-9)
    }

    @Test
    fun historyUsesSeparateRecentAndEarlierSamplesAndRestartsAfterAGap() {
        val windows = HistorySpeedWindows(0.5)
        val earlier = doubleArrayOf(10.0, 0.0, 0.0, 0.0, 0.0, 2049.0)
        val recent = doubleArrayOf(20.0, 0.0, 0.0, 0.0, 0.0, 2049.0)
        val raw = doubleArrayOf(30.0, 0.0, 0.0, 0.0, 0.0, 2049.0)
        repeat(50) { assertNull(windows.push(raw, earlier, 0.01)) }
        repeat(99) { assertNull(windows.push(raw, recent, 0.01)) }
        val features = checkNotNull(windows.push(raw, recent, 0.01))
        assertEquals(30.0, features[0], 1e-9)
        assertEquals(20.0, features[RAW_FEATURE_COUNT], 1e-9)
        assertEquals(10.0, features[2 * RAW_FEATURE_COUNT], 1e-9)
        repeat(49) { assertNull(windows.push(raw, recent, 0.01)) }
        assertNotNull(windows.push(raw, recent, 0.01))
        windows.reset()
        repeat(149) { assertNull(windows.push(raw, recent, 0.01)) }
        assertNotNull(windows.push(raw, recent, 0.01))
    }

    @Test
    fun countdownExcludesSamplesAndAllSixConditionsTrainAndReload() {
        val prefs = Prefs(MemoryPreferences())
        val trainer = createImuTraining(prefs)
        var now = 1_000L
        for (case in legacyRawSpeedCases) {
            val raw = ShortArray(6)
            trainer.startCase(case, now)
            assertEquals(15, trainer.state(now).seconds)
            repeat(1_500) { i ->
                raw[0] = (if (i % 50 < 25) 1_000 else -1_000).toShort()
                trainer.push(raw, 0, 0.01, now + i * 10.0)
            }
            now += RAW_PREPARE_MS
            assertFalse(trainer.state(now).preparing)
            assertEquals(60, trainer.state(now).seconds)
            repeat(6_000) { i ->
                raw[0] = ((if (i % 50 < 25) 100 else -100) * case.speed).toInt().toShort()
                raw[3] = (case.grade * 20).toInt().toShort()
                raw[5] = 2049
                trainer.push(raw, 0, 0.01, now + i * 10.0)
            }
            now += 60_000
            assertTrue(case in trainer.state(now).completed)
            assertFalse(trainer.state(now).busy)
        }
        val restored = createImuTraining(prefs)
        assertEquals(legacyRawSpeedCases.toSet(), restored.state(0L).completed)
        assertTrue(prefs.loadRawSpeedCases(SpeedInput.RAW).values.flatten().all { it.features.size == RAW_FEATURE_COUNT })
    }

    @Test
    fun archivesAndRestoresRawImuForTheTreadmillModel() {
        val prefs = Prefs(MemoryPreferences())
        prefs.setDeckAngleDegrees(1.0)
        val store = SessionStore(temp.newFolder())
        val cal = AccelCalibration(Vec3(0.08, 0.0, 0.0), Vec3(1.05, 1.0, 1.0), 1.0, 6)
        prefs.accelCalibration = cal
        val gyro = GyroCalibration(Vec3.ZERO, Vec3(1.02, 0.03, 0.0), Vec3(0.0, 1.0, 0.0), Vec3.EZ)
        prefs.gyroCalibration = gyro
        val trainer = createImuTraining(prefs, store)
        val rest = shortArrayOf(30, 0, 0, 0, 0, 2049)
        repeat(800) { trainer.push(rest, 0, 0.00125, it * 1.25, it.toLong()) }

        val cases = listOf(RawSpeedCase(0.75, 6.25)) + legacyRawSpeedCases.drop(1)
        var now = 10_000L
        for (case in cases) {
            if (case == cases.first()) trainer.startCase(case, now, TrainingFoot.Right) else trainer.startCase(case, now)
            // One window before collection and one rejected quiet window during collection.
            repeat(1600) { i -> trainer.push(rest, 0, 0.00125, now + i * 1.25, i.toLong()) }
            now += RAW_PREPARE_MS
            repeat(1600) { i -> trainer.push(rest, 0, 0.00125, now + i * 1.25, (1600 + i).toLong()) }
            repeat(46_400) { i ->
                val raw = shortArrayOf(
                    (30 + (if (i % 400 < 200) 100 else -100) * case.speed).toInt().toShort(),
                    0, 0, (case.grade * 20).toInt().toShort(), 0, 2049,
                )
                trainer.push(raw, 0, 0.00125, now + 2_000 + i * 1.25, (3200 + i).toLong())
            }
            now += 60_000
            trainer.push(rest, 0, 0.00125, now.toDouble(), 49_600)
            assertTrue(case in trainer.state(now).completed)
        }

        val sessions = store.list()
        assertEquals(6, sessions.size)
        assertTrue(sessions.all { it.isMlTraining })
        val case = cases.first()
        val record = sessions.single { it.name == "6축 ML · ${case.title}" }
        assertEquals(TrainingFoot.Right, record.trainingFoot)
        assertTrue(sessions.filter { it.id != record.id }.all { it.trainingFoot == TrainingFoot.Left })
        assertEquals(0, record.strides)
        assertEquals(listOf(6.3), record.labelsKmh)
        assertEquals(listOf(Math.round((0.75 + prefs.deckOffsetPct) * 10) / 10.0), record.gradesPct)
        assertEquals(formatUs("6축 ML · 0.75%% (실측 %.2f%%) · 6.25 km/h", 0.75 + prefs.deckOffsetPct), trainingListTitle(record))
        store.rename(record.id, "오른발 기준 기록")
        assertNull(trainingListTitle(store.list().single { it.id == record.id }))
        val first = File(store.root, record.id)
        val raw = File(first, "raw.csv").readLines()
        assertEquals(46_401, raw.size)
        assertEquals("3200,655,0,0,15,0,2049", raw[1])
        val completeRaw = File(first, "raw_all.csv").readLines()
        assertEquals(48_001, completeRaw.size)
        assertEquals("idx,gx,gy,gz,ax,ay,az,dt_sec,foot", completeRaw.first())
        assertEquals("1600,30,0,0,0,0,2049,0.00125,right", completeRaw[1])
        assertEquals("3200,655,0,0,15,0,2049,0.00125,right", completeRaw[1601])
        assertEquals(30, File(first, "training_windows.csv").readLines().size)
        val label = LabelLog.read(first).events.first()
        assertEquals(6.25, label.labelKmh!!, 0.00125)
        assertEquals(0.75, label.displayGradePct!!, 1e-9)
        assertEquals(0.75 + prefs.deckOffsetPct, label.gradePct!!, 1e-9)
        assertNull(SessionReplay.readMetaAccelCal(first))
        assertNull(SessionReplay.readMetaGyroCal(first))
        SessionReplay.run(first, AccelCalibration.IDENTITY, writeCsv = false)

        val replay = runBlocking { TrainingSpeedReplayReader.replay(first, fittedTreadmillModel()) }
        assertEquals(58.0, replay.durationSeconds, 1e-6)
        assertEquals(6.25, requireNotNull(replay.referenceKmh), 1e-6)
        assertEquals(0.75 + prefs.deckOffsetPct, replay.referenceGradePct!!, 1e-9)
        val series = replay.series.single()
        assertEquals(TREADMILL_STRIDE_TITLE, series.title)
        assertTrue(series.points.any { it.speedKmh != null })
        assertTrue(series.points.filter { it.speedKmh != null }.all { it.metrics?.gradePct != null && it.metrics.cadenceRpm != null })
        assertEquals(raw, File(first, "raw.csv").readLines())
        assertEquals(completeRaw, File(first, "raw_all.csv").readLines())

        val rebuilt = runBlocking { ArchivedImuTraining.load(store) }
        assertEquals(setOf(SpeedInput.RAW), rebuilt.speedCases.keys)
        assertEquals(6, rebuilt.speedCases.getValue(SpeedInput.RAW).size)
        assertEquals(label.gradePct!!, rebuilt.metricExamples.getValue(record.id).gradePct!!, 1e-9)
        assertEquals(120.0, rebuilt.metricExamples.getValue(record.id).cadenceRpm!!, 2.0)
        assertNull(prefs.loadRawSpeedCase(case, SpeedInput.HISTORY))
        assertNull(prefs.loadRawSpeedCase(case, SpeedInput.PARTIAL))
        assertNull(prefs.loadRawSpeedCase(case, SpeedInput.FULL))
        val archived = HistorySpeedArchive.load(store, cases)
        assertTrue(archived.isEmpty())

    }

    @Test
    fun stationarySamplesTimeOutWithoutTraining() {
        val trainer = createImuTraining(Prefs(MemoryPreferences()))
        trainer.startCase(legacyRawSpeedCases.first(), 0L)
        val raw = shortArrayOf(0, 0, 0, 0, 0, 2049)
        repeat(6_000) { i -> trainer.push(raw, 0, 0.01, RAW_PREPARE_MS + i * 10.0) }
        assertEquals(1, trainer.state(74_999).seconds)
        assertFalse(trainer.state(90_000).busy)
        assertTrue(trainer.state(90_000).completed.isEmpty())
        assertNull(trainer.motion)
    }

    @Test
    fun learnsTenContinuousSecondsOnATiltedShoeAndKeepsZeroSpeedExamples() {
        val prefs = Prefs(MemoryPreferences())
        val trainer = createImuTraining(prefs)
        val rest = shortArrayOf(40, 0, 0, 1_024, 0, 1_774)
        trainer.startRest(0L)
        repeat(500) { trainer.push(rest, 0, 0.01, it * 10.0) }
        assertEquals(5, trainer.state(5_000).seconds)
        trainer.push(shortArrayOf(1_000, 0, 0, 1_024, 0, 1_774), 0, 0.01, 5_000.0)
        assertEquals(10, trainer.state(5_010).seconds)
        repeat(999) { trainer.push(rest, 0, 0.01, 5_010 + it * 10.0) }
        assertTrue(trainer.state(15_000).learningRest)
        assertFalse(trainer.state(15_000).restLearned)
        trainer.push(rest, 0, 0.01, 15_000.0)
        assertFalse(trainer.state(15_010).busy)
        assertTrue(trainer.state(15_010).restLearned)
        assertEquals(1, trainer.savedRestCaptures)

        val raw = checkNotNull(prefs.loadRawSpeedCase(RawSpeedCase.stationary, SpeedInput.RAW))
        assertEquals(5, raw.size)
        assertTrue(raw.all { it.speedMps == 0.0 && it.features[3] > 1_000 })
        assertNull(prefs.loadRawSpeedCase(RawSpeedCase.stationary, SpeedInput.PARTIAL))
        val restored = createImuTraining(prefs)
        assertTrue(restored.state(0L).restLearned)
        assertEquals(0, restored.savedRestCaptures)
        assertFalse(restored.modelReady)
    }

    @Test
    fun programStationaryExamplesAreCommittedOnlyWhenSaved() {
        val prefs = Prefs(MemoryPreferences())
        val trainer = createImuTraining(prefs)
        val stationary = RawSpeedCase.stationary
        val raw = shortArrayOf(40, 0, 0, 1024, 0, 1774)

        trainer.beginProgram()
        trainer.startRest(0L)
        repeat(1000) { index -> trainer.push(raw, 0, 0.01, index * 10.0) }
        assertEquals(1, trainer.savedRestCaptures)
        assertNull(prefs.loadRawSpeedCase(stationary, SpeedInput.RAW))
        trainer.finishProgram(false)
        assertFalse(trainer.state(10_000).restLearned)

        trainer.beginProgram()
        trainer.startRest(20_000L)
        repeat(1000) { index -> trainer.push(raw, 0, 0.01, 20_000 + index * 10.0) }
        assertNull(prefs.loadRawSpeedCase(stationary, SpeedInput.RAW))
        trainer.finishProgram(true)
        val saved = checkNotNull(prefs.loadRawSpeedCase(stationary, SpeedInput.RAW))
        assertEquals(5, saved.size)
        assertTrue(trainer.state(30_000).restLearned)

        trainer.beginProgram()
        trainer.startRest(40_000L)
        val changed = shortArrayOf(0, 20, 0, 0, 0, 2048)
        repeat(1000) { index -> trainer.push(changed, 0, 0.01, 40_000 + index * 10.0) }
        assertEquals(3, trainer.savedRestCaptures)
        trainer.finishProgram(false)
        val restored = checkNotNull(prefs.loadRawSpeedCase(stationary, SpeedInput.RAW))
        assertTrue(saved.zip(restored).all { (before, after) -> before.features.contentEquals(after.features) })
    }

    @Test
    fun activeModelRequiresTwoSecondsOfSignalAndClearsOnInclineChangeOrDisconnect() {
        val trainer = createImuTraining(Prefs(MemoryPreferences()))
        trainer.setModel(fittedTreadmillModel())
        val incline = TreadmillIncline(1.8, 4.0)
        repeat(200) { i ->
            val raw = shortArrayOf(if (i % 50 < 25) 725 else -725, 0, 0, 0, 0, 2049)
            trainer.push(raw, 0, 0.01, i * 10.0, treadmillIncline = incline)
        }
        assertNotNull(trainer.motion)
        trainer.push(shortArrayOf(725, 0, 0, 0, 0, 2049), 0, 0.01, 2_000.0, treadmillIncline = incline.copy(settingPct = 6.0))
        assertNull(trainer.motion)
        repeat(199) { i ->
            val raw = shortArrayOf(if (i % 50 < 25) 725 else -725, 0, 0, 0, 0, 2049)
            trainer.push(raw, 0, 0.01, 2_010 + i * 10.0, treadmillIncline = incline.copy(settingPct = 6.0))
        }
        assertNotNull(trainer.motion)
        trainer.interrupt(disconnected = true)
        assertNull(trainer.motion)
    }

    @Test
    fun twoHiddenLayersLearnAnInteractionOnUnseenFeatureCombinations() {
        fun example(x: Double, y: Double) = RawSpeedExample(
            DoubleArray(RAW_FEATURE_COUNT).apply {
                this[0] = x
                this[1] = y
            },
            2.5 + 0.8 * x * y,
        )
        val training = (-5..5).flatMap { x -> (-5..5).map { y -> example(x / 5.0, y / 5.0) } }
        val validation = (-5..4).flatMap { x -> (-5..4).map { y -> example((x + 0.5) / 5, (y + 0.5) / 5) } }
        val ridge = Ridge.fit(training.map { it.features }, training.map { it.speedMps }.toDoubleArray(), lambda = 0.1)
        val neural = checkNotNull(NeuralSpeedModel.fit(training))
        val ridgeError = validation.map { abs(ridge.predict(it.features) - it.speedMps) }.average()
        val neuralError = validation.map { abs(neural.predict(it.features) - it.speedMps) }.average()
        assertTrue("neural MAE: $neuralError, ridge MAE: $ridgeError", neuralError < ridgeError * 0.5)
    }

    @Test
    fun cancellingExerciseDiscardsAcceptedWindowsAndAllowsRetry() {
        val prefs = Prefs(MemoryPreferences())
        val store = SessionStore(temp.newFolder())
        val trainer = createImuTraining(prefs, store) { error("Canceled workout was submitted for training.") }
        val case = RawSpeedCase(0, 9)
        trainer.startCase(case, 0L)
        repeat(200) { i ->
            val raw = shortArrayOf(if (i % 50 < 25) 900 else -900, 0, 0, 0, 0, 2049)
            trainer.push(raw, 0, 0.01, RAW_PREPARE_MS + i * 10.0, i.toLong())
        }
        trainer.cancel("취소")

        assertTrue(store.list().isEmpty())
        assertTrue(File(store.root, ".imu-training").listFiles().orEmpty().isEmpty())
        assertNull(prefs.loadRawSpeedCase(case, SpeedInput.RAW))
        trainer.startCase(case, 20_000L)
        assertEquals(case, trainer.state(20_000L).activeCase)
    }

    @Test
    fun validationCaptureIsStoredWithoutUpdatingTraining() = runBlocking {
        val prefs = Prefs(MemoryPreferences())
        val store = SessionStore(temp.newFolder())
        val trainer = createImuTraining(prefs, store) { error("Validation recording triggered automatic training.") }
        val case = RawSpeedCase(1, 7)
        trainer.startCase(case, 0L, purpose = TreadmillCapture.Validation, gait = TreadmillGait.Running)
        repeat(6000) { i ->
            val raw = shortArrayOf(if (i % 50 < 25) 900 else -900, 0, 0, 0, 0, 2049)
            trainer.push(raw, 0, 0.01, RAW_PREPARE_MS + i * 10.0, i.toLong())
        }
        val state = trainer.state(RAW_PREPARE_MS + 61_000)
        val record = store.list().single()
        assertTrue(record.validationOnly)
        assertEquals("달리기", record.trainingGait)
        assertFalse(case in state.completed)
        assertNull(prefs.loadRawSpeedCase(case, SpeedInput.RAW))
        assertTrue(ArchivedImuTraining.load(store).metricExamples.isEmpty())
        assertTrue(MotionTrainingData.load(store).running.isEmpty())
    }

    @Test
    fun replayUsesStoredSampleCountAndResetsAtAGapInsideAnAcceptedWindow() {
        val store = SessionStore(temp.newFolder())
        val incline = TreadmillIncline(1.8, 5.0)
        val archive = ImuTrainingArchive(store, RawSpeedCase(5, 9), incline, 2.5, SpeedCorrections(null, null, null), TrainingFoot.Left)
        repeat(3200) { sample ->
            val index = (sample + if (sample < 80) 0 else 9).toLong()
            val raw = shortArrayOf(if (sample % 400 < 200) 900 else -900, 0, 0, 0, 0, 2049)
            archive.push(index, raw, 0, 0.00125)
            if ((sample + 1) % 1600 == 0) archive.acceptWindow()
        }
        val dir = File(store.root, checkNotNull(archive.close(publish = true)))
        val model = fittedTreadmillModel()
        val replay = runBlocking { TrainingSpeedReplayReader.replay(dir, model) }

        assertEquals(4.0, replay.durationSeconds, 1e-8)
        assertEquals(incline, replay.treadmillIncline)
        assertEquals(incline.actualGradePct, replay.referenceGradePct!!, 1e-8)
        val points = replay.series.first().points
        assertNull(points.first().speedKmh)
        assertEquals(0.1, points.first().seconds, 1e-8)
        assertEquals(2.1, points.first { it.speedKmh != null }.seconds, 1e-8)

        val meta = File(dir, "meta.txt")
        meta.writeText(meta.readLines().filterNot {
            it.startsWith("initial_incline_degrees=") || it.startsWith("treadmill_grade_pct=")
        }.joinToString("\n", postfix = "\n"))
        val legacyReplay = runBlocking { TrainingSpeedReplayReader.replay(dir, model) }
        assertEquals(incline.initialAngleDegrees, legacyReplay.treadmillIncline!!.initialAngleDegrees, 1e-8)
        assertEquals(incline.settingPct, legacyReplay.treadmillIncline.settingPct, 1e-8)
    }

    @Test
    fun completedExerciseProvidesLabeledStridesForTrainingWithoutAnotherRecording() {
        val directory = temp.newFolder()
        val store = SessionStore(File(directory, "sessions"))
        val modelStore = ModelStore(File(directory, "model.json"))
        val prefs = Prefs(MemoryPreferences())
        val completed = mutableListOf<String>()
        val trainer = createImuTraining(prefs, store) { id ->
            assertTrue(store.replayExercise(id).labeled > 0)
            modelStore.save(Trainer.train(store.loadLabeled(), 123L))
            completed += id
        }
        val case = RawSpeedCase(0, 9)
        val speedMps = case.speed / 3.6
        val config = Sim.Cfg(speedMps)
        val accelScale = Sim.G * PodProtocol.ACC_G_PER_LSB
        val gyroScale = Math.toRadians(PodProtocol.GYRO_DPS_PER_LSB)
        val dt = 1.0 / config.odrHz
        val raw = ShortArray(6)
        trainer.startCase(case, 0L)
        for (sample in Sim.samples(config)) {
            raw[0] = (sample.gyro.x / gyroScale).roundToInt().toShort()
            raw[1] = (sample.gyro.y / gyroScale).roundToInt().toShort()
            raw[2] = (sample.gyro.z / gyroScale).roundToInt().toShort()
            raw[3] = (sample.acc.x / accelScale).roundToInt().toShort()
            raw[4] = (sample.acc.y / accelScale).roundToInt().toShort()
            raw[5] = (sample.acc.z / accelScale).roundToInt().toShort()
            trainer.push(raw, 0, dt, RAW_PREPARE_MS + sample.index * dt * 1_000, sample.index)
        }
        assertFalse(trainer.state(75_250L).busy)
        val id = completed.single()
        val data = store.loadLabeled()
        assertTrue(data.all { it.session == id && it.labelMps == speedMps })
        val model = checkNotNull(modelStore.load())
        assertEquals(data.size, model.strideCount)
        assertEquals(speedMps, data.map { model.calibrated(it.stride) }.average(), 0.1)
        assertNull(model.ml)

        val replay = runBlocking { TrainingSpeedReplayReader.replay(File(store.root, id), fittedTreadmillModel()) }
        val output = replay.series.single()
        assertEquals(TREADMILL_STRIDE_TITLE, output.title)
        assertNotNull(output.meanKmh)
        assertTrue(output.points.any { it.strideMotion != null && it.metrics?.cadenceRpm != null })
        assertEquals(config.cadenceSpm / 2, replay.cadenceRpm!!, 2.0)
        val dynamics = checkNotNull(replay.dynamics)
        assertTrue(dynamics.stepLengthM > 0.0)
        assertTrue(dynamics.groundContactMs!! > 0.0)
        assertTrue(dynamics.footVerticalM > 0.0)
        assertTrue(dynamics.footVerticalRatioPct > 0.0)
    }

    @Test
    fun learnsGradeAndCadenceIndependentlyAndPurgesOnlyOlderModels() {
        val sp = MemoryPreferences()
        val oldRestKey = "ml_v${ML_MODEL_VERSION - 1}_speed_RAW_${RawSpeedCase.stationary.key}"
        val olderRestKey = "ml_v3_speed_RAW_${RawSpeedCase.stationary.key}"
        val restRow = List(MAGNITUDE_RAW_FEATURE_COUNT) { 0.0 }.joinToString(",")
        val oldLandingKey = "ml_v${ML_MODEL_VERSION - 1}_landing"
        sp.edit().putString("raw_speed_v1_0_6", "old").putString("ml_v2_metrics", "old").putString(oldLandingKey, "old")
            .putString(olderRestKey, """{"speedMps":0,"windows":[[$restRow],[$restRow]]}""")
            .putString(oldRestKey, """{"speedMps":0,"windows":[[$restRow]]}""")
            .putString("ml_v${ML_MODEL_VERSION + 1}_metrics", "future").putFloat("deck_offset_pct", 3.0f).commit()
        val prefs = Prefs(sp)
        assertFalse(sp.contains("raw_speed_v1_0_6"))
        assertFalse(sp.contains("ml_v2_metrics"))
        assertFalse(sp.contains(oldLandingKey))
        assertFalse(sp.contains(oldRestKey))
        assertFalse(sp.contains(olderRestKey))
        assertEquals(1, prefs.loadRawSpeedCase(RawSpeedCase.stationary, SpeedInput.RAW)?.size)
        assertTrue(sp.contains("ml_v${ML_MODEL_VERSION + 1}_metrics"))
        assertEquals(3.0, prefs.deckOffsetPct, 1e-9)

        val modelsFile = File(temp.newFolder(), "model.json")
        modelsFile.writeText("""{"model_version":${ML_MODEL_VERSION - 1},"feature_version":1}""")
        assertNull(ModelStore(modelsFile).load())
        assertFalse(modelsFile.exists())

        val examples = (1..8).associate { n ->
            val motion = checkNotNull(StrideMotion.fromBelt(2.5, n.toDouble(), 0.7))
            "record-$n" to ImuMetricExample(
                DoubleArray(RAW_FEATURE_COUNT) { n.toDouble() }, n.toDouble(), 70.0 + 3 * n,
                calibratedFeatures = mapOf(SpeedInput.PARTIAL to DoubleArray(RAW_FEATURE_COUNT) { n * 2.0 }),
                windowsByInput = mapOf(SpeedInput.PARTIAL to listOf(DoubleArray(RAW_FEATURE_COUNT) { n * 2.0 + 0.25 })),
                strideMotion = listOf(StrideMotionExample(DoubleArray(RAW_FEATURE_COUNT) { n.toDouble() }, motion)),
                treadmillIncline = TreadmillIncline(1.8, n.toDouble()),
                zuptSpeed = ZuptCalibrationExample(2.0, 2.5),
            )
        }
        prefs.replaceArchivedTraining(emptyMap(), examples)
        val restored = Prefs(sp).loadImuMetricExamples()
        val heldOut = restored.getValue("record-5")
        val models = ImuMetricModels.fit(restored.filterKeys { it != "record-5" }.values) { it.featuresFor(SpeedInput.PARTIAL) }
        val features = checkNotNull(heldOut.featuresFor(SpeedInput.PARTIAL))
        assertEquals(10.0, features.first(), 1e-9)
        assertEquals(10.25, heldOut.windowsByInput.getValue(SpeedInput.PARTIAL).single().first(), 1e-9)
        assertEquals(5.0, heldOut.strideMotion.single().motion.gradePct, 1e-9)
        assertEquals(TreadmillIncline(1.8, 5.0), heldOut.treadmillIncline)
        assertEquals(ZuptCalibrationExample(2.0, 2.5), heldOut.zuptSpeed)
        assertEquals(heldOut.gradePct!!, models.grade!!.predict(features), 0.2)
        assertEquals(heldOut.cadenceRpm!!, models.cadence!!.predict(features), 0.5)
        assertFalse(prefs.needsReplayMetricUpgrade())
        sp.edit().remove("ml_v${ML_MODEL_VERSION}_metrics_incline")
            .putBoolean("ml_v${ML_MODEL_VERSION}_metrics_motion", true).commit()
        assertTrue(prefs.needsReplayMetricUpgrade())
        prefs.upgradeReplayMetricExamples(examples)
        assertFalse(prefs.needsReplayMetricUpgrade())
    }

    @Test
    fun landingFramesKeepOriginalExtremaAndAssignTheirTimesToOneBin() {
        val bins = LandingFrames()
        val frames = mutableListOf<LandingFrame>()
        bins.reset(10.0)
        for (sample in listOf(1_000.0, 16_000.0, 7_000.0, 2_000.0, 3_000.0)) {
            bins.push(Vec3.ZERO, Vec3(sample, 0.0, 0.0), 0.002, frames::add)
        }
        assertEquals(2, frames.size)
        val first = checkNotNull(frames[0].accelerationExtrema)
        val second = checkNotNull(frames[1].accelerationExtrema)
        val scale = PodProtocol.ACC_G_PER_LSB
        assertEquals(10.0025, frames[0].seconds, 1e-9)
        assertEquals(8_200 * scale, frames[0].acceleration, 1e-9)
        assertEquals(1_000 * scale, first.minimumG, 1e-9)
        assertEquals(0.0, first.minimumOffsetSeconds, 1e-9)
        assertEquals(16_000 * scale, first.maximumG, 1e-9)
        assertEquals(0.002, first.maximumOffsetSeconds, 1e-9)
        assertEquals(3_400 * scale, frames[1].acceleration, 1e-9)
        assertEquals(2_000 * scale, second.minimumG, 1e-9)
        assertEquals(0.001, second.minimumOffsetSeconds, 1e-9)
        assertEquals(3_000 * scale, second.maximumG, 1e-9)
        assertEquals(0.003, second.maximumOffsetSeconds, 1e-9)
    }

    @Test
    fun landingModelRestoresItsVersionAndRejectsOtherImpacts() {
        fun simulatedCandidates(peak: Double) = landingCandidates(List(180) { i ->
            when (i) {
                30, 110 -> LandingFrame(i * 0.005, 8.0 + peak, 600.0, 10.0 + peak, 300.0)
                70, 142 -> LandingFrame(i * 0.005, 2.5, 100.0, 1.0, 10.0)
                else -> LandingFrame(i * 0.005, 1.0, 40.0, 0.1, 4.0)
            }
        })
        val rows = List(20) { simulatedCandidates(it / 10.0) }.flatten().map { candidate ->
            LandingExample(candidate.features, candidate.frame == 30 || candidate.frame == 110)
        }
        val model = checkNotNull(LandingModel.fit(rows))
        val candidates = simulatedCandidates(0.55)
        assertEquals(listOf(30, 110), model.detect(candidates))
        assertEquals(listOf(30, 110), LandingModel.decode(model.encode())?.detect(candidates))
        assertNull(LandingModel.decode(model.encode().replaceFirst("v$ML_MODEL_VERSION", "v${ML_MODEL_VERSION - 1}")))
    }

    @Test
    fun cadenceEstimatorUsesGyroCyclesAndRejectsStationaryData() {
        val estimator = ImuCadenceEstimator()
        val stationary = ImuCadenceEstimator()
        val period = 0.71
        repeat(1300) { index ->
            val phase = 2.0 * Math.PI * index * 0.01 / period
            estimator.push(Vec3(800 * sin(phase), 400 * cos(phase), 350 * sin(2 * phase)), 0.01)
            stationary.push(Vec3(20.0, -30.0, 70.0), 0.01)
        }
        assertEquals(60.0 / period, estimator.estimateRpm()!!, 0.5)
        assertNull(stationary.estimateRpm())
    }

    @Test
    fun strideNeuralNetworkLearnsPeriodAndSignedDisplacement() {
        fun row(x: Double, y: Double, z: Double): StrideMotionExample {
            val features = DoubleArray(RAW_FEATURE_COUNT)
            features[0] = x
            features[1] = y
            features[2] = z
            return StrideMotionExample(features, checkNotNull(StrideMotion.fromBelt(2.5 + 0.35 * x, 4.0 * y, 0.70 + 0.06 * z)))
        }
        val training = (-1..1).flatMap { x ->
            (-1..1).flatMap { y -> (-1..1).map { z -> row(x.toDouble(), y.toDouble(), z.toDouble()) } }
        }.map { ImuMetricExample(it.features, null, null, strideMotion = listOf(it)) }
        assertNull(NeuralStrideModel.fit(training.take(2)))
        val test = row(0.25, -0.65, 0.45)
        val fitted = checkNotNull(NeuralStrideModel.fit(training))
        val result = checkNotNull(fitted.predict(test.features))
        assertEquals(2.5 + 0.35 * 0.25, test.motion.speedMps, 1e-9)
        assertEquals(-2.6, test.motion.gradePct, 1e-9)
        assertEquals(test.motion.speedMps, result.speedMps, 0.2)
        assertEquals(test.motion.gradePct, result.gradePct, 1.2)
        assertEquals(test.motion.cadenceRpm, result.cadenceRpm, 5.0)
        assertTrue(result.verticalMetres < 0.0)
    }

    @Test
    fun treadmillStrideNetworkUsesBothInclineInputsAndIgnoresAnUntrainedAngle() {
        val features = DoubleArray(RAW_FEATURE_COUNT)
        fun row(angle: Double, setting: Double): ImuMetricExample {
            val incline = TreadmillIncline(angle, setting)
            val motion = checkNotNull(StrideMotion.fromBelt(2.5, incline.actualGradePct, 0.65))
            return ImuMetricExample(features, incline.actualGradePct, null,
                strideMotion = List(8) { StrideMotionExample(features, motion) }, treadmillIncline = incline)
        }
        val examples = (-2..2).flatMap { i -> (-2..2).map { row(i.toDouble(), it * 3.0) } }
        assertNull(NeuralStrideModel.fitTreadmill(examples.map { it.copy(treadmillIncline = null) }))
        val model = checkNotNull(NeuralStrideModel.fitTreadmill(examples))
        assertNull(model.predict(features))
        for (incline in listOf(TreadmillIncline(-1.0, 3.0), TreadmillIncline(1.0, 3.0), TreadmillIncline(1.0, 6.0))) {
            assertEquals(incline.actualGradePct, model.predict(features, incline)!!.gradePct, 1.2)
        }

        val singleAngleModel = checkNotNull(NeuralStrideModel.fitTreadmill(examples.filter { it.treadmillIncline?.initialAngleDegrees == 0.0 }))
        assertEquals(
            singleAngleModel.predict(features, TreadmillIncline(0.0, 3.0)),
            singleAngleModel.predict(features, TreadmillIncline(3.0, 3.0)),
        )
    }
    private fun fittedTreadmillModel(): NeuralStrideModel = checkNotNull(
        NeuralStrideModel.fitTreadmill((0..4).map { grade ->
            val incline = TreadmillIncline(1.8, grade * 2.0)
            val motion = checkNotNull(StrideMotion.fromBelt(2.5, incline.actualGradePct, 0.7))
            val features = DoubleArray(RAW_FEATURE_COUNT)
            ImuMetricExample(features, incline.actualGradePct, 60.0 / 0.7,
                strideMotion = List(8) { StrideMotionExample(features, motion) }, treadmillIncline = incline)
        })
    )

}
