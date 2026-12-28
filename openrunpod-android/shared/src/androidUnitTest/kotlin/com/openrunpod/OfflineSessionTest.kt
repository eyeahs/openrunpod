package com.openrunpod

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.data.SessionReplay
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 실제 기록 분석용 (평소에는 건너뜀).
 *   adb pull /sdcard/Android/data/com.openrunpod/files/sessions/<ID> ./sessions/<ID>
 *   ./gradlew testDebugUnitTest --tests '*OfflineSessionTest*' -Psession=$PWD/sessions/<ID> -i
 * 지금 알고리즘으로 raw.csv를 다시 처리하고(파일은 고치지 않음), 걸음, 라벨, ODR를 출력한다.
 */
class OfflineSessionTest {
    @Test
    fun analyzeSession() {
        val path = System.getProperty("openrunpod.session").orEmpty()
        assumeTrue("세션 경로 없음 (-Psession=...)", path.isNotBlank())
        val dirs =
            File(path).let { f ->
                if (File(
                        f,
                        "raw.csv",
                    ).exists()) listOf(f) else (f.listFiles() ?: emptyArray()).filter { File(it, "raw.csv").exists() }.sorted()
            }
        for (dir in dirs) {
            // 기록 당시의 가속도계 보정(meta.txt)을 적용. -PnoAccelCal=1 이면 보정 없이
            val acc = if (System.getProperty("openrunpod.noAccelCal").orEmpty().isNotBlank()) null else SessionReplay.readMetaAccelCal(dir)
            val r = SessionReplay.run(dir, acc ?: AccelCalibration.IDENTITY, writeCsv = false)
            println(
                "== ${dir.name}: 걸음 ${r.strides}, 라벨 ${r.labeled}, ODR %.3f Hz, 가속도계 보정 ${if (acc != null) "적용" else "없음"}".format(r.odrHz),
            )
        }
    }
}
