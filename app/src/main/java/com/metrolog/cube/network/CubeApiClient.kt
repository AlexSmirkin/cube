package com.metrolog.cube.network

import android.util.Log
import com.metrolog.cube.core.model.CubeEndpoint
import com.metrolog.cube.core.model.CubeInfo
import com.metrolog.cube.core.model.CubeProbeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Проверка Куба по HTTP API: доступность, серийный номер, версия ПО, даты поверки.
 *
 * Почему `HttpURLConnection` через [android.net.Network.openConnection], а не OkHttp:
 *  - это делает привязку к сети Куба ЯВНОЙ и локальной для каждого запроса. `bindProcessToNetwork`
 *    действует на всё приложение целиком (включая чужую аналитику), а здесь изоляция точнее;
 *  - у решения нет внешних сетевых зависимостей — меньше поводов для конфликтов версий при
 *    интеграции в существующий проект.
 *
 * Если в проекте-заказчике уже есть OkHttp/Retrofit, эквивалент — передать `network.socketFactory`
 * в `OkHttpClient.Builder()`; см. README.
 */
class CubeApiClient(
    private val binder: NetworkBinder,
    private val endpoints: List<String> = DEFAULT_INFO_PATHS,
) {

    /**
     * Опросить Куб.
     *
     * Пробуем несколько путей, потому что точный эндпоинт в задании не указан («детали в API Куба»).
     * Это осознанный компромисс: лишний запрос дешевле, чем «Куб не отвечает» на защите.
     *
     * @return [CubeProbeResult.Answered] — Куб ответил валидным JSON;
     *         [CubeProbeResult.BadResponse] — соединение есть, но ответ не тот;
     *         [CubeProbeResult.Unreachable] — соединение не установилось/таймаут.
     */
    suspend fun probe(endpoint: CubeEndpoint, timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS): CubeProbeResult {
        var lastBad: CubeProbeResult.BadResponse? = null
        var lastError: String? = null

        for (path in endpoints) {
            val attempt = withTimeoutOrNull(timeoutMillis.toLong() + 1_000) {
                withContext(Dispatchers.IO) { request(endpoint, path, timeoutMillis) }
            }
            when (attempt) {
                is CubeProbeResult.Answered -> return attempt
                is CubeProbeResult.BadResponse -> lastBad = attempt
                is CubeProbeResult.Unreachable -> lastError = attempt.detail
                null -> lastError = "таймаут ${timeoutMillis} мс"
            }
        }

        return lastBad ?: CubeProbeResult.Unreachable(
            endpoint = endpoint,
            detail = lastError ?: "нет ответа",
        )
    }

    private fun request(
        endpoint: CubeEndpoint,
        path: String,
        timeoutMillis: Int,
    ): CubeProbeResult {
        val url = URL("http", endpoint.host, endpoint.port, path)
        var connection: HttpURLConnection? = null
        return try {
            connection = openConnection(url, timeoutMillis)
            val code = connection.responseCode
            if (code !in 200..299) {
                return CubeProbeResult.BadResponse(
                    endpoint,
                    "HTTP $code на $path",
                )
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val info = CubeInfoParser.parse(body)
            if (info == null) {
                CubeProbeResult.BadResponse(
                    endpoint,
                    "ответ $path не распознан как данные Куба",
                )
            } else {
                CubeProbeResult.Answered(info, endpoint)
            }
        } catch (e: Exception) {
            Log.d(TAG, "probe ${endpoint.host}:${endpoint.port}$path failed: ${e.message}")
            CubeProbeResult.Unreachable(endpoint, e.message ?: e.javaClass.simpleName)
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Открыть соединение в сети Куба.
     *
     * Если привязка к сети есть — используем `Network.openConnection`: это гарантирует, что запрос
     * уйдёт в Wi-Fi, даже когда у Wi-Fi нет интернета и системный маршрут по умолчанию ведёт в LTE.
     * Это ровно тот случай, из-за которого «локальный IP недоступен», хотя сеть подключена.
     */
    private fun openConnection(url: URL, timeoutMillis: Int): HttpURLConnection {
        // Сеть Куба: либо та, к которой мы явно подключились, либо — в режиме «умного повторного
        // входа» — просто Wi-Fi сеть, в которой уже находится телефон. Без этого запрос уйдёт
        // в LTE, потому что у сети Куба нет интернета и она не является маршрутом по умолчанию.
        val network = binder.boundNetwork ?: binder.findWifiNetwork()
        val connection = if (network != null) {
            network.openConnection(url) as HttpURLConnection
        } else {
            url.openConnection() as HttpURLConnection
        }
        connection.requestMethod = "GET"
        connection.connectTimeout = timeoutMillis
        connection.readTimeout = timeoutMillis
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json")
        return connection
    }

    companion object {
        private const val TAG = "CubeApiClient"

        /**
         * Пути к «карточке» Куба. Порядок — от самого вероятного.
         * Точка адаптации при интеграции: оставить один реальный путь.
         */
        val DEFAULT_INFO_PATHS = listOf("/api/info", "/api/v1/info", "/info", "/status")

        const val DEFAULT_TIMEOUT_MILLIS = 3_000
    }
}

/**
 * Разбор ответа Куба.
 *
 * Вынесен отдельно и сделан терпимым к именам полей: спецификации нет, а гадать между
 * `serial_number` и `sn` бессмысленно — принимаем оба. Когда документация появится, правится
 * только этот объект.
 */
object CubeInfoParser {

    /** Имена полей, которые считаем серийным номером, в порядке приоритета. */
    private val SERIAL_KEYS = listOf("serial_number", "serialNumber", "serial", "sn", "number", "id")

    private val FIRMWARE_KEYS = listOf("firmware_version", "firmwareVersion", "firmware", "version", "sw_version")

    private val LAST_CALIBRATION_KEYS =
        listOf("calibration_date", "calibrationDate", "last_calibration_date", "verified_at", "poverka_date")

    private val NEXT_CALIBRATION_KEYS =
        listOf("next_calibration_date", "nextCalibrationDate", "calibration_valid_until", "valid_until", "poverka_until")

    fun parse(body: String): CubeInfo? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        val json = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            return null
        }
        // Часть прошивок заворачивает ответ в конверт {"data": {...}} или {"device": {...}}.
        val effective = json.optJSONObject("data")
            ?: json.optJSONObject("device")
            ?: json.optJSONObject("result")
            ?: json

        val serial = firstString(effective, SERIAL_KEYS) ?: return null
        return CubeInfo(
            serialNumber = serial,
            firmwareVersion = firstString(effective, FIRMWARE_KEYS),
            lastCalibrationDate = firstString(effective, LAST_CALIBRATION_KEYS),
            nextCalibrationDate = firstString(effective, NEXT_CALIBRATION_KEYS),
        )
    }

    private fun firstString(json: JSONObject, keys: List<String>): String? {
        for (key in keys) {
            if (json.has(key) && !json.isNull(key)) {
                val value = json.optString(key, "").trim()
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }
}
