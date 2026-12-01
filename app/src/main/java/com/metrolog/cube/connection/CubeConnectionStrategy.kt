package com.metrolog.cube.connection

import com.metrolog.cube.core.model.CubeProfile

/**
 * Стратегия подключения — граница изоляции трёх способов.
 *
 * Требование задания: «Способ 3 не должен ломать способы 1 и 2» и «код структурирован так, чтобы
 * третий способ был изолирован от первых двух». Оно выполняется так:
 *
 *  - экран и ViewModel знают ТОЛЬКО этот интерфейс и не знают ни одного класса Wi-Fi API;
 *  - способ 3 реализован целиком в пакете `connection.mode3` и не импортирует ничего из mode1/mode2;
 *  - способы 1 и 2 существуют как отдельные реализации с тем же контрактом, поэтому добавление
 *    третьего не потребовало правок в них (и наоборот).
 *
 * Границы пакетов проверяются юнит-тестом `ArchitectureIsolationTest`.
 */
interface CubeConnectionStrategy {

    /** Идентификатор способа — для UI и логов. */
    val mode: ConnectionMode

    /**
     * Что этот способ умеет. Экран способа 3 опирается на эти флаги, а не на `if (mode == THREE)`:
     * например, «сеть выбирает пользователь» — свойство способа, а не отдельная ветка логики.
     */
    val capabilities: ConnectionCapabilities

    /**
     * Запустить обнаружение. Возвращает поток находок, пока экран открыт.
     *
     * Способ 3 возвращает список кандидатов из локальной сети; способ 2 — единственный известный
     * адрес (шлюз), поэтому поток содержит ровно один элемент.
     */
    fun discover(): kotlinx.coroutines.flow.Flow<List<CubeCandidate>>

    /**
     * Подключиться к выбранному кандидату и проверить его.
     *
     * @param candidate кандидат из [discover]
     * @param expectedSerial серийник, известный из сценария поверки (может быть null)
     */
    suspend fun connect(
        candidate: CubeCandidate,
        expectedSerial: String?,
    ): ConnectionResult

    /** Освободить ресурсы: NetworkCallback, сокеты, MulticastLock, привязку процесса. */
    fun release()
}

enum class ConnectionMode(val title: String) {
    PHONE_HOTSPOT("Телефон раздаёт сеть"),
    CUBE_HOTSPOT("Куб раздаёт сеть"),
    ROUTER_CLIENT("Куб через роутер"),
}

/**
 * Описание того, как способ работает с сетью. Позволяет экрану не знать деталей, но показывать
 * корректный текст («адрес известен заранее» vs «адрес ищется в сети»).
 */
data class ConnectionCapabilities(
    /** Нужно ли подключать телефон к Wi-Fi (в способе 1 сеть раздаёт сам телефон). */
    val requiresWifiJoin: Boolean,
    /** Известен ли адрес Куба заранее (способ 2: Куб — шлюз). */
    val addressKnownInAdvance: Boolean,
    /** Нужен ли MulticastLock для получения анонсов. */
    val requiresMulticastLock: Boolean,
    /** Сколько Кубов может быть видно одновременно. */
    val supportsMultipleCubes: Boolean,
)

/**
 * Кандидат на подключение: то, что нашёл discovery.
 *
 * Для способа 3 это (SSID найденной сети + адрес Куба в ней). SSID и адрес связаны: сеть с именем
 * серийника — признак, что где-то в этой сети есть нужный Куб.
 */
data class CubeCandidate(
    /** Имя Wi-Fi сети, к которой нужно подключиться. Для способов 1/2 может быть null. */
    val ssid: String?,
    /** Серийник, заявленный самим устройством в анонсе (недоверенные данные!). */
    val advertisedSerial: String?,
    /** Адрес Куба, если уже известен. */
    val host: String?,
    val port: Int?,
    /** Известен ли Куб в списке метролога. */
    val knownProfile: CubeProfile?,
)

/** Результат подключения и проверки. */
sealed interface ConnectionResult {
    data class Success(
        val info: com.metrolog.cube.core.model.CubeInfo,
        val endpoint: com.metrolog.cube.core.model.CubeEndpoint,
    ) : ConnectionResult

    /** Подключились к сети, но Куб в ней не отвечает. */
    data class CubeNotFound(val detail: String) : ConnectionResult

    /** Куб ответил, но это чужое устройство. */
    data class AlienCube(
        val actualSerial: String,
        val expectedSerial: String?,
    ) : ConnectionResult

    /** Сеть есть, но телефон к ней не подключился. */
    data class WifiNotConnected(val reason: WifiFailureReason) : ConnectionResult

    /** Адрес Куба получен, но он не отвечает по HTTP. */
    data class CubeUnreachable(val endpoint: String, val detail: String) : ConnectionResult

    data class Failed(val cause: Throwable) : ConnectionResult
}

enum class WifiFailureReason {
    /** Пользователь закрыл системный диалог подключения. */
    USER_CANCELLED,

    /** Система не нашла сеть / не смогла подключиться. */
    UNAVAILABLE,

    /** Не дождались ответа системы. */
    TIMEOUT,

    /** Подключились, но IP не назначен. */
    NO_IP_ADDRESS,
}
