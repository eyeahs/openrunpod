package com.openrunpod

import android.content.SharedPreferences
import com.openrunpod.data.Prefs
import com.openrunpod.data.Settings
import com.openrunpod.pipeline.RunningProgramOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SettingsRepositoryTest {
    @Test
    fun runningProgramRemembersLastStartedOptions() {
        val storage = MemoryPreferences()
        assertEquals(RunningProgramOptions(), Prefs(storage).lastRunningProgramOptions)
        val last = RunningProgramOptions(
            targetTenths = 105, strideCount = 3, includeStrides = true,
            strideSpeedTenths = 152, easy = false,
        )
        Prefs(storage).lastRunningProgramOptions = last
        assertEquals(last, Prefs(storage).lastRunningProgramOptions)
        Prefs(storage).lastRunningProgramOptions = last.copy(strideSpeedTenths = null)
        assertEquals(last.copy(strideSpeedTenths = null), Prefs(storage).lastRunningProgramOptions)
    }

    @Test
    fun defaultsMatchExistingPreferences() {
        assertEquals(Settings(), Prefs(MemoryPreferences()).settings.value)
    }

    @Test
    fun editsPublishBeforePreferenceListenersRunAndSurviveRecreation() {
        val storage = MemoryPreferences()
        val prefs = Prefs(storage)

        prefs.setDisplayKmh(12.5)
        prefs.setDisplayGrade(4.0)
        prefs.setDeckAngleDegrees(0.5)

        val measurement = prefs.settings.value.measurement
        assertEquals(12.5, measurement.displayKmh, 0.0)
        assertEquals(4.0, measurement.displayGrade, 0.0)
        assertEquals(0.5, measurement.deckAngleDegrees, 0.000001)
        assertEquals(0.872686779, measurement.deckOffsetPct, 0.000001)
        assertEquals(prefs.settings.value, Prefs(storage).settings.value)
    }

    @Test
    fun changesFromAnotherWriterRefreshTheObservedSettings() {
        val storage = MemoryPreferences()
        val prefs = Prefs(storage)

        storage
            .edit()
            .putFloat("last_display_kmh", 11.5f)
            .apply()
        storage.notifyListeners()

        assertEquals(11.5, prefs.settings.value.measurement.displayKmh, 0.0)
    }

    @Test
    fun existingPercentOffsetIsShownAsAngleWithoutChangingItsValue() {
        val storage = MemoryPreferences()
        storage.edit().putFloat("deck_offset_pct", 1.0f).apply()
        val measurement = Prefs(storage).settings.value.measurement

        assertEquals(1.0, measurement.deckOffsetPct, 0.0)
        assertEquals(0.572938697, measurement.deckAngleDegrees, 0.000001)
    }

    @Test
    fun signedAnglesAndZeroRoundTripAndPersist() {
        val storage = MemoryPreferences()
        val prefs = Prefs(storage)
        listOf(-5.0, -0.5, 0.0, 0.5, 5.0).forEach { angle ->
            prefs.setDeckAngleDegrees(angle)
            val reloaded = Prefs(storage).settings.value.measurement
            assertEquals(angle, reloaded.deckAngleDegrees, 0.000001)
            assertEquals(prefs.deckOffsetPct, reloaded.deckOffsetPct, 0.0)
        }
    }

    @Test
    fun invalidAnglesDoNotOverwriteTheSavedBaseline() {
        val prefs = Prefs(MemoryPreferences())
        prefs.setDeckAngleDegrees(0.5)
        val before = prefs.settings.value

        listOf(-5.01, 5.01, Double.NaN, Double.POSITIVE_INFINITY).forEach { angle ->
            assertThrows(IllegalArgumentException::class.java) { prefs.setDeckAngleDegrees(angle) }
            assertEquals(before, prefs.settings.value)
        }
    }

    @Test
    fun internalCalibrationAndOdrChangesPreserveScreenSettings() {
        val storage = MemoryPreferences()
        val prefs = Prefs(storage)
        prefs.setDisplayKmh(11.0)
        val before = prefs.settings.value

        prefs.lastOdrHz = 863.1
        storage.notifyListeners()

        assertEquals(before, prefs.settings.value)
        assertEquals(863.1, prefs.lastOdrHz, 0.001)
    }
}

/** apply changes memory immediately; listeners can arrive later, as with a background Android writer. */
internal class MemoryPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()
    private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
    var transactionCount = 0
        private set

    fun notifyListeners() {
        listeners.forEach { it.onSharedPreferenceChanged(this, null) }
    }

    override fun getAll(): MutableMap<String, *> = values.toMutableMap()

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? = values[key] as? String ?: defValue

    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = (values[key] as? Set<*>)?.filterIsInstance<String>()?.toMutableSet() ?: defValues

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int = values[key] as? Int ?: defValue

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long = values[key] as? Long ?: defValue

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float = values[key] as? Float ?: defValue

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean = values[key] as? Boolean ?: defValue

    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners.add(listener)
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners.remove(listener)
    }

    override fun edit(): SharedPreferences.Editor =
        object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearRequested = false

            override fun putString(
                key: String,
                value: String?,
            ) = apply { pending[key] = value }

            override fun putStringSet(
                key: String,
                values: MutableSet<String>?,
            ) = apply { pending[key] = values?.toSet() }

            override fun putInt(
                key: String,
                value: Int,
            ) = apply { pending[key] = value }

            override fun putLong(
                key: String,
                value: Long,
            ) = apply { pending[key] = value }

            override fun putFloat(
                key: String,
                value: Float,
            ) = apply { pending[key] = value }

            override fun putBoolean(
                key: String,
                value: Boolean,
            ) = apply { pending[key] = value }

            override fun remove(key: String) = apply { pending[key] = null }

            override fun clear() = apply { clearRequested = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearRequested) values.clear()
                pending.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                transactionCount++
            }
        }
}
