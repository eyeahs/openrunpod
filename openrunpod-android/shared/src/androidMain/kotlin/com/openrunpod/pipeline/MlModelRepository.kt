package com.openrunpod.pipeline

import android.content.Context
import android.util.AtomicFile
import com.openrunpod.ui.MlModelInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

internal class MlModelRepository(context: Context) {
    private val assets = context.assets
    private val root = File(context.filesDir, "ml-models").apply { mkdirs() }
    private val activePointer = AtomicFile(File(root, "active"))
    private val mutableInfo = MutableStateFlow<MlModelInfo?>(null)
    val info = mutableInfo.asStateFlow()
    @Volatile private var active: ModelFiles? = null

    internal data class ModelFiles(val dir: File, val manifest: JSONObject, val info: MlModelInfo) {
        private val trendHash: String get() = manifest.getJSONObject("asset_sha256").getString(MambaE23Model.TREND_ASSET)
        val speedHash: String get() = manifest.getJSONObject("asset_sha256").getString(MambaE23Model.MAMBA_ASSET)
        // Keep version directories below the 255-byte filename limit even with exclusions.
        val speedVersion: String get() = MessageDigest.getInstance("SHA-256")
            .digest((speedHash + trendHash).encodeToByteArray()).joinToString("") { "%02x".format(it) }
        val gradeHash: String get() = manifest.getJSONObject("asset_sha256").getString(MambaE23Model.E23_ASSET)
        fun load(): MambaE23Model = MambaE23Model.load(
            File(dir, MambaE23Model.MAMBA_ASSET).path,
            File(dir, MambaE23Model.MAMBA_CHECK_ASSET).readBytes(),
            File(dir, MambaE23Model.E23_ASSET).path,
            File(dir, MambaE23Model.E23_CHECK_ASSET).readBytes(),
            optimized = manifest.optString("training_device") == "android",
        )
    }

    fun current(): ModelFiles = checkNotNull(active) { "현재 모델이 준비되지 않았습니다." }

    fun loadActive(): MambaE23Model {
        val saved = runCatching { activePointer.readFully().decodeToString() }.getOrNull()
        if (saved != null && saved.matches(VERSION)) {
            runCatching {
                val files = verify(File(root, saved), "PC 학습 모델")
                val model = files.load()
                active = files
                mutableInfo.value = files.info
                return model
            }
            activePointer.delete()
        }
        val staging = temporary()
        try {
            for (name in ALL_FILES) assets.open(name).use { input ->
                File(staging, name).outputStream().use { input.copyTo(it) }
            }
            val verified = verify(staging, "앱 내장 모델")
            val destination = File(root, "builtin_${verified.speedVersion}_${verified.gradeHash}")
            val files = if (destination.isDirectory) {
                runCatching { verify(destination, "앱 내장 모델") }.getOrElse {
                    check(destination.deleteRecursively() && staging.renameTo(destination)) { "내장 모델 캐시 복구 실패" }
                    verify(destination, "앱 내장 모델")
                }
            } else {
                check(staging.renameTo(destination)) { "내장 모델 저장 실패" }
                verify(destination, "앱 내장 모델")
            }
            val model = files.load()
            active = files
            mutableInfo.value = files.info
            return model
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    fun prepareLocal(directory: File): ModelFiles {
        val stage = temporary()
        try {
            for (name in ALL_FILES) {
                val file = File(directory, name)
                require(file.isFile && file.length() in 1..MAX_FILE_BYTES) { "모델 파일 크기 오류: $name" }
                file.copyTo(File(stage, name))
            }
            val verified = verify(stage, "휴대폰 학습 모델")
            val exclusions = verified.manifest.optString("training_exclusion_fingerprint")
            val version = "${verified.speedVersion}_${verified.gradeHash}" +
                exclusions.takeIf { it.isNotEmpty() }?.let { "_$it" }.orEmpty()
            require(version.matches(VERSION))
            val destination = File(root, version)
            if (!destination.isDirectory) {
                check(stage.renameTo(destination)) { "모델 파일을 저장할 수 없습니다." }
            }
            return verify(destination, "휴대폰 학습 모델")
        } finally {
            if (stage.exists()) stage.deleteRecursively()
        }
    }

    fun activate(files: ModelFiles) {
        require(files.dir.name.matches(VERSION))
        var out: FileOutputStream? = null
        try {
            out = activePointer.startWrite()
            out.write(files.dir.name.encodeToByteArray())
            activePointer.finishWrite(out)
        } catch (failure: Exception) {
            out?.let(activePointer::failWrite)
            throw failure
        }
        active = files
        mutableInfo.value = files.info
    }

    private fun temporary(): File = kotlin.io.path.createTempDirectory(root.toPath(), "staging-").toFile()

    private fun verify(dir: File, source: String): ModelFiles {
        val manifest = JSONObject(File(dir, MANIFEST).readText())
        require(manifest.getInt("schema") == 6 && manifest.getString("speed_model") == "P66" && manifest.getString("grade_model") == "E23-B4") {
            "지원하지 않는 모델 구조입니다."
        }
        val hashes = manifest.getJSONObject("asset_sha256")
        for (name in MODEL_FILES) {
            val file = File(dir, name)
            require(file.isFile && file.length() in 1..MAX_FILE_BYTES && checksum(file) == hashes.getString(name)) {
                "모델 검증 실패: $name"
            }
        }
        val info = MlModelInfo(
            File(dir, MambaE23Model.MAMBA_ASSET).length() + File(dir, MambaE23Model.TREND_ASSET).length(),
            File(dir, MambaE23Model.E23_ASSET).length(),
            manifest.getInt("total_windows"),
            if (manifest.optString("training_device") == "android") "휴대폰 학습 모델" else source,
        )
        return ModelFiles(dir, manifest, info)
    }

    private fun checksum(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MANIFEST = "ml-model-manifest.json"
        private val MODEL_FILES = setOf(MambaE23Model.TREND_ASSET, MambaE23Model.MAMBA_ASSET, MambaE23Model.MAMBA_CHECK_ASSET,
            MambaE23Model.E23_ASSET, MambaE23Model.E23_CHECK_ASSET)
        private val ALL_FILES = MODEL_FILES + MANIFEST
        private val VERSION = Regex("[a-f0-9]{64}_[a-f0-9]{64}(?:_[a-f0-9]{64})?")
        private const val MAX_FILE_BYTES = 40L * 1024 * 1024
    }
}
