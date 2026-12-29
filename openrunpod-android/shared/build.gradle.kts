import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

@Suppress("UNCHECKED_CAST")
val intervalsOAuth = rootProject.extra["intervalsOAuth"] as Map<String, String>

kotlin {
    androidTarget {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
        }
        androidMain.dependencies {
            implementation("org.jetbrains.compose.material:material-icons-core:1.7.3")
            api("androidx.activity:activity-compose:1.9.3")
            implementation("androidx.core:core-ktx:1.15.0")
            implementation("androidx.lifecycle:lifecycle-viewmodel:2.8.7")
            implementation("androidx.lifecycle:lifecycle-process:2.8.7")
            api("androidx.work:work-runtime:2.10.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
            implementation("com.garmin:fit:21.222.0")
            implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
        }
        androidUnitTest.dependencies {
            implementation("junit:junit:4.13.2")
            implementation("org.json:json:20240303")
        }
    }
}

android {
    namespace = "com.openrunpod.shared"
    compileSdk = 35
    defaultConfig {
        minSdk = 31
        // Only the personal debug variant may embed a developer's OAuth client.
        buildConfigField("String", "INTERVALS_CLIENT_ID", "\"\"")
        buildConfigField("String", "INTERVALS_CLIENT_SECRET", "\"\"")
        buildConfigField("String", "INTERVALS_REDIRECT_URI", "\"\"")
    }
    buildTypes {
        debug {
            buildConfigField("String", "INTERVALS_CLIENT_ID", intervalsOAuth.getValue("clientId"))
            buildConfigField("String", "INTERVALS_CLIENT_SECRET", intervalsOAuth.getValue("clientSecret"))
            buildConfigField("String", "INTERVALS_REDIRECT_URI", intervalsOAuth.getValue("redirectUri"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
    }
}

tasks.withType<Test>().configureEach {
    // Existing fixture assertions cover the Korean UI. Locale tests exercise both languages.
    systemProperty("user.language", "ko")
    systemProperty("user.country", "KR")
    // OfflineSessionTest: ./gradlew testDebugUnitTest -Psession=<session-directory>
    systemProperty("openrunpod.session", (project.findProperty("session") ?: "").toString())
    systemProperty("openrunpod.noAccelCal", (project.findProperty("noAccelCal") ?: "").toString())
    for (property in listOf("speedEvaluation", "endpointEvaluation", "landingEvaluation")) {
        systemProperty("openrunpod.$property", project.findProperty(property)?.toString().orEmpty())
    }
    testLogging {
        showStandardStreams = listOf("session", "speedEvaluation", "endpointEvaluation", "landingEvaluation").any(project::hasProperty)
    }
}

val temporalTrainingArguments = listOf(
    "trainingRecords", "trainingOut", "trainingMode", "trainingEpochs", "trainingAsset", "trainingHoldout",
).map { providers.gradleProperty(it).orElse("") }

tasks.register<JavaExec>("runTemporalTraining") {
    dependsOn("compileDebugUnitTestKotlinAndroid")
    classpath = files(provider { tasks.named<Test>("testDebugUnitTest").get().classpath })
    mainClass.set("com.openrunpod.pipeline.TemporalTrainingCli")
    argumentProviders.add(CommandLineArgumentProvider { temporalTrainingArguments.map { it.get() } })
}
