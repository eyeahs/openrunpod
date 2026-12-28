package com.openrunpod.data

import com.openrunpod.ui.localized

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID

class IntervalsHttpException(
    val status: Int,
) : IllegalStateException(
        when (status) {
            401 -> localized("Intervals.icu 인증이 만료되었습니다. 다시 연결하세요.", "Intervals.icu authorization expired. Reconnect to continue.")
            403 -> localized("Intervals.icu 요청 권한이 없습니다. 다시 연결하세요.", "Intervals.icu permission denied. Reconnect to continue.")
            429 -> localized("Intervals.icu 요청이 많습니다. 잠시 뒤 다시 시도하세요.", "Too many Intervals.icu requests. Try again shortly.")
            else -> localized("Intervals.icu 요청 실패: HTTP $status", "Intervals.icu request failed (HTTP $status)")
        },
    )

interface IntervalsRemote {
    fun authenticateApiKey(athleteId: String, apiKey: String): IntervalsToken = error(localized("API Key 연결을 지원하지 않습니다.", "API key sign-in is unavailable."))

    fun exchangeCode(
        clientId: String,
        clientSecret: String,
        code: String,
    ): IntervalsToken

    fun upload(
        token: IntervalsToken,
        name: String,
        externalId: String,
        bytes: ByteArray,
    ): List<String>
    fun uploadStairFit(token: IntervalsToken, name: String, externalId: String, bytes: ByteArray): List<String>
    fun setStairStepperType(token: IntervalsToken, activityId: String)
    fun setWorkoutBlockLaps(token: IntervalsToken, activityId: String, laps: List<WorkoutBlockLap>)
    fun loadWeek(token: IntervalsToken, oldest: String, newest: String): List<IntervalsCalendarEntry>

    fun uploadWorkout(token: IntervalsToken, name: String, externalId: String, eventId: Int?, bytes: ByteArray): List<String>
}

/** Use IntervalsGym's OAuth bearer authentication and multipart upload conventions. */
class IntervalsApiClient(
    private val connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : IntervalsRemote {
    override fun authenticateApiKey(athleteId: String, apiKey: String): IntervalsToken {
        val token = IntervalsToken(apiKey, "ACTIVITY:WRITE,CALENDAR:READ", athleteId, "", usesApiKey = true)
        val profile = JSONObject(request("https://intervals.icu/api/v1/athlete/0", token = token))
        require(profile.optString("id") == athleteId) { localized("Athlete ID와 API Key의 계정이 일치하지 않습니다.", "The athlete ID and API key belong to different accounts.") }
        return IntervalsToken(apiKey, token.scope, athleteId, profile.optString("name"), usesApiKey = true)
    }

    override fun exchangeCode(
        clientId: String,
        clientSecret: String,
        code: String,
    ): IntervalsToken {
        val body = form(mapOf("client_id" to clientId, "client_secret" to clientSecret, "code" to code)).toByteArray(Charsets.UTF_8)
        val response = request("https://intervals.icu/api/oauth/token", "application/x-www-form-urlencoded; charset=utf-8", body)
        val json = JSONObject(response)
        val athlete = json.optJSONObject("athlete")
        val token =
            IntervalsToken(
                json.optString("access_token"),
                json.optString("scope"),
                athlete?.optString("id").orEmpty(),
                athlete?.optString("name").orEmpty(),
            )
        require(token.accessToken.isNotBlank()) { localized("Intervals.icu 인증 정보를 받지 못했습니다.", "No credentials received from Intervals.icu.") }
        require(token.canUpload) { localized("활동 업로드 권한을 허용하고 다시 연결하세요.", "Allow activity uploads and reconnect.") }
        return token
    }

    override fun upload(
        token: IntervalsToken,
        name: String,
        externalId: String,
        bytes: ByteArray,
    ): List<String> {
        val description =
            "OpenRunPod footpod: ZUPT speed/stride, estimated GCT, cadence, pace and heart rate. " +
                "Foot vertical excursion/ratio are foot-specific estimates, not torso running dynamics."
        return uploadFit(token, name, externalId, description, bytes)
    }

    override fun uploadWorkout(token: IntervalsToken, name: String, externalId: String, eventId: Int?, bytes: ByteArray): List<String> =
        uploadFit(token, name, externalId, "OpenRunPod running intervals", bytes, eventId)

    override fun uploadStairFit(token: IntervalsToken, name: String, externalId: String, bytes: ByteArray): List<String> =
        uploadFit(token, name, externalId, "OpenRunPod StairStepper", bytes)

    override fun setStairStepperType(token: IntervalsToken, activityId: String) {
        val body = JSONObject().put("type", STAIR_STEPPER).toString().toByteArray(Charsets.UTF_8)
        request("https://intervals.icu/api/v1/activity/${activityId.urlEncode()}", "application/json", body, token, method = "PUT")
    }

    override fun setWorkoutBlockLaps(token: IntervalsToken, activityId: String, laps: List<WorkoutBlockLap>) {
        val base = "https://intervals.icu/api/v1/activity/${activityId.urlEncode()}"
        val streams = JSONArray(request("$base/streams.json?types=time", token = token))
        val time = (0 until streams.length()).asSequence().mapNotNull(streams::optJSONObject)
            .firstOrNull { it.optString("type") == "time" }?.optJSONArray("data")
            ?: error(localized("Intervals.icu에서 워크아웃의 시간 스트림을 받지 못했습니다.", "Intervals.icu did not return workout timing data."))
        val seconds = List(time.length(), time::getInt)
        require(seconds.firstOrNull() == 0 && seconds.zipWithNext().all { (first, second) -> first < second }) {
            localized("Intervals.icu의 시간 스트림에서 워크아웃 블록 경계를 확인하지 못했습니다.", "Could not locate workout block boundaries in the Intervals.icu time stream.")
        }

        fun indexAt(second: Int): Int {
            val index = seconds.binarySearch(second)
            return if (index >= 0) index else -index - 1
        }

        val intervals = JSONArray()
        laps.forEachIndexed { index, lap ->
            val start = indexAt(lap.startSecond)
            val end = if (index == laps.lastIndex) seconds.size else indexAt(lap.endSecond)
            if (end > start) intervals.put(JSONObject()
                .put("start_index", start)
                .put("end_index", end)
                .put("label", lap.label)
                .put("type", if (lap.recovery) "RECOVERY" else "WORK"))
        }
        require(intervals.length() > 0) { localized("Intervals.icu에서 기록된 블록을 찾지 못했습니다.", "No recorded blocks found on Intervals.icu.") }
        request(
            "$base/intervals?all=true", "application/json",
            intervals.toString().toByteArray(Charsets.UTF_8), token, method = "PUT",
        )
    }

    override fun loadWeek(token: IntervalsToken, oldest: String, newest: String): List<IntervalsCalendarEntry> {
        val range = form(mapOf("oldest" to oldest, "newest" to newest))
        val base = "https://intervals.icu/api/v1/athlete/0"
        val events = request("$base/events?$range&category=WORKOUT&resolve=true", token = token)
        val activityRange = form(mapOf("oldest" to oldest, "newest" to "${newest}T23:59:59"))
        val activities = request("$base/activities?$activityRange", token = token)
        return JSONArray(events).calendarEntries(planned = true) + JSONArray(activities).calendarEntries(planned = false)
    }

    private fun uploadFit(
        token: IntervalsToken,
        name: String,
        externalId: String,
        description: String,
        bytes: ByteArray,
        eventId: Int? = null,
    ): List<String> {
        val query = form(buildMap {
            put("name", name)
            put("description", description)
            put("external_id", externalId)
            eventId?.let { put("paired_event_id", it.toString()) }
        })
        val boundary = "OpenRunPodBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val response =
            request(
                "https://intervals.icu/api/v1/athlete/0/activities?$query",
                "multipart/form-data; boundary=$boundary",
                activityUploadBody(boundary, "$externalId.fit", bytes),
                token,
            )
        // The current API wraps activity IDs in an object. Earlier deployments returned an array.
        return when (val result = JSONTokener(response.ifBlank { "[]" }).nextValue()) {
            is JSONArray -> result.activityIds()
            is JSONObject -> (listOfNotNull(result.activityId()) + result.optJSONArray("activities")?.activityIds().orEmpty()).distinct()
            else -> error(localized("Intervals.icu 업로드 응답을 읽을 수 없습니다.", "Could not read the Intervals.icu upload response."))
        }
    }

    private fun JSONArray.activityIds() = (0 until length()).mapNotNull { optJSONObject(it)?.activityId() }

    private fun JSONObject.activityId(): String? = if (isNull("id")) null else optString("id").ifBlank { null }

    private fun request(
        url: String,
        contentType: String? = null,
        body: ByteArray? = null,
        token: IntervalsToken? = null,
        method: String = if (body == null) "GET" else "POST",
    ): String {
        val connection = connectionFactory(URL(url))
        try {
            connection.requestMethod = method
            connection.connectTimeout = 30_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            token?.let { connection.setRequestProperty("Authorization", if (it.usesApiKey) {
                "Basic " + Base64.getEncoder().encodeToString("API_KEY:${it.accessToken}".toByteArray(Charsets.UTF_8))
            } else "Bearer ${it.accessToken}") }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", requireNotNull(contentType))
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status !in 200..299) throw IntervalsHttpException(status)
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}

internal fun form(values: Map<String, String>): String =
    values.entries.joinToString("&") { (key, value) ->
        "${key.urlEncode()}=${value.urlEncode()}"
    }

internal fun String.urlEncode(): String = URLEncoder.encode(this, Charsets.UTF_8.name())

internal fun activityUploadBody(
    boundary: String,
    fileName: String,
    bytes: ByteArray,
): ByteArray {
    require(fileName.none { it == '\r' || it == '\n' || it == '"' })
    return ByteArrayOutputStream().use { output ->
        fun text(value: String) = output.write(value.toByteArray(Charsets.UTF_8))
        text("--$boundary\r\n")
        text("Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n")
        text("Content-Type: application/vnd.ant.fit\r\n\r\n")
        output.write(bytes)
        text("\r\n--$boundary--\r\n")
        output.toByteArray()
    }
}
