package com.openrunpod.data

import android.content.SharedPreferences
import org.json.JSONObject

class IntervalsToken(
    val accessToken: String,
    val scope: String,
    val athleteId: String,
    val athleteName: String,
    val usesApiKey: Boolean = false,
) {
    private val scopes = scope.split(Regex("[,\\s]+"))
    val canUpload: Boolean get() = "ACTIVITY:WRITE" in scopes
    val canReadCalendar: Boolean get() = "CALENDAR:READ" in scopes || "CALENDAR:WRITE" in scopes

    override fun toString(): String = "IntervalsToken(athleteId=$athleteId, accessToken=<redacted>)"
}

data class PendingIntervalsAuthorization(
    val state: String,
    val createdAtMs: Long,
)

interface IntervalsSessionStorage {
    fun loadToken(): IntervalsToken?

    fun saveToken(token: IntervalsToken)

    fun loadPending(): PendingIntervalsAuthorization?

    fun savePending(pending: PendingIntervalsAuthorization)

    fun clearPending()

    fun clear()
}

/** Follow the IntervalsGym session format and keep access tokens local to each app. */
class IntervalsOAuthSessionStorage(
    private val prefs: SharedPreferences,
) : IntervalsSessionStorage {
    override fun loadToken(): IntervalsToken? =
        runCatching {
            val json = JSONObject(prefs.getString(TOKEN, null) ?: return null)
            IntervalsToken(
                json.getString("accessToken"),
                json.getString("scope"),
                json.getString("athleteId"),
                json.optString("athleteName"),
                json.optBoolean("usesApiKey"),
            ).takeIf { it.accessToken.isNotBlank() && it.canUpload }
        }.getOrNull()

    override fun saveToken(token: IntervalsToken) {
        prefs
            .edit()
            .putString(
                TOKEN,
                JSONObject()
                    .put("accessToken", token.accessToken)
                    .put("scope", token.scope)
                    .put("athleteId", token.athleteId)
                    .put("athleteName", token.athleteName)
                    .put("usesApiKey", token.usesApiKey)
                    .toString(),
            ).remove(STATE)
            .remove(CREATED_AT)
            .apply()
    }

    override fun loadPending(): PendingIntervalsAuthorization? =
        prefs.getString(STATE, null)?.let {
            PendingIntervalsAuthorization(it, prefs.getLong(CREATED_AT, 0))
        }

    override fun savePending(pending: PendingIntervalsAuthorization) {
        prefs
            .edit()
            .putString(STATE, pending.state)
            .putLong(CREATED_AT, pending.createdAtMs)
            .apply()
    }

    override fun clearPending() {
        prefs
            .edit()
            .remove(STATE)
            .remove(CREATED_AT)
            .apply()
    }

    override fun clear() {
        prefs
            .edit()
            .remove(TOKEN)
            .remove(STATE)
            .remove(CREATED_AT)
            .apply()
    }

    private companion object {
        const val TOKEN = "oauth_token"
        const val STATE = "oauth_pending_state"
        const val CREATED_AT = "oauth_pending_created_at"
    }
}
