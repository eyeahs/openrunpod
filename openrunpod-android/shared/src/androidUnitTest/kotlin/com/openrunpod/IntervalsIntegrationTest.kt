package com.openrunpod

import com.openrunpod.data.IntervalsApiClient
import com.openrunpod.data.IntervalsCalendarEntry
import com.openrunpod.data.read
import com.openrunpod.data.IntervalsConnectionState
import com.openrunpod.data.IntervalsHttpException
import com.openrunpod.data.IntervalsOAuthConfig
import com.openrunpod.data.IntervalsOAuthSessionStorage
import com.openrunpod.data.IntervalsRemote
import com.openrunpod.data.WorkoutBlockLap
import com.openrunpod.data.IntervalsRepository
import com.openrunpod.data.IntervalsToken
import com.openrunpod.data.IntervalsUploadReceipt
import com.openrunpod.data.RunningSample
import com.openrunpod.data.SessionRecorder
import com.openrunpod.data.SessionStore
import com.openrunpod.shared.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.time.Instant

class IntervalsIntegrationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val preferences = MemoryPreferences()
    private val storage = IntervalsOAuthSessionStorage(preferences)
    private val remote = FakeRemote()
    private var clock = 1_000_000L
    private val config = IntervalsOAuthConfig("shared-client", "test-secret", "testapp://oauth")

    @Test
    fun publicBuildHasNoOAuthClientOrRedirect() {
        if (BuildConfig.BUILD_TYPE == "debug") return
        val defaults = IntervalsOAuthConfig()
        // Never print a potentially private value in a failed assertion.
        assertTrue(defaults.clientId.isEmpty())
        assertTrue(defaults.clientSecret.isEmpty())
        assertTrue(defaults.redirectUri.isEmpty())
        assertFalse(defaults.configured)
    }

    @Test
    fun withoutOAuthOnlyUserProvidedApiKeysCanConnect() {
        val repo = IntervalsRepository(
            SessionStore(temporaryFolder.newFolder()), storage, remote, IntervalsOAuthConfig("", "", ""),
        )
        assertFalse(repo.supportsOAuth)
        assertFalse(repo.isCallback("?code=ignored"))
        assertFalse(repo.isCallback("testapp://oauth?code=ignored"))
        assertThrows(IllegalStateException::class.java) { repo.beginAuthorization() }
        assertNull(storage.loadPending())
        assertNull(storage.loadToken())
        repo.connectWithApiKey("i123", "test-key")
        assertTrue(repo.connection.value is IntervalsConnectionState.Connected)
        assertTrue(storage.loadToken()?.usesApiKey == true)
        assertEquals(0, remote.exchanges)
    }

    @Test
    fun authorizationUsesSharedClientIdentityButNeverPutsSecretInBrowserUrl() {
        val repo = repository()
        val url = repo.beginAuthorization()
        val query = query(URL(url).query)
        assertEquals("shared-client", query["client_id"])
        assertEquals("testapp://oauth", query["redirect_uri"])
        assertEquals("ACTIVITY:WRITE,CALENDAR:READ", query["scope"])
        assertEquals(storage.loadPending()!!.state, query["state"])
        assertFalse(url.contains("test-secret"))
    }

    @Test
    fun validatesStateAndConsumesSuccessfulCallbackOnlyOnceThenRestoresConnection() {
        val repo = repository()
        repo.beginAuthorization()
        repo.completeAuthorization("testapp://oauth?state=wrong&code=unused")
        assertEquals(0, remote.exchanges)
        assertEquals("nonce", storage.loadPending()!!.state)
        repo.completeAuthorization("testapp://oauth?state=nonce&code=a%2Bb")
        assertEquals("a+b", remote.lastCode)
        assertEquals(1, remote.exchanges)
        assertNull(storage.loadPending())
        assertTrue(repo.connection.value is IntervalsConnectionState.Connected)
        repo.completeAuthorization("testapp://oauth?state=nonce&code=a%2Bb")
        assertEquals(1, remote.exchanges)
        assertTrue(repository().connection.value is IntervalsConnectionState.Connected)
        assertEquals("test-access-token", IntervalsOAuthSessionStorage(preferences).loadToken()!!.accessToken)
        assertFalse(storage.loadToken().toString().contains("test-access-token"))
    }

    @Test
    fun ignoresForeignRedirectAndRejectsExpiredOrDeniedCallbacksWithoutTokenExchange() {
        val repo = repository()
        repo.beginAuthorization()
        repo.completeAuthorization("otherapp://oauth?state=nonce&code=unused")
        assertEquals(0, remote.exchanges)
        clock += 11 * 60_000
        repo.completeAuthorization("testapp://oauth?state=nonce&code=unused")
        assertEquals(0, remote.exchanges)
        assertNull(storage.loadPending())
        repo.beginAuthorization()
        repo.completeAuthorization("testapp://oauth?state=nonce&error=access_denied")
        assertEquals(0, remote.exchanges)
        assertNull(storage.loadToken())
        assertTrue(repo.connection.value is IntervalsConnectionState.Failed)
    }

    @Test
    fun uploadsFitWithDistinctExternalIdAndPersistsReceiptToPreventRepeatUpload() {
        val sessions = SessionStore(temporaryFolder.newFolder("sessions"))
        val dir = record(sessions)
        storage.saveToken(token())
        val repo = repository(sessions)
        val receipt = repo.uploadSession(dir.name)
        assertEquals("openrunpod-${dir.name}", remote.externalId)
        assertEquals("저녁 러닝", remote.uploadName)
        assertEquals(".FIT", remote.uploadedBytes!!.copyOfRange(8, 12).toString(Charsets.US_ASCII))
        assertEquals("athlete", receipt.athleteId)
        assertEquals(listOf("i123"), receipt.activityIds)
        assertEquals(receipt, IntervalsUploadReceipt.read(dir))
        assertEquals(receipt, sessions.list().single().intervalsUpload)
        repo.uploadSession(dir.name)
        assertEquals(1, remote.uploads)
        assertTrue(File(dir, RunningSample.FILE).exists())
    }

    @Test
    fun authorizationFailureClearsLoginAndDoesNotMarkUploadSuccessful() {
        val sessions = SessionStore(temporaryFolder.newFolder("sessions"))
        val dir = record(sessions)
        storage.saveToken(token())
        val repo = repository(sessions)
        remote.uploadFailure = IntervalsHttpException(401)
        assertThrows(IntervalsHttpException::class.java) { repo.uploadSession(dir.name) }
        assertNull(storage.loadToken())
        assertNull(IntervalsUploadReceipt.read(dir))
        assertTrue(repo.connection.value is IntervalsConnectionState.Failed)
        assertTrue(File(dir, RunningSample.FILE).exists())
    }

    @Test
    fun temporaryUploadFailureKeepsLoginAndCanRetry() {
        val sessions = SessionStore(temporaryFolder.newFolder("sessions"))
        val dir = record(sessions)
        storage.saveToken(token())
        val repo = repository(sessions)
        remote.uploadFailure = IntervalsHttpException(503)
        assertThrows(IntervalsHttpException::class.java) { repo.uploadSession(dir.name) }
        assertNull(IntervalsUploadReceipt.read(dir))
        assertTrue(storage.loadToken() != null)
        remote.uploadFailure = null
        repo.uploadSession(dir.name)
        assertEquals(2, remote.uploads)
    }

    @Test
    fun apiKeyChecksAccountAndUsesBasicAuthForUpload() {
        val profile = FakeConnection("""{"id":"i30237","name":"Runner"}""", 200)
        val upload = FakeConnection("""[{"id":"i123"}]""")
        val api = IntervalsApiClient { url ->
            (if (url.path.endsWith("/activities")) upload else profile).also { it.requestedUrl = url }
        }
        val token = api.authenticateApiKey("i30237", "test-key")
        assertEquals("i30237", token.athleteId)
        assertTrue(token.canReadCalendar)
        assertEquals(listOf("i123"), api.upload(token, "Run", "run-1", byteArrayOf(1)))
        assertEquals("/api/v1/athlete/0", profile.requestedUrl!!.path)
        for (request in listOf(profile, upload)) {
            assertEquals("Basic QVBJX0tFWTp0ZXN0LWtleQ==", request.getRequestProperty("Authorization"))
        }
        assertTrue(runCatching { api.authenticateApiKey("i42", "test-key") }.isFailure)
    }

    @Test
    fun httpUploadUsesBearerBinaryMultipartAndDisconnectsConnection() {
        val connection = FakeConnection("[{\"id\":\"i123\"}]")
        val api = IntervalsApiClient { url -> connection.also { it.requestedUrl = url } }
        val bytes = byteArrayOf(0, 10, 13, -1, 42)
        assertEquals(listOf("i123"), api.upload(token(), "러닝 & test", "openrunpod-record", bytes))
        assertEquals("Bearer test-access-token", connection.getRequestProperty("Authorization"))
        assertEquals("POST", connection.requestMethod)
        assertTrue(connection.disconnected)
        assertFalse(connection.instanceFollowRedirects)
        assertEquals("러닝 & test", query(connection.requestedUrl!!.query)["name"])
        val body = connection.sent.toByteArray()
        val text = body.toString(Charsets.ISO_8859_1)
        assertTrue(text.contains("name=\"file\"; filename=\"openrunpod-record.fit\"\r\n"))
        assertTrue(text.contains("Content-Type: application/vnd.ant.fit\r\n\r\n"))
        val payloadStart = text.indexOf("\r\n\r\n") + 4
        assertTrue(bytes.contentEquals(body.copyOfRange(payloadStart, payloadStart + bytes.size)))
    }

    @Test
    fun weekFetchesPlannedAndCompletedActivitiesThroughSunday() {
        val planned = FakeConnection(
            """[{"id":42,"name":"Fast","type":"Run","start_date_local":"2026-11-23T07:30","workout_doc":{"steps":[{"duration":90}]}}]""",
            200,
        )
        val completed = FakeConnection(
            """[{"id":"i456","name":"Morning Run","type":"Run","start_date_local":"2026-11-23T07:35","paired_event_id":42}]""",
            200,
        )
        val requests = ArrayDeque(listOf(planned, completed))
        val remote = IntervalsApiClient { url -> requests.removeFirst().also { it.requestedUrl = url } }
        val week = remote.loadWeek(token(), "2026-11-23", "2026-11-29")
        assertEquals(listOf("42", "i456"), week.map { it.id })
        assertEquals(42.toString(), week.last().pairedEventId)
        assertEquals(90_000L, week.first().steps.single().durationMs)
        listOf(planned, completed).forEach { request ->
            assertEquals("GET", request.requestMethod)
            assertEquals("Bearer test-access-token", request.getRequestProperty("Authorization"))
            assertEquals("2026-11-23", query(request.requestedUrl!!.query)["oldest"])
            assertTrue(request.disconnected)
        }
        assertEquals("2026-11-29", query(planned.requestedUrl!!.query)["newest"])
        assertEquals("2026-11-29T23:59:59", query(completed.requestedUrl!!.query)["newest"])
        assertEquals("WORKOUT", query(planned.requestedUrl!!.query)["category"])
        assertTrue(completed.requestedUrl!!.path.endsWith("/activities"))
    }

    @Test
    fun calendarPermissionUpgradeKeepsLegacyUploadAndWorkoutUploadIsAccountBoundAndIdempotent() {
        storage.saveToken(token())
        val repo = repository()
        assertThrows(IllegalArgumentException::class.java) { repo.loadWeek("2026-11-23", "2026-11-29") }
        val workout = temporaryFolder.newFolder("test-workout")
        File(workout, "activity.fit").writeBytes(byteArrayOf(1, 2, 3))
        assertThrows(IllegalArgumentException::class.java) { repo.uploadWorkout(workout, "Workout", "someone-else", "42") }
        val receipt = repo.uploadWorkout(workout, "Workout", "athlete", "42")
        assertEquals("openrunpod-interval-test-workout", remote.externalId)
        assertEquals(receipt, repo.uploadWorkout(workout, "Workout", "athlete", "42"))
        assertEquals(1, remote.uploads)
        storage.saveToken(IntervalsToken("test-access-token", "ACTIVITY:WRITE,CALENDAR:READ", "athlete", "Runner"))
        assertTrue(repo.loadWeek("2026-11-23", "2026-11-29").isEmpty())
    }

    @Test
    fun stairStepperRetryResumesTypeUpdateWithoutUploadingAgain() {
        storage.saveToken(token())
        val repo = repository()
        val dir = temporaryFolder.newFolder()
        File(dir, "activity.fit").writeBytes(byteArrayOf(1))
        remote.stairTypeFailure = IntervalsHttpException(503)
        assertThrows(IntervalsHttpException::class.java) {
            repo.uploadWorkout(dir, "계단 활동", "athlete", "", "StairStepper")
        }
        remote.stairTypeFailure = null
        repo.uploadWorkout(dir, "계단 활동", "athlete", "", "StairStepper")
        assertEquals(1, remote.uploads)
    }

    @Test
    fun stairStepperUploadSetsTheExplicitActivityType() {
        val upload = FakeConnection("""{"id":"i456"}""")
        val update = FakeConnection("""{"id":"i456","type":"StairStepper"}""", 200)
        val client = IntervalsApiClient { url ->
            (if (url.path.endsWith("/activities")) upload else update).also { it.requestedUrl = url }
        }
        val ids = client.uploadStairFit(token(), "계단 활동", "run-1", byteArrayOf(1))
        assertEquals(listOf("i456"), ids)
        client.setStairStepperType(token(), ids.single())
        assertEquals("POST", upload.requestMethod)
        assertEquals("PUT", update.requestMethod)
        assertEquals("/api/v1/activity/i456", update.requestedUrl!!.path)
        assertEquals("StairStepper", org.json.JSONObject(update.sent.toString("UTF-8")).getString("type"))
    }

    @Test
    fun workoutBlockSyncUsesTimeStreamIndicesAndKeepsRecoveryLabels() {
        val time = FakeConnection("""[{"type":"time","data":[0,1,2,4,6,7,9]}]""", 200)
        val update = FakeConnection("{}", 200)
        val client = IntervalsApiClient { url ->
            (if (url.path.endsWith("/streams.json")) time else update).also { it.requestedUrl = url }
        }
        client.setWorkoutBlockLaps(token(), "i456", listOf(
            WorkoutBlockLap("빠르게", 0, 3, false),
            WorkoutBlockLap("회복", 3, 6, true),
            WorkoutBlockLap("마무리", 6, 9, false),
        ))
        assertEquals("types=time", time.requestedUrl!!.query)
        assertEquals("PUT", update.requestMethod)
        assertEquals("/api/v1/activity/i456/intervals", update.requestedUrl!!.path)
        assertEquals("all=true", update.requestedUrl!!.query)
        val rows = org.json.JSONArray(update.sent.toString("UTF-8"))
        assertEquals(3, rows.length())
        assertEquals(listOf(0 to 3, 3 to 4, 4 to 7), (0 until rows.length()).map {
            val row = rows.getJSONObject(it)
            row.getInt("start_index") to row.getInt("end_index")
        })
        assertEquals("RECOVERY", rows.getJSONObject(1).getString("type"))
        assertEquals("회복", rows.getJSONObject(1).getString("label"))
    }

    @Test
    fun workoutBlockSyncRetryReusesTheUploadedActivity() {
        storage.saveToken(token())
        val repo = repository()
        val dir = temporaryFolder.newFolder()
        File(dir, "activity.fit").writeBytes(byteArrayOf(1))
        File(dir, "run.json").writeText("""{"workoutBlockLaps":[{"label":"Fast","start":0,"end":10,"recovery":false}]}""")
        remote.workoutLapsFailure = IntervalsHttpException(503)
        assertThrows(IntervalsHttpException::class.java) { repo.uploadWorkout(dir, "Workout", "athlete", "42") }
        remote.workoutLapsFailure = null
        repo.uploadWorkout(dir, "Workout", "athlete", "42")
        assertEquals(1, remote.uploads)
        assertEquals(listOf(WorkoutBlockLap("Fast", 0, 10, false)), remote.workoutLaps)
    }

    @Test
    fun workoutUploadPairsCalendarEventAndReadsCurrentResponse() {
        val connection = FakeConnection("""{"id":"i456","activities":[{"id":"i456"},{"id":"i789"}]}""", 200)
        val client = IntervalsApiClient { url -> connection.also { it.requestedUrl = url } }
        assertEquals(listOf("i456", "i789"), client.uploadWorkout(token(), "Run", "test", 42, byteArrayOf(1)))
        assertEquals("42", query(connection.requestedUrl!!.query)["paired_event_id"])
    }

    @Test
    fun tokenExchangeUsesFormAndHttpErrorsNeverExposeResponseBody() {
        val connection =
            FakeConnection("""{"access_token":"test-access-token","scope":"ACTIVITY:WRITE","athlete":{"id":"athlete","name":"Runner"}}""")
        val api = IntervalsApiClient { url -> connection.also { it.requestedUrl = url } }
        val result = api.exchangeCode("shared-client", "test-secret", "code+value")
        assertEquals("test-access-token", result.accessToken)
        assertEquals("code+value", query(connection.sent.toString("UTF-8"))["code"])
        assertEquals("test-secret", query(connection.sent.toString("UTF-8"))["client_secret"])
        assertNull(connection.getRequestProperty("Authorization"))
        val failure = FakeConnection("sensitive-response", 401)
        val error =
            assertThrows(IntervalsHttpException::class.java) {
                IntervalsApiClient { failure }.upload(token(), "run", "id", byteArrayOf(1))
            }
        assertFalse(error.message!!.contains("sensitive-response"))
        assertTrue(failure.disconnected)
    }

    private fun repository(sessions: SessionStore = SessionStore(temporaryFolder.newFolder())) =
        IntervalsRepository(sessions, storage, remote, config, { clock }, { "nonce" })

    private fun record(sessions: SessionStore): File {
        val dir = sessions.newSessionDir("20261120_090000")
        SessionRecorder(dir, mapOf("recording_started_at_ms" to Instant.parse("2026-11-20T00:00:00Z").toEpochMilli().toString())).use {
            repeat(4) { index -> it.writeRunningSample(RunningSample((index + 1) * 750L, 0.75, 2.25, 160.0, 3.0)) }
            it.finishTiming(4000)
        }
        File(dir, "name.txt").writeText("저녁 러닝")
        return dir
    }

    private fun query(value: String) =
        value.split('&').associate {
            val split = it.indexOf('=')
            URLDecoder.decode(it.substring(0, split), "UTF-8") to URLDecoder.decode(it.substring(split + 1), "UTF-8")
        }

    private fun token() = IntervalsToken("test-access-token", "ACTIVITY:WRITE", "athlete", "Runner")

    private class FakeRemote : IntervalsRemote {
        var exchanges = 0
        var stairTypeFailure: RuntimeException? = null
        var workoutLapsFailure: RuntimeException? = null
        var workoutLaps = emptyList<WorkoutBlockLap>()
        var uploads = 0
        var lastCode: String? = null
        var externalId: String? = null
        var uploadName: String? = null
        var uploadedBytes: ByteArray? = null
        var uploadFailure: Exception? = null

        override fun authenticateApiKey(athleteId: String, apiKey: String) =
            IntervalsToken(apiKey, "ACTIVITY:WRITE,CALENDAR:READ", athleteId, "Runner", usesApiKey = true)

        override fun loadWeek(token: IntervalsToken, oldest: String, newest: String): List<IntervalsCalendarEntry> = emptyList()

        override fun uploadStairFit(token: IntervalsToken, name: String, externalId: String, bytes: ByteArray): List<String> =
            uploadWorkout(token, name, externalId, null, bytes)

        override fun setStairStepperType(token: IntervalsToken, activityId: String) {
            stairTypeFailure?.let { throw it }
        }

        override fun setWorkoutBlockLaps(token: IntervalsToken, activityId: String, laps: List<WorkoutBlockLap>) {
            workoutLapsFailure?.let { throw it }
            workoutLaps = laps
        }

        override fun uploadWorkout(token: IntervalsToken, name: String, externalId: String, eventId: Int?, bytes: ByteArray): List<String> =
            upload(token, name, externalId, bytes)

        override fun exchangeCode(
            clientId: String,
            clientSecret: String,
            code: String,
        ): IntervalsToken {
            exchanges++
            lastCode = code
            return IntervalsToken("test-access-token", "ACTIVITY:WRITE", "athlete", "Runner")
        }

        override fun upload(
            token: IntervalsToken,
            name: String,
            externalId: String,
            bytes: ByteArray,
        ): List<String> {
            uploads++
            uploadFailure?.let { throw it }
            this.externalId = externalId
            uploadName = name
            uploadedBytes = bytes
            return listOf("i123")
        }
    }

    private class FakeConnection(
        private val response: String,
        private val status: Int = 201,
    ) : HttpURLConnection(URL("https://example.invalid")) {
        val sent = ByteArrayOutputStream()
        var disconnected = false
        var requestedUrl: URL? = null

        override fun connect() = Unit

        override fun usingProxy() = false

        override fun disconnect() {
            disconnected = true
        }

        override fun getOutputStream() = sent

        override fun getInputStream() = ByteArrayInputStream(response.toByteArray(Charsets.UTF_8))

        override fun getResponseCode() = status
    }
}
