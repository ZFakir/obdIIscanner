package com.swift.obd

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class FuelPriceInfo(
    val zarPerLiter: Double = 26.35, // Official SA Inland 93 ULP fallback (2026-12-02)
    val effectiveDate: String = "2026-12-02",
    val sourceLabel: String = "Default 93"
)

/**
 * Periodically pulls the official South Africa Inland 93 Unleaded (ULP) petrol price (ZAR/L)
 * from the Automobile Association of South Africa (aa.co.za) and caches it in SharedPreferences.
 */
class FuelPriceRepository(
    context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val PREFS_NAME = "swift_obd_prefs"
        private const val KEY_PRICE = "inland93_zar_per_l"
        private const val KEY_DATE = "inland93_effective_date"
        private const val KEY_SOURCE = "inland93_source"
        private const val KEY_FETCHED_MS = "inland93_fetched_ms"
        private const val REFRESH_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12 hours
        private const val AA_AJAX_URL = "https://aa.co.za/wp-admin/admin-ajax.php"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _priceInfo = MutableStateFlow(loadCached())
    val priceInfo: StateFlow<FuelPriceInfo> = _priceInfo.asStateFlow()

    private var schedulerJob: Job? = null

    private fun loadCached(): FuelPriceInfo {
        val savedPrice = prefs.getFloat(KEY_PRICE, 26.35f).toDouble()
        val savedDate = prefs.getString(KEY_DATE, "2026-12-02") ?: "2026-12-02"
        val savedSource = prefs.getString(KEY_SOURCE, "Cached 93") ?: "Cached 93"
        return FuelPriceInfo(
            zarPerLiter = if (savedPrice in 5.0..100.0) savedPrice else 26.35,
            effectiveDate = savedDate,
            sourceLabel = savedSource
        )
    }

    fun startPeriodicSync() {
        if (schedulerJob?.isActive == true) return
        schedulerJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val lastFetched = prefs.getLong(KEY_FETCHED_MS, 0L)
                val ageMs = System.currentTimeMillis() - lastFetched
                if (ageMs >= REFRESH_INTERVAL_MS) {
                    fetchNowInternal()
                }
                delay(60L * 60L * 1000L) // Re-check hourly; fetches only once every 12h
            }
        }
    }

    fun stop() {
        schedulerJob?.cancel()
        schedulerJob = null
    }

    fun refreshNow(onResult: ((Boolean, FuelPriceInfo) -> Unit)? = null) {
        scope.launch(Dispatchers.IO) {
            val ok = fetchNowInternal()
            onResult?.invoke(ok, _priceInfo.value)
        }
    }

    private fun fetchNowInternal(): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(AA_AJAX_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("Referer", "https://aa.co.za/fuel-pricing/")
                setRequestProperty("User-Agent", "SwiftOBD/1.0 (Android)")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write("action=getFuelPricesStart")
                writer.flush()
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return false

            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            val parsed = parseAaInland93(body) ?: return false

            prefs.edit()
                .putFloat(KEY_PRICE, parsed.zarPerLiter.toFloat())
                .putString(KEY_DATE, parsed.effectiveDate)
                .putString(KEY_SOURCE, parsed.sourceLabel)
                .putLong(KEY_FETCHED_MS, System.currentTimeMillis())
                .apply()

            _priceInfo.value = parsed
            true
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseAaInland93(jsonText: String): FuelPriceInfo? {
        return try {
            val root = JSONArray(jsonText)
            if (root.length() == 0) return null
            val pricesObj = root.getJSONObject(0).getJSONObject("prices")
            if (!pricesObj.optBoolean("ok", false)) return null
            val list = pricesObj.getJSONArray("fuelPrices")
            if (list.length() == 0) return null
            val latest = list.getJSONObject(0)
            val price = latest.optString("unleaded93Inland", "").toDoubleOrNull() ?: return null
            if (price !in 5.0..100.0) return null
            val date = latest.optString("updatedOn", "").ifBlank { "Live" }
            FuelPriceInfo(
                zarPerLiter = price,
                effectiveDate = date,
                sourceLabel = "AA SA 93"
            )
        } catch (_: Exception) {
            null
        }
    }
}
