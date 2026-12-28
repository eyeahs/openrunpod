package com.openrunpod

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.data.SessionReplay
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Optional analysis of a real recording.
 *   adb pull /sdcard/Android/data/com.openrunpod/files/sessions/<ID> ./sessions/<ID>
 *   ./gradlew testDebugUnitTest --tests '*OfflineSessionTest*' -Psession=$PWD/sessions/<ID> -i
 * Replay raw.csv in memory and report strides, labels and ODR.
 */
class OfflineSessionTest {
    @Test
    fun analyzeSession() {
        val path = System.getProperty("openrunpod.session").orEmpty()
        assumeTrue("Supply a session path with -Psession=...", path.isNotBlank())
        val dirs =
            File(path).let { f ->
                if (File(
                        f,
                        "raw.csv",
                    ).exists()) listOf(f) else (f.listFiles() ?: emptyArray()).filter { File(it, "raw.csv").exists() }.sorted()
            }
        for (dir in dirs) {
            // Use the original calibration from meta.txt unless -PnoAccelCal=1 is set.
            val acc = if (System.getProperty("openrunpod.noAccelCal").orEmpty().isNotBlank()) null else SessionReplay.readMetaAccelCal(dir)
            val r = SessionReplay.run(dir, acc ?: AccelCalibration.IDENTITY, writeCsv = false)
            println(
                "== ${dir.name}: strides ${r.strides}, labels ${r.labeled}, ODR %.3f Hz, accelerometer calibration ${if (acc != null) "applied" else "none"}".format(r.odrHz),
            )
        }
    }
}
