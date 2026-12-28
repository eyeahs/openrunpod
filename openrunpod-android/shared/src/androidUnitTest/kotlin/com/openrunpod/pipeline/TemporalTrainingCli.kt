package com.openrunpod.pipeline

import com.openrunpod.data.SessionStore
import java.io.File
import kotlin.math.abs

/** JVM entry point for the exact trainers packaged in the Android app. */
internal object TemporalTrainingCli {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 6)
        val store = SessionStore(File(args[0]))
        val destination = File(args[1])
        val epochs = args[3].toInt()
        val heldDates = args[5].split(',').filter(String::isNotEmpty).toSet()
        val check = { check(!Thread.currentThread().isInterrupted) }
        val bytes = when (args[2]) {
            "full" -> TemporalFullTraining.train(store, epochs, heldDates, check)
            "fine-tune" -> TemporalRetraining.train(File(args[4]).readBytes(), store, check)
            else -> error("Unknown training mode: ${args[2]}")
        }
        val model = TemporalTreadmillModel.read(bytes.inputStream())
        val cutoffs = TreadmillCutoffs(CutoffRule(10.0), CutoffRule(10.0))
        destination.resolve("evaluation.csv").printWriter().use { output ->
            output.println("session,windows,speed_mae_kmh,grade_mae_pct_points,corrected_speed_mae_kmh,corrected_grade_mae_pct_points")
            for (dir in store.root.listFiles().orEmpty().sortedBy { it.name }) {
                if (!dir.isDirectory || dir.name in model.knownSessions) continue
                if (dir.name.substringBefore('_') !in heldDates &&
                    ImuTrainingRecording.purpose(dir) != TreadmillCapture.Validation) continue
                val errors = TemporalRetraining.collect(dir, check).mapNotNull { row ->
                    val base = model.predict(row.wave, row.angle.toDouble()) ?: return@mapNotNull null
                    val corrected = cutoffs.apply(base, model.correction(base))
                    doubleArrayOf(
                        abs(base.speedKmh - row.speed), abs(base.settingGradePct - row.grade),
                        abs(corrected.speedKmh - row.speed), abs(corrected.settingGradePct - row.grade),
                    )
                }
                if (errors.isEmpty()) continue
                val values = (0..3).map { axis -> errors.map { it[axis] }.average() }
                output.println((listOf(dir.name, errors.size) + values).joinToString(","))
            }
        }
        destination.resolve("treadmill-temporal-v1.bin").writeBytes(bytes)
    }
}
