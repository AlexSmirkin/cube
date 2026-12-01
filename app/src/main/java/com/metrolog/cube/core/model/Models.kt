package com.metrolog.cube.core.model

/**
 * Куб из списка метролога — то, что известно ДО подключения.
 *
 * В способе 3 SSID роутера равен серийному номеру Куба, поэтому [serialNumber] — это ещё и
 * ожидаемое имя Wi-Fi сети. Это важное наблюдение: список кубов метролога превращается в список
 * известных SSID, и по нему можно искать сети, не имея никакой другой информации.
 */
data class CubeProfile(
    val serialNumber: String,
    /** Человекочитаемое имя/модель для UI. */
    val displayName: String = serialNumber,
    /** Дата последней поверки, известная из учётной системы (может отсутствовать). */
    val lastCalibrationDate: String? = null,
    /** Плановая дата следующей поверки, известная из учётной системы. */
    val nextCalibrationDate: String? = null,
) {
    /**
     * Нормализованное сравнение SSID с серийником.
     *
     * Тонкость: SSID в Android возвращается в кавычках (`"CUBE-1234"`), кроме того у части роутеров
     * имя сети отличается регистром или хвостовым пробелом. Сравниваем без учёта регистра и
     * обрамляющих кавычек/пробелов, иначе «сеть видна, но не находится» — классический баг.
     */
    fun matchesSsid(ssid: String): Boolean = normalizeSsid(ssid) == normalizeSsid(serialNumber)

    companion object {
        fun normalizeSsid(raw: String): String =
            raw.trim().removeSurrounding("\"").trim().uppercase()
    }
}

/**
 * Что Куб сообщил о себе по HTTP API после проверки.
 *
 * Поля повторяют то, что требуется в задании: серийный номер, версия ПО, даты поверки.
 * Имена полей в JSON у реального Куба могут отличаться — парсинг изолирован в
 * `network/CubeInfoParser.kt`, см. README («Допущения»).
 */
data class CubeInfo(
    val serialNumber: String,
    val firmwareVersion: String?,
    val lastCalibrationDate: String?,
    val nextCalibrationDate: String?,
) {
    /** Сверился ли Куб с ожидаемым серийником. */
    fun matches(expectedSerial: String): Boolean =
        CubeProfile.normalizeSsid(serialNumber) == CubeProfile.normalizeSsid(expectedSerial)
}

/**
 * Результат ответа Куба на запрос проверки. Отдельный тип нужен, чтобы различать «Куб ответил, но
 * это чужой Куб» и «Куб не ответил» — в задании это два разных состояния пункта списка.
 */
sealed interface CubeProbeResult {
    data class Answered(val info: CubeInfo, val endpoint: CubeEndpoint) : CubeProbeResult

    /** TCP-соединение установилось, но ответ невалиден (не тот JSON, не тот код). */
    data class BadResponse(val endpoint: CubeEndpoint, val detail: String) : CubeProbeResult

    data class Unreachable(val endpoint: CubeEndpoint, val detail: String) : CubeProbeResult
}

/** Адрес Куба в локальной сети, полученный от discovery. */
data class CubeEndpoint(val host: String, val port: Int) {
    override fun toString(): String = "$host:$port"
}

/**
 * Запись от механизма публикации Куба о себе в локальной сети (mDNS/NSD или UDP-broadcast).
 *
 * [source] важен для UI и для отладки: метрологу и разработчику надо понимать, каким механизмом
 * адрес был найден, — это прямо требуется критерием «ошибки объясняют причину».
 */
data class DiscoveredCube(
    val endpoint: CubeEndpoint,
    val advertisedSerial: String?,
    val serviceName: String?,
    val source: DiscoverySource,
    /** Момент обнаружения: записи устаревают, чтобы в списке не висели ушедшие устройства. */
    val discoveredAtMillis: Long,
)

enum class DiscoverySource {
    /** mDNS/DNS-SD через NsdManager. */
    NSD,

    /** UDP-broadcast: устройство периодически рассылает пакет с адресом и портом. */
    UDP_BROADCAST,

    /** Стенд разработчика (tools/fake_cube.py или встроенная заглушка). */
    FAKE,
}
