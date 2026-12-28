plugins {
    id("com.android.application")
}

@Suppress("UNCHECKED_CAST")
val intervalsOAuth = rootProject.extra["intervalsOAuth"] as Map<String, String>

android {
    namespace = "com.openrunpod"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.openrunpod"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        manifestPlaceholders["intervalsOAuthRedirectScheme"] = intervalsOAuth.getValue("redirectScheme")
        manifestPlaceholders["intervalsOAuthRedirectHost"] = intervalsOAuth.getValue("redirectHost")
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":shared"))
}

tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
    dependsOn(":shared:testDebugUnitTest")
}
