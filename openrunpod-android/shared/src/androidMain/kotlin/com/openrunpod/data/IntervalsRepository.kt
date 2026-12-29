package com.openrunpod.data

import com.openrunpod.ui.localized

import com.openrunpod.intervals.readWorkoutBlockLaps
import com.openrunpod.shared.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.UUID

class IntervalsOAuthConfig(
    val clientId: String = BuildConfig.INTERVALS_CLIENT_ID,
    val clientSecret: String = BuildConfig.INTERVALS_CLIENT_SECRET,
    val redirectUri: String = BuildConfig.INTERVALS_REDIRECT_URI,
) {
    val configured: Boolean get() = clientId.isNotBlank() && clientSecret.isNotBlank() && redirectUri.isNotBlank()
}

private const val FILE = "intervals_upload.json"
private const val STAIR_UPLOAD_PENDING = "stair_upload_pending.json"
private const val WORKOUT_LAPS_PENDING = "workout_laps_pending.json"

fun IntervalsUploadReceipt.save(dir: File) = saveReceipt(File(dir, FILE))

private fun IntervalsUploadReceipt.saveReceipt(file: File) {
    file.writeText(
        JSONObject()
            .put("athleteId", athleteId)
            .put("uploadedAtMs", uploadedAtMs)
            .put("activityIds", JSONArray(activityIds))
            .toString(),
    )
}

fun IntervalsUploadReceipt.Companion.read(dir: File): IntervalsUploadReceipt? = readReceipt(File(dir, FILE))

private fun readReceipt(file: File): IntervalsUploadReceipt? =
    runCatching {
        if (!file.exists()) return null
        val json = JSONObject(file.readText())
        val ids = json.getJSONArray("activityIds")
        IntervalsUploadReceipt(
            json.getString("athleteId"),
            json.getLong("uploadedAtMs"),
            (0 until ids.length()).map(ids::getString),
        )
    }.getOrNull()

/** Connect IntervalsGym's OAuth state validation and activity uploads to OpenRunPod session storage. */
class IntervalsRepository(
    private val sessions: SessionStore,
    private val storage: IntervalsSessionStorage,
    private val remote: IntervalsRemote = IntervalsApiClient(),
    private val config: IntervalsOAuthConfig = IntervalsOAuthConfig(),
    private val now: () -> Long = System::currentTimeMillis,
    private val newState: () -> String = { UUID.randomUUID().toString() },
) {
    private val authLock = Any()
    private val mutableConnection =
        MutableStateFlow<IntervalsConnectionState>(
            storage.loadToken()?.let { IntervalsConnectionState.Connected(it.athleteId, it.athleteName, it.canReadCalendar) }
                ?: IntervalsConnectionState.Disconnected,
        )
    val connection = mutableConnection.asStateFlow()

    val supportsOAuth get() = config.configured

    fun connectWithApiKey(athleteId: String, apiKey: String) {
        if (supportsOAuth) return
        synchronized(authLock) {
            if (mutableConnection.value is IntervalsConnectionState.Connecting ||
                mutableConnection.value is IntervalsConnectionState.Connected) return
            mutableConnection.value = IntervalsConnectionState.Connecting
        }
        try {
            val id = athleteId.trim()
            val key = apiKey.trim()
            require(id.matches(Regex("i[0-9]+")) && key.isNotBlank()) {
                localized("Developer Settings의 Athlete ID와 API Key를 입력하세요.", "Enter your Athlete ID and API Key from Developer Settings.")
            }
            val token = remote.authenticateApiKey(id, key)
            synchronized(authLock) {
                if (mutableConnection.value != IntervalsConnectionState.Connecting) return
                storage.saveToken(token)
                mutableConnection.value = IntervalsConnectionState.Connected(token.athleteId, token.athleteName, token.canReadCalendar)
            }
        } catch (error: Exception) {
            synchronized(authLock) {
                if (mutableConnection.value != IntervalsConnectionState.Connecting) return
                val message = when (error) {
                    is IntervalsHttpException -> if (error.status == 401 || error.status == 403)
                        localized("Intervals.icu API Key를 확인하고 다시 연결하세요.", "Check your Intervals.icu API key and reconnect.") else error.message.orEmpty()
                    is IllegalArgumentException -> error.message.orEmpty()
                    else -> localized("Intervals.icu 연결에 실패했습니다. 다시 시도하세요.", "Could not connect to Intervals.icu. Try again.")
                }
                mutableConnection.value = IntervalsConnectionState.Failed(message)
            }
        }
    }

    fun beginAuthorization(): String {
        if (!config.configured) {
            mutableConnection.value = IntervalsConnectionState.Failed(localized("IntervalsGym OAuth 설정 파일을 확인하세요.", "Check the IntervalsGym OAuth configuration file."))
            error(localized("OAuth 설정 없음", "Missing OAuth configuration"))
        }
        val state = newState()
        synchronized(authLock) { storage.savePending(PendingIntervalsAuthorization(state, now())) }
        mutableConnection.value = IntervalsConnectionState.Authorizing
        return "https://intervals.icu/oauth/authorize?" +
            form(
                mapOf(
                    "client_id" to config.clientId,
                    "redirect_uri" to config.redirectUri,
                    "scope" to "ACTIVITY:WRITE,CALENDAR:READ",
                    "state" to state,
                ),
            )
    }

    fun authorizationFailedToOpen() {
        storage.clearPending()
        mutableConnection.value = IntervalsConnectionState.Failed(localized("로그인 페이지를 열지 못했습니다.", "Could not open the sign-in page."))
    }

    fun isCallback(url: String): Boolean =
        supportsOAuth && runCatching {
            val actual = URI(url)
            val expected = URI(config.redirectUri)
            actual.scheme == expected.scheme && actual.host == expected.host && actual.path.orEmpty() == expected.path.orEmpty()
        }.getOrDefault(false)

    /** Ignore duplicate intents, preserve other apps' state and run network requests on the IO thread. */
    fun completeAuthorization(url: String) {
        if (!supportsOAuth || !isCallback(url)) return
        val params =
            runCatching { queryParams(url) }.getOrElse {
                mutableConnection.value = IntervalsConnectionState.Failed(localized("로그인 응답 형식이 올바르지 않습니다.", "Invalid sign-in response."))
                return
            }
        synchronized(authLock) {
            val pending = storage.loadPending() ?: return
            if (params["state"] != pending.state) {
                mutableConnection.value = IntervalsConnectionState.Failed(localized("로그인 요청이 일치하지 않습니다. OpenRunPod에서 다시 연결하세요.", "Sign-in request mismatch. Reconnect from OpenRunPod."))
                return
            }
            if (now() - pending.createdAtMs !in 0..AUTH_TIMEOUT_MS) {
                storage.clearPending()
                mutableConnection.value = IntervalsConnectionState.Failed(localized("로그인 요청이 만료되었습니다. 다시 연결하세요.", "Sign-in request expired. Reconnect to try again."))
                return
            }
            storage.clearPending()
            mutableConnection.value = IntervalsConnectionState.Connecting
        }
        if (params["error"] != null || params["code"].isNullOrBlank()) {
            mutableConnection.value = IntervalsConnectionState.Failed(localized("Intervals.icu 연결이 취소되었거나 인증 코드를 받지 못했습니다.", "Intervals.icu sign-in was canceled or the authorization code was missing."))
            return
        }
        try {
            val token = remote.exchangeCode(config.clientId, config.clientSecret, params.getValue("code"))
            require(token.accessToken.isNotBlank() && token.canUpload && token.athleteId.isNotBlank()) { localized("활동 업로드 권한을 허용하고 다시 연결하세요.", "Allow activity uploads and reconnect.") }
            storage.saveToken(token)
            mutableConnection.value = IntervalsConnectionState.Connected(token.athleteId, token.athleteName, token.canReadCalendar)
        } catch (error: Exception) {
            mutableConnection.value =
                IntervalsConnectionState.Failed(
                    if (error is IntervalsHttpException || error is IllegalArgumentException) {
                        error.message.orEmpty()
                    } else {
                        localized("Intervals.icu 연결에 실패했습니다. 네트워크를 확인하고 다시 시도하세요.", "Could not connect to Intervals.icu. Check your network and try again.")
                    },
                )
        }
    }

    fun disconnect() {
        synchronized(authLock) { storage.clear() }
        mutableConnection.value = IntervalsConnectionState.Disconnected
    }

    fun loadWeek(oldest: String, newest: String): List<IntervalsCalendarEntry> {
        val token = storage.loadToken() ?: error(localized("Intervals.icu를 먼저 연결하세요.", "Connect to Intervals.icu first."))
        require(token.canReadCalendar) { localized("주간 목록을 보려면 캘린더 읽기 권한을 허용하세요.", "Allow calendar access to see your weekly workouts.") }
        return authorized(token) { remote.loadWeek(token, oldest, newest) }
    }

    internal fun uploadWorkout(
        dir: File,
        name: String,
        athleteId: String,
        workoutId: String,
        sport: String = "Run",
    ): IntervalsUploadReceipt {
        val token = storage.loadToken() ?: error(localized("Intervals.icu를 먼저 연결하세요.", "Connect to Intervals.icu first."))
        require(token.athleteId == athleteId) { localized("운동을 시작한 계정으로 연결하세요.", "Connect the account used to start the workout.") }
        IntervalsUploadReceipt.read(dir)?.takeIf { it.athleteId == athleteId }?.let { return it }
        val externalId = "openrunpod-interval-${dir.name}"
        val stairActivity = sport == STAIR_STEPPER
        val laps = if (stairActivity) emptyList() else readWorkoutBlockLaps(dir)
        val pending = when {
            stairActivity -> File(dir, STAIR_UPLOAD_PENDING)
            laps.isNotEmpty() -> File(dir, WORKOUT_LAPS_PENDING)
            else -> null
        }
        val ids = authorized(token) {
            val receipt = pending?.let(::readReceipt) ?: run {
                val bytes = File(dir, "activity.fit").readBytes()
                val uploaded = if (stairActivity) {
                    remote.uploadStairFit(token, name, externalId, bytes)
                } else {
                    remote.uploadWorkout(token, name, externalId, workoutId.toIntOrNull()?.takeIf { it > 0 }, bytes)
                }
                IntervalsUploadReceipt(athleteId, now(), uploaded).also {
                    if (pending != null) {
                        require(uploaded.isNotEmpty()) { localized("Intervals.icu에서 업로드한 활동 ID를 받지 못했습니다.", "Intervals.icu did not return an uploaded activity ID.") }
                        it.saveReceipt(pending)
                    }
                }
            }
            require(receipt.athleteId == athleteId) { localized("활동을 업로드한 계정으로 연결해 다시 시도하세요.", "Reconnect the account used for the upload and try again.") }
            for (id in receipt.activityIds) {
                if (stairActivity) remote.setStairStepperType(token, id)
                else if (laps.isNotEmpty()) remote.setWorkoutBlockLaps(token, id, laps)
            }
            receipt.activityIds
        }
        return IntervalsUploadReceipt(athleteId, now(), ids).also {
            it.save(dir)
            pending?.delete()
        }
    }

    private fun <T> authorized(token: IntervalsToken, request: () -> T): T =
        try {
            request()
        } catch (error: IntervalsHttpException) {
            if (error.status == 401 || error.status == 403) {
                synchronized(authLock) {
                    if (storage.loadToken()?.accessToken == token.accessToken) {
                        storage.clear()
                        mutableConnection.value = IntervalsConnectionState.Failed(error.message.orEmpty())
                    }
                }
            }
            throw error
        }

    fun uploadSession(id: String): IntervalsUploadReceipt {
        val token = storage.loadToken() ?: error(localized("Intervals.icu를 먼저 연결하세요.", "Connect to Intervals.icu first."))
        val file = sessions.exportFit(id)
        IntervalsUploadReceipt.read(file.parentFile!!)?.takeIf { it.athleteId == token.athleteId }?.let { return it }
        val name =
            File(file.parentFile, "name.txt")
                .takeIf { it.exists() }
                ?.readText()
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: id
        val ids = authorized(token) { remote.upload(token, name, "openrunpod-$id", file.readBytes()) }
        return IntervalsUploadReceipt(token.athleteId, now(), ids).also { it.save(file.parentFile!!) }
    }

    companion object {
        private const val AUTH_TIMEOUT_MS = 10 * 60_000L

        private fun queryParams(url: String): Map<String, String> =
            URI(url)
                .rawQuery
                .orEmpty()
                .split('&')
                .mapNotNull { part ->
                    val split = part.indexOf('=')
                    if (split <
                        1
                    ) {
                        null
                    } else {
                        URLDecoder.decode(part.substring(0, split), "UTF-8") to URLDecoder.decode(part.substring(split + 1), "UTF-8")
                    }
                }.toMap()
    }
}
