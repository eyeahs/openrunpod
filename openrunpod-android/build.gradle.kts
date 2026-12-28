import java.util.Properties

plugins {
    id("com.android.application") version "8.7.3" apply false
    id("com.android.library") version "8.7.3" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.1.0" apply false
    id("org.jetbrains.compose") version "1.7.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
}

// Read the same private configuration as IntervalsGym. Keep credentials out of version control.
val oauthProperties = Properties()
val oauthPropertiesFile =
    file(
        providers.gradleProperty("openrunpod.oauth.properties").orNull
            ?: projectDir.resolve("../../private_settings/intervalsgym_oauth.properties").canonicalPath,
    )
if (oauthPropertiesFile.isFile) oauthPropertiesFile.inputStream().use(oauthProperties::load)

fun oauthProperty(
    name: String,
    fallback: String = "",
): String = providers.gradleProperty("openrunpod.oauth.$name").orNull ?: oauthProperties.getProperty(name, fallback)

fun configString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
val oauthRedirectScheme = oauthProperty("intervals.redirectScheme", "intervalsgym")
val oauthRedirectHost = oauthProperty("intervals.redirectHost", "intervals-oauth")

val intervalsOAuth = mapOf(
    "redirectScheme" to oauthRedirectScheme,
    "redirectHost" to oauthRedirectHost,
    "clientId" to configString(oauthProperty("intervals.clientId")),
    "clientSecret" to configString(oauthProperty("intervals.clientSecret")),
    "redirectUri" to configString("$oauthRedirectScheme://$oauthRedirectHost"),
)
extra["intervalsOAuth"] = intervalsOAuth
