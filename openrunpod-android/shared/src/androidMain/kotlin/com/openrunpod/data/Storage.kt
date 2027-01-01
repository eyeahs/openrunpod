package com.openrunpod.data

import com.openrunpod.ui.localized
import com.openrunpod.pipeline.RunningProgramOptions
import com.openrunpod.pipeline.runningTargetRange
import com.openrunpod.pipeline.MAX_RUNNING_STRIDES
import com.openrunpod.ml.MAX_EXERCISE_SPEED_KMH
import com.openrunpod.pipeline.DEFAULT_RUNNING_TARGET

import com.openrunpod.protocol.PodProtocol

import android.content.Context
import android.content.SharedPreferences
import com.openrunpod.intervals.LocalIntervalPreset
import com.openrunpod.intervals.LocalIntervals
import com.openrunpod.algo.AccelCalibration
import com.openrunpod.algo.GyroCalibration
import com.openrunpod.algo.Vec3
import com.openrunpod.ml.LinearModel
import com.openrunpod.ml.ImuMetricExample
import com.openrunpod.ml.ML_MODEL_VERSION
import com.openrunpod.ml.MOTION_FEATURE_COUNT
import com.openrunpod.ml.MOTION_WINDOWS_PER_LABEL
import com.openrunpod.ml.MotionLabel
import com.openrunpod.ml.LEGACY_RAW_FEATURE_COUNT
import com.openrunpod.ml.MAGNITUDE_RAW_FEATURE_COUNT
import com.openrunpod.ml.HISTORY_FEATURE_COUNT
import com.openrunpod.ml.MIN_HISTORY_WINDOWS_PER_CASE
import com.openrunpod.ml.MIN_RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RAW_TRAINING_SECONDS
import com.openrunpod.ml.RAW_FEATURE_COUNT
import com.openrunpod.ml.REST_TRAINING_SECONDS
import com.openrunpod.ml.TEMPORAL_RAW_FEATURE_COUNT
import com.openrunpod.ml.RAW_WINDOWS_PER_CASE
import com.openrunpod.ml.RAW_WINDOW_SECONDS
import com.openrunpod.ml.HISTORY_WINDOW_SECONDS
import com.openrunpod.ml.RawSpeedCase
import com.openrunpod.ml.RawSpeedExample
import com.openrunpod.ml.SpeedInput
import com.openrunpod.ml.SpeedModel
import com.openrunpod.ml.StrideFeatures
import com.openrunpod.ml.StrideMotion
import com.openrunpod.ml.StrideMotionExample
import com.openrunpod.ml.TreadmillIncline
import com.openrunpod.ml.ZuptCalibrationExample
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.math.tan

/** The UI and service read the same settings snapshot from SharedPreferences. */
class Prefs internal constructor(
    private val sp: SharedPreferences,
) : SettingsRepository {
    constructor(context: Context) : this(context.getSharedPreferences("openrunpod", Context.MODE_PRIVATE))

    private val mutableSettings = MutableStateFlow(readSettings())
    override val settings = mutableSettings.asStateFlow()

    // SharedPreferences holds listeners weakly. Keep a strong reference for the app's lifetime.
    private val listener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            mutableSettings.value = readSettings()
        }

    init {
        val oldKeys = sp.all.keys.filter { key ->
            key.startsWith("raw_speed_v1_") || key.startsWith("raw_speed_v2_") ||
                ML_KEY_VERSION.find(key)?.groupValues?.get(1)?.toIntOrNull()?.let { it < ML_MODEL_VERSION } == true
        }
        if (oldKeys.isNotEmpty()) sp.edit().apply {
            val key = rawSpeedKey(RawSpeedCase.stationary, SpeedInput.RAW)
            if (!sp.contains(key)) {
                val samples = (ML_MODEL_VERSION - 1 downTo 3).firstNotNullOfOrNull { version ->
                    val oldKey = "ml_v${version}_speed_RAW_${RawSpeedCase.stationary.key}"
                    sp.getString(oldKey, null)?.takeIf { decodeRawSpeedCase(it, RawSpeedCase.stationary, SpeedInput.RAW) != null }
                }
                samples?.let { putString(key, it) }
            }
            // Preserve compatible fallback examples while rebuilding the v9 model from archives.
            oldKeys.filter { old ->
                listOf("ml_v7_", "ml_v8_").any { prefix ->
                    old.startsWith(prefix + "speed_") || old == prefix + "metrics"
                }
            }.sorted().groupBy { it.removePrefix("ml_v7_").removePrefix("ml_v8_") }
                .forEach { (suffix, keys) ->
                    val newKey = "ml_v${ML_MODEL_VERSION}_$suffix"
                    if (newKey != key && !sp.contains(newKey)) (sp.all[keys.last()] as? String)?.let { putString(newKey, it) }
                }
            oldKeys.forEach(::remove)
        }.apply()
        sp.registerOnSharedPreferenceChangeListener(listener)
        mutableSettings.value = readSettings()
    }

    val deckOffsetPct: Double get() = settings.value.measurement.deckOffsetPct

    internal fun loadRawSpeedCases(input: SpeedInput): Map<RawSpeedCase, List<RawSpeedExample>> {
        val prefix = rawSpeedPrefix(input)
        return sp.all.keys.asSequence().filter { it.startsWith(prefix) }.mapNotNull { key ->
            val case = RawSpeedCase.fromKey(key.removePrefix(prefix)) ?: return@mapNotNull null
            loadRawSpeedCase(case, input)?.let { case to it }
        }.toMap()
    }

    internal fun loadRawSpeedCase(case: RawSpeedCase, input: SpeedInput): List<RawSpeedExample>? =
        decodeRawSpeedCase(sp.getString(rawSpeedKey(case, input), null), case, input)

    private fun decodeRawSpeedCase(json: String?, case: RawSpeedCase, input: SpeedInput): List<RawSpeedExample>? = runCatching {
        val data = JSONObject(json ?: return null)
        val speed = data.getDouble("speedMps")
        val rows = data.getJSONArray("windows")
        val rowCounts = when {
            case == RawSpeedCase.stationary && input == SpeedInput.HISTORY ->
                1..(REST_TRAINING_SECONDS / HISTORY_WINDOW_SECONDS).toInt()
            case == RawSpeedCase.stationary -> 1..(REST_TRAINING_SECONDS / RAW_WINDOW_SECONDS)
            input == SpeedInput.HISTORY -> MIN_HISTORY_WINDOWS_PER_CASE..RAW_TRAINING_SECONDS
            else -> MIN_RAW_WINDOWS_PER_CASE..RAW_WINDOWS_PER_CASE
        }
        val widths = if (input == SpeedInput.HISTORY) listOf(HISTORY_FEATURE_COUNT)
            else listOf(LEGACY_RAW_FEATURE_COUNT, TEMPORAL_RAW_FEATURE_COUNT, MAGNITUDE_RAW_FEATURE_COUNT, RAW_FEATURE_COUNT)
        require(speed.isFinite() && (if (case == RawSpeedCase.stationary) speed == 0.0 else speed > 0) &&
            rows.length() in rowCounts)
        List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            require(row.length() in widths)
            RawSpeedExample(DoubleArray(row.length()) { row.getDouble(it).also { value -> require(value.isFinite()) } }, speed)
        }
    }.getOrNull()

    internal fun saveRawSpeedCase(case: RawSpeedCase, data: Map<SpeedInput, List<RawSpeedExample>>) {
        val editor = sp.edit()
        data.forEach { (input, examples) ->
            editor.putString(rawSpeedKey(case, input), encodeRawSpeedExamples(examples))
        }
        editor.apply()
    }

    internal fun replaceArchivedTraining(
        speed: Map<SpeedInput, Map<RawSpeedCase, List<RawSpeedExample>>>,
        metrics: Map<String, ImuMetricExample>,
    ) {
        val editor = sp.edit()
        val prefixes = SpeedInput.entries.map(::rawSpeedPrefix)
        val stationary = SpeedInput.entries.map { rawSpeedKey(RawSpeedCase.stationary, it) }.toSet()
        sp.all.keys.filter { key -> key !in stationary && prefixes.any { key.startsWith(it) } }.forEach(editor::remove)
        speed.forEach { (input, cases) ->
            cases.forEach { (case, examples) -> editor.putString(rawSpeedKey(case, input), encodeRawSpeedExamples(examples)) }
        }
        editor.putString(ML_METRICS_KEY, encodeImuMetricExamples(metrics))
        editor.putBoolean(ML_METRICS_INCLINE_KEY, true)
        check(editor.commit()) { localized("재학습 결과를 저장하지 못했습니다.", "Could not save the retrained model.") }
    }

    internal fun workoutTrainingSelection() = WorkoutTrainingSelection(
        sp.getStringSet("workout_training_selected", emptySet()).orEmpty(),
        includePreviouslyApproved = !sp.getBoolean("workout_training_reselection_enabled", false),
    )

    internal fun markWorkoutTrainingSelected(id: String) {
        sp.edit().putStringSet("workout_training_selected", workoutTrainingSelection().ids + id).apply()
    }

    internal fun unlockWorkoutTrainingSelections() {
        sp.edit().remove("workout_training_selected")
            .putBoolean("workout_training_reselection_enabled", true).apply()
    }

    internal var temporalCutoffConfig: String?
        get() = sp.getString("treadmill_temporal_v2_cutoffs", null)
        set(value) = sp.edit().putString("treadmill_temporal_v2_cutoffs", value).apply()

    internal fun needsReplayMetricUpgrade() = !sp.getBoolean(ML_METRICS_INCLINE_KEY, false)

    internal fun upgradeReplayMetricExamples(metrics: Map<String, ImuMetricExample>) {
        sp.edit().putString(ML_METRICS_KEY, encodeImuMetricExamples(metrics)).putBoolean(ML_METRICS_INCLINE_KEY, true).apply()
    }

    private fun encodeImuMetricExamples(metrics: Map<String, ImuMetricExample>): String {
        val metricRows = JSONObject()
        metrics.forEach { (id, example) ->
            val row = JSONObject().put("features", example.features.asJsonArray())
            example.gradePct?.let { row.put("gradePct", it) }
            example.cadenceRpm?.let { row.put("rpm", it) }
            example.treadmillIncline?.let {
                row.put("initialInclineDegrees", it.initialAngleDegrees)
                row.put("treadmillGradePct", it.settingPct)
            }
            example.zuptSpeed?.let {
                row.put("rawZuptMps", it.rawMps)
                row.put("referenceMps", it.referenceMps)
            }
            val inputs = JSONObject()
            example.calibratedFeatures.forEach { (input, features) -> inputs.put(input.name, features.asJsonArray()) }
            row.put("inputs", inputs)
            example.strideFeatures?.let { row.put("strideFeatures", it.asJsonArray()) }
            val windows = JSONObject()
            example.windowsByInput.forEach { (input, features) -> windows.put(input.name, features.asJsonWindows()) }
            row.put("windows", windows)
            row.put("strideWindows", example.strideWindows.asJsonWindows())
            val motion = JSONArray()
            example.strideMotion.forEach { entry ->
                motion.put(JSONObject().put("features", entry.features.asJsonArray()).put("period", entry.motion.periodSeconds)
                    .put("horizontal", entry.motion.horizontalMetres).put("vertical", entry.motion.verticalMetres))
            }
            row.put("motion", motion)
            metricRows.put(id, row)
        }
        return metricRows.toString()
    }

    internal fun loadImuMetricExamples(): Map<String, ImuMetricExample> = runCatching {
        val root = JSONObject(sp.getString(ML_METRICS_KEY, "{}") ?: "{}")
        root.keys().asSequence().mapNotNull { id ->
            val row = root.optJSONObject(id) ?: return@mapNotNull null
            val rpm = row.optDouble("rpm").takeIf { it.isFinite() && it > 0.0 }
            val grade = row.optDouble("gradePct").takeIf(Double::isFinite)
            val raw = row.optJSONArray("features").featureVector(RAW_FEATURE_COUNT) ?: return@mapNotNull null
            val inputs = row.optJSONObject("inputs")
            val calibrated = SpeedInput.entries.filter { it != SpeedInput.RAW }.mapNotNull { input ->
                val width = if (input == SpeedInput.HISTORY) HISTORY_FEATURE_COUNT else RAW_FEATURE_COUNT
                inputs?.optJSONArray(input.name).featureVector(width)?.let { input to it }
            }.toMap()
            val stride = row.optJSONArray("strideFeatures").featureVector(StrideFeatures.NAMES.size)
            val windows = row.optJSONObject("windows")
            val byInput = SpeedInput.entries.associateWith { input ->
                val width = if (input == SpeedInput.HISTORY) HISTORY_FEATURE_COUNT else RAW_FEATURE_COUNT
                windows?.optJSONArray(input.name).featureWindows(width)
            }
            val strideWindows = row.optJSONArray("strideWindows").featureWindows(StrideFeatures.NAMES.size)
            val motion = row.optJSONArray("motion").strideMotionExamples()
            val angle = row.optDouble("initialInclineDegrees")
            val setting = row.optDouble("treadmillGradePct")
            val incline = if (angle.isFinite() && setting.isFinite()) TreadmillIncline(angle, setting) else null
            val rawZupt = row.optDouble("rawZuptMps")
            val reference = row.optDouble("referenceMps")
            val zupt = if (rawZupt.isFinite() && rawZupt > 0.0 && reference.isFinite() && reference > 0.0) {
                ZuptCalibrationExample(rawZupt, reference)
            } else null
            id to ImuMetricExample(raw, grade, rpm, calibrated, stride, byInput, strideWindows, motion, incline, zupt)
        }.toMap()
    }.getOrDefault(emptyMap())

    internal fun loadMotionWindows(): Map<MotionLabel, List<DoubleArray>> =
        MotionLabel.entries.filter { it.recordable }.associateWith { label ->
            runCatching {
                val rows = JSONArray(sp.getString(motionKey(label), "[]") ?: "[]")
                (0 until rows.length()).mapNotNull { index ->
                    val row = rows.optJSONArray(index) ?: return@mapNotNull null
                    val width = row.length()
                    if (width == RAW_FEATURE_COUNT || width == MOTION_FEATURE_COUNT) row.featureVector(width) else null
                }.takeLast(MOTION_WINDOWS_PER_LABEL)
            }.getOrDefault(emptyList())
        }

    internal fun saveMotionWindows(label: MotionLabel, windows: List<DoubleArray>) {
        if (!sp.edit().putString(motionKey(label), windows.asJsonWindows().toString()).commit()) {
            throw java.io.IOException(localized("동작 학습 기록을 저장하지 못했습니다.", "Could not save the motion training data."))
        }
    }

    private fun motionKey(label: MotionLabel) = "motion_windows_v1_${label.name}"

    private fun DoubleArray.asJsonArray() = JSONArray().apply { this@asJsonArray.forEach { put(it) } }

    private fun List<DoubleArray>.asJsonWindows() = JSONArray().apply { this@asJsonWindows.forEach { put(it.asJsonArray()) } }

    private fun JSONArray?.featureWindows(width: Int): List<DoubleArray> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONArray(it).featureVector(width) }

    private fun JSONArray?.featureVector(width: Int): DoubleArray? {
        if (this == null || length() != width) return null
        return DoubleArray(width) { optDouble(it) }.takeIf { it.all(Double::isFinite) }
    }

    private fun JSONArray?.strideMotionExamples(): List<StrideMotionExample> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index ->
            val row = optJSONObject(index) ?: return@mapNotNull null
            val features = row.optJSONArray("features").featureVector(RAW_FEATURE_COUNT) ?: return@mapNotNull null
            val period = row.optDouble("period")
            val horizontal = row.optDouble("horizontal")
            val vertical = row.optDouble("vertical")
            if (period !in 0.45..1.6 || !horizontal.isFinite() || horizontal <= 0.0 || !vertical.isFinite()) return@mapNotNull null
            StrideMotionExample(features, StrideMotion(period, horizontal, vertical))
        }
    }

    private fun encodeRawSpeedExamples(examples: List<RawSpeedExample>): String {
        val rows = JSONArray()
        examples.forEach { example -> rows.put(JSONArray().apply { example.features.forEach { put(it) } }) }
        return JSONObject().put("speedMps", examples.first().speedMps).put("windows", rows).toString()
    }

    private fun rawSpeedKey(case: RawSpeedCase, input: SpeedInput) = rawSpeedPrefix(input) + case.key

    private fun rawSpeedPrefix(input: SpeedInput) = "ml_v${ML_MODEL_VERSION}_speed_${input.name}_"

    private companion object {
        val ML_KEY_VERSION = Regex("^ml_v(\\d+)_")
        const val ML_METRICS_KEY = "ml_v${ML_MODEL_VERSION}_metrics"
        const val ML_METRICS_INCLINE_KEY = "ml_v${ML_MODEL_VERSION}_metrics_incline"
    }

    internal val treadmillJitterSeed: Long by lazy {
        if (sp.contains("treadmill_jitter_seed")) {
            sp.getLong("treadmill_jitter_seed", 0L)
        } else {
            kotlin.random.Random.nextLong().also { sp.edit().putLong("treadmill_jitter_seed", it).apply() }
        }
    }

    internal fun lastLocalIntervalPreset(): LocalIntervalPreset? =
        LocalIntervalPreset.entries.firstOrNull { it.key == sp.getString("interval_defaults_preset", null) }

    internal fun localIntervalDefaults(preset: LocalIntervalPreset?): LocalIntervals? {
        val parts = sp.getString("interval_defaults_${preset?.key ?: "last"}", null)?.split('|') ?: return null
        if (parts.size != 7) return null
        return LocalIntervals(
            parts[0].toDoubleOrNull() ?: return null,
            parts[1].toIntOrNull() ?: return null,
            parts[2].toIntOrNull() ?: return null,
            parts[3].toIntOrNull() ?: return null,
            parts[4].toIntOrNull() ?: return null,
            parts[5].toIntOrNull() ?: return null,
            parts[6].toDoubleOrNull() ?: return null,
        ).takeIf { it.valid }
    }

    internal fun saveLocalIntervalDefaults(preset: LocalIntervalPreset?, plan: LocalIntervals) {
        val value = listOf(plan.speedKmh, plan.workSeconds, plan.restSeconds, plan.repeats,
            plan.warmupSeconds, plan.cooldownSeconds, plan.treadmillGradePct).joinToString("|")
        sp.edit().putString("interval_defaults_last", value).putString("interval_defaults_preset", preset?.key).apply {
            if (preset != null) putString("interval_defaults_${preset.key}", value)
        }.apply()
    }

    internal var lastRunningProgramOptions: RunningProgramOptions
        get() = RunningProgramOptions(
            targetTenths = sp.getInt("running_target_tenths", DEFAULT_RUNNING_TARGET)
                .takeIf { it in runningTargetRange } ?: DEFAULT_RUNNING_TARGET,
            strideCount = sp.getInt("running_stride_count", 1).coerceIn(1, MAX_RUNNING_STRIDES),
            includeStrides = sp.getBoolean("running_include_strides", false),
            strideSpeedTenths = sp.getInt("running_stride_speed_tenths", 0).takeIf { it in 60..(MAX_EXERCISE_SPEED_KMH * 10).toInt() },
            easy = sp.getBoolean("running_stride_easy", true),
        )
        set(value) = sp.edit()
            .putInt("running_target_tenths", value.targetTenths)
            .putInt("running_stride_count", value.strideCount)
            .putBoolean("running_include_strides", value.includeStrides)
            .putInt("running_stride_speed_tenths", value.strideSpeedTenths ?: 0)
            .putBoolean("running_stride_easy", value.easy)
            .apply()

    internal var lastStairEstimateHeight: Boolean
        get() = sp.getBoolean("last_stair_estimate_height", true)
        set(value) = sp.edit().putBoolean("last_stair_estimate_height", value).apply()

    internal var lastStepmillHeightCm: String
        get() = sp.getString("last_stepmill_height_cm", "").orEmpty()
        set(value) = sp.edit().putString("last_stepmill_height_cm", value).apply()

    var lastLocalIntervalSpeed: Double?
        get() = sp.getString("last_local_interval_speed", null)?.toDoubleOrNull()?.takeIf { it in 1.0..32.4 }
        set(value) = sp.edit().putString("last_local_interval_speed", value?.toString()).apply()

    var lastOdrHz: Double
        get() = sp.getFloat("last_odr_hz", PodProtocol.NOMINAL_ODR_HZ.toFloat()).toDouble()
            .takeIf(PodProtocol::supportsSourceOdr) ?: PodProtocol.NOMINAL_ODR_HZ
        set(v) {
            require(PodProtocol.supportsSourceOdr(v))
            sp.edit().putFloat("last_odr_hz", v.toFloat()).apply()
        }


    override fun setDisplayKmh(value: Double) = edit { putFloat("last_display_kmh", value.toFloat()) }

    override fun setDisplayGrade(value: Double) = edit { putFloat("last_display_grade", value.toFloat()) }

    override fun setDeckAngleDegrees(value: Double) {
        require(value in -5.0..5.0) { localized("기본 각도는 -5°~5°로 입력하세요.", "Enter a base angle between −5° and 5°.") }
        // Keep the original percent grade key to preserve the units of saved calibrations and session metadata.
        val offsetPct = tan(Math.toRadians(value)) * 100.0
        edit { putFloat("deck_offset_pct", offsetPct.toFloat()) }
    }

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        sp.edit().apply(block).apply()
        // apply updates memory immediately so the latest snapshot is available before service startup.
        mutableSettings.value = readSettings()
    }

    private fun readSettings() =
        Settings(
            measurement =
                MeasurementSettings(
                    displayKmh = sp.getFloat("last_display_kmh", 10.0f).toDouble(),
                    displayGrade = sp.getFloat("last_display_grade", 0.0f).toDouble(),
                    deckOffsetPct = sp.getFloat("deck_offset_pct", 0.0f).toDouble(),
                ),
        )

    override var accelCalibration: AccelCalibration?
        get() =
            runCatching {
                val s = sp.getString("accel_cal", null) ?: return null
                val a = JSONObject(s)

                fun v(k: String) = a.getJSONArray(k).let { Vec3(it.getDouble(0), it.getDouble(1), it.getDouble(2)) }
                AccelCalibration(v("bias"), v("scale"), a.getDouble("residual_mg"), a.getInt("poses"))
            }.getOrNull()
        set(c) {
            fun arr(v: Vec3) = JSONArray().put(v.x).put(v.y).put(v.z)
            val json =
                c?.let {
                    JSONObject()
                        .put("bias", arr(it.bias))
                        .put("scale", arr(it.scale))
                        .put("residual_mg", it.residualMg)
                        .put("poses", it.poses)
                        .toString()
                }
            sp.edit().putString("accel_cal", json).apply()
        }

    var gyroCalibration: GyroCalibration?
        get() = SessionReplay.parseGyroCal(sp.getString("gyro_cal_v1", null))
        set(value) = sp.edit().putString("gyro_cal_v1", SessionReplay.formatGyroCal(value)).apply()

}

class ModelStore(
    private val file: File,
) {
    fun load(): SpeedModel? =
        runCatching {
            if (!file.exists()) return null
            val o = JSONObject(file.readText())
            val version = o.optInt("model_version", 0)
            val featureVersion = o.optInt("feature_version", 0)
            if (version < ML_MODEL_VERSION || version == ML_MODEL_VERSION && featureVersion < StrideFeatures.VERSION) {
                file.delete()
                return null
            }
            if (version != ML_MODEL_VERSION || featureVersion != StrideFeatures.VERSION) return null
            val ml =
                o.optJSONObject("ml")?.let {
                    LinearModel(
                        mean = it.getJSONArray("mean").toDoubles(),
                        std = it.getJSONArray("std").toDoubles(),
                        weights = it.getJSONArray("weights").toDoubles(),
                        intercept = it.getDouble("intercept"),
                    )
                }
            SpeedModel(
                calibA = o.getDouble("calib_a"),
                calibB = o.getDouble("calib_b"),
                ml = ml,
                featureVersion = featureVersion,
                trainedAtMillis = o.getLong("trained_at"),
                strideCount = o.getInt("strides"),
                sessionCount = o.getInt("sessions"),
                report = o.getString("report"),
            )
        }.getOrNull()

    fun save(m: SpeedModel) {
        val o =
            JSONObject()
                .put("model_version", ML_MODEL_VERSION)
                .put("feature_version", m.featureVersion)
                .put("calib_a", m.calibA)
                .put("calib_b", m.calibB)
                .put("trained_at", m.trainedAtMillis)
                .put("strides", m.strideCount)
                .put("sessions", m.sessionCount)
                .put("report", m.report)
                .put("feature_names", JSONArray(StrideFeatures.NAMES))
        m.ml?.let {
            o.put(
                "ml",
                JSONObject()
                    .put("mean", it.mean.toJson())
                    .put("std", it.std.toJson())
                    .put("weights", it.weights.toJson())
                    .put("intercept", it.intercept),
            )
        }
        val temp = File.createTempFile(file.name, ".tmp", file.absoluteFile.parentFile)
        try {
            temp.writeText(o.toString(2))
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    fun delete() {
        file.delete()
    }

    private fun JSONArray.toDoubles() = DoubleArray(length()) { getDouble(it) }

    private fun DoubleArray.toJson() = JSONArray().also { a -> forEach { a.put(it) } }
}
