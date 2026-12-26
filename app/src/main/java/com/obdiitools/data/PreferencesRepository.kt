package com.obdiitools.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PreferencesRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    private object Keys {
        val SPEED_UNIT      = stringPreferencesKey("speed_unit")
        val TEMP_UNIT       = stringPreferencesKey("temp_unit")
        val PRESSURE_UNIT   = stringPreferencesKey("pressure_unit")
        val TORQUE_UNIT     = stringPreferencesKey("torque_unit")
        val AIR_MASS_UNIT      = stringPreferencesKey("air_mass_unit")
        val FUEL_ECONOMY_UNIT  = stringPreferencesKey("fuel_economy_unit")
        val ALERT_COOLANT      = intPreferencesKey("alert_coolant_max_c")
        val ALERT_FUEL      = intPreferencesKey("alert_fuel_min_pct")
        val ALERT_BATTERY   = floatPreferencesKey("alert_battery_min_v")
        val ALERT_RPM       = intPreferencesKey("alert_rpm_max")
        val KEEP_SCREEN_ON       = booleanPreferencesKey("keep_screen_on")
        val AUTO_CONNECT_LAST_ADAPTER = booleanPreferencesKey("auto_connect_last_adapter")
        val AUTO_LAUNCH_ON_ADAPTER_PRESENCE = booleanPreferencesKey("auto_launch_on_adapter_presence")
        val LAST_ADAPTER_ADDRESS = stringPreferencesKey("last_adapter_address")
        val LAST_ADAPTER_NAME = stringPreferencesKey("last_adapter_name")
        val LAST_ADAPTER_IS_BLE = booleanPreferencesKey("last_adapter_is_ble")
        val FUEL_PRICE_MODE      = stringPreferencesKey("fuel_price_mode")
        val MANUAL_FUEL_PRICE    = floatPreferencesKey("manual_fuel_price")
        val EIA_API_KEY          = stringPreferencesKey("eia_api_key")
        val EIA_FUEL_PRICE_USD   = floatPreferencesKey("eia_fuel_price_usd")  // -1f = not yet fetched
        val EIA_PRICE_UPDATED_MS = longPreferencesKey("eia_price_updated_ms")
    }

    val userPreferences: Flow<UserPreferences> = dataStore.data.map { prefs ->
        UserPreferences(
            speedUnit       = prefs[Keys.SPEED_UNIT]?.let    { runCatching { SpeedUnit.valueOf(it) }.getOrNull() }       ?: SpeedUnit.KMH,
            temperatureUnit = prefs[Keys.TEMP_UNIT]?.let     { runCatching { TemperatureUnit.valueOf(it) }.getOrNull() } ?: TemperatureUnit.CELSIUS,
            pressureUnit    = prefs[Keys.PRESSURE_UNIT]?.let { runCatching { PressureUnit.valueOf(it) }.getOrNull() }    ?: PressureUnit.KPA,
            torqueUnit      = prefs[Keys.TORQUE_UNIT]?.let   { runCatching { TorqueUnit.valueOf(it) }.getOrNull() }      ?: TorqueUnit.NM,
            airMassUnit     = prefs[Keys.AIR_MASS_UNIT]?.let      { runCatching { AirMassUnit.valueOf(it) }.getOrNull() }     ?: AirMassUnit.G_S,
            fuelEconomyUnit = prefs[Keys.FUEL_ECONOMY_UNIT]?.let { runCatching { FuelEconomyUnit.valueOf(it) }.getOrNull() } ?: FuelEconomyUnit.L100KM,
            alertThresholds = AlertThresholds(
                coolantMaxC = prefs[Keys.ALERT_COOLANT]  ?: 105,
                fuelMinPct  = prefs[Keys.ALERT_FUEL]     ?: 10,
                batteryMinV = prefs[Keys.ALERT_BATTERY]  ?: 11.8f,
                rpmMax      = prefs[Keys.ALERT_RPM]      ?: 6500,
            ),
            keepScreenOn          = prefs[Keys.KEEP_SCREEN_ON] ?: false,
            autoConnectToLastAdapter = prefs[Keys.AUTO_CONNECT_LAST_ADAPTER] ?: false,
            autoLaunchOnAdapterPresence = prefs[Keys.AUTO_LAUNCH_ON_ADAPTER_PRESENCE] ?: false,
            lastAdapterAddress    = prefs[Keys.LAST_ADAPTER_ADDRESS],
            lastAdapterName       = prefs[Keys.LAST_ADAPTER_NAME],
            lastAdapterIsBle      = prefs[Keys.LAST_ADAPTER_IS_BLE] ?: false,
            fuelPriceMode         = prefs[Keys.FUEL_PRICE_MODE]?.let { runCatching { FuelPriceMode.valueOf(it) }.getOrNull() } ?: FuelPriceMode.MANUAL,
            manualFuelPrice       = prefs[Keys.MANUAL_FUEL_PRICE] ?: 1.50f,
            eiaApiKey             = prefs[Keys.EIA_API_KEY] ?: "",
            eiaFuelPriceUsd       = prefs[Keys.EIA_FUEL_PRICE_USD]?.takeIf { it >= 0f },
            eiaFuelPriceUpdatedMs = prefs[Keys.EIA_PRICE_UPDATED_MS] ?: 0L,
        )
    }

    suspend fun setSpeedUnit(unit: SpeedUnit) {
        dataStore.edit { it[Keys.SPEED_UNIT] = unit.name }
    }

    suspend fun setTemperatureUnit(unit: TemperatureUnit) {
        dataStore.edit { it[Keys.TEMP_UNIT] = unit.name }
    }

    suspend fun setPressureUnit(unit: PressureUnit) {
        dataStore.edit { it[Keys.PRESSURE_UNIT] = unit.name }
    }

    suspend fun setTorqueUnit(unit: TorqueUnit) {
        dataStore.edit { it[Keys.TORQUE_UNIT] = unit.name }
    }

    suspend fun setAirMassUnit(unit: AirMassUnit) {
        dataStore.edit { it[Keys.AIR_MASS_UNIT] = unit.name }
    }

    suspend fun setFuelEconomyUnit(unit: FuelEconomyUnit) {
        dataStore.edit { it[Keys.FUEL_ECONOMY_UNIT] = unit.name }
    }

    suspend fun setAlertThresholds(thresholds: AlertThresholds) {
        dataStore.edit { prefs ->
            prefs[Keys.ALERT_COOLANT] = thresholds.coolantMaxC
            prefs[Keys.ALERT_FUEL]    = thresholds.fuelMinPct
            prefs[Keys.ALERT_BATTERY] = thresholds.batteryMinV
            prefs[Keys.ALERT_RPM]     = thresholds.rpmMax
        }
    }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        dataStore.edit { it[Keys.KEEP_SCREEN_ON] = enabled }
    }

    suspend fun setAutoConnectToLastAdapter(enabled: Boolean) {
        dataStore.edit { it[Keys.AUTO_CONNECT_LAST_ADAPTER] = enabled }
    }
    suspend fun setAutoLaunchOnAdapterPresence(enabled: Boolean) {
        dataStore.edit { it[Keys.AUTO_LAUNCH_ON_ADAPTER_PRESENCE] = enabled }
    }

    suspend fun setLastUsedAdapter(name: String, address: String, isBle: Boolean) {
        dataStore.edit {
            it[Keys.LAST_ADAPTER_NAME] = name
            it[Keys.LAST_ADAPTER_ADDRESS] = address
            it[Keys.LAST_ADAPTER_IS_BLE] = isBle
        }
    }

    suspend fun setFuelPriceMode(mode: FuelPriceMode) {
        dataStore.edit { it[Keys.FUEL_PRICE_MODE] = mode.name }
    }

    suspend fun setManualFuelPrice(price: Float) {
        dataStore.edit { it[Keys.MANUAL_FUEL_PRICE] = price }
    }

    suspend fun setEiaApiKey(key: String) {
        dataStore.edit { it[Keys.EIA_API_KEY] = key }
    }

    suspend fun setEiaFuelPrice(usdPerGallon: Float, updatedMs: Long) {
        dataStore.edit {
            it[Keys.EIA_FUEL_PRICE_USD]   = usdPerGallon
            it[Keys.EIA_PRICE_UPDATED_MS] = updatedMs
        }
    }
}
