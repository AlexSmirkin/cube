package com.metrolog.cube.connection.mode3

import android.content.Context
import android.util.Log
import com.metrolog.cube.connection.ConnectionCapabilities
import com.metrolog.cube.connection.ConnectionMode
import com.metrolog.cube.connection.ConnectionResult
import com.metrolog.cube.connection.CubeCandidate
import com.metrolog.cube.connection.CubeConnectionStrategy
import com.metrolog.cube.connection.WifiFailureReason
import com.metrolog.cube.core.model.CubeEndpoint
import com.metrolog.cube.core.model.CubeProfile
import com.metrolog.cube.core.model.CubeProbeResult
import com.metrolog.cube.core.model.DiscoveredCube
import com.metrolog.cube.data.MeterCubeRepository
import com.metrolog.cube.discovery.CubeDiscovery
import com.metrolog.cube.network.CubeApiClient
import com.metrolog.cube.network.NetworkBinder
import com.metrolog.cube.network.WifiConnector
import com.metrolog.cube.network.WifiScanner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * СПОСОБ 3: Куб подключён к роутеру как обычный клиент, телефон — тоже.
 *
 * Чем это принципиально отличается от способа 2 и почему задача вообще существует:
 * в способе 2 Куб сам раздаёт сеть и является шлюзом, поэтому его адрес известен заранее
 * (адрес шлюза). Здесь Куб — такой же клиент, как телефон: роутер выдал ему произвольный адрес
 * по DHCP, и телефон этот адрес не знает. Шлюзом Куб не является, значит взять адрес «из шлюза»
 * нельзя. Единственный способ узнать адрес — услышать, как Куб сам о себе объявляет в сети.
 *
 * Поэтому весь способ сводится к трём шагам, и каждый из них может не получиться по своей причине:
 *
 *   1. найти сеть, чей SSID совпадает с серийником Куба из списка метролога;
 *   2. подключить телефон к этой сети (системный диалог, отмена пользователем, отсутствие сети);
 *   3. найти Куб ВНУТРИ сети (mDNS/UDP), привязать трафик к этой сети и опросить HTTP API.
 *
 * Класс намеренно не содержит ни строчки UI-логики: он возвращает доменные результаты, а
 * превращением их в состояния экрана занимается RouterConnectViewModel.
 */
class RouterClientStrategy(
    private val context: Context,
    private val binder: NetworkBinder,
    private val scanner: WifiScanner,
    private val connector: WifiConnector,
    private val discovery: CubeDiscovery,
    private val apiClient: CubeApiClient,
    private val repository: MeterCubeRepository,
    private val passphraseProvider: (String) -> String? = { null },
) : CubeConnectionStrategy {

    override val mode: ConnectionMode = ConnectionMode.ROUTER_CLIENT

    override val capabilities = ConnectionCapabilities(
        requiresWifiJoin = true,
        // Ключевое отличие от способа 2: адрес заранее НЕ известен.
        addressKnownInAdvance = false,
        requiresMulticastLock = true,
        supportsMultipleCubes = true,
    )

    /** Уже подключены к нужной сети — «умный повторный вход». Учитываем при открытии экрана. */
    fun currentJoinedSsid(): String? = binder.currentSsid()

    /**
     * Уже показывали системный диалог подключения к этой сети?
     *
     * Пробрасывается наружу, чтобы ViewModel могла соблюсти требование «нет лишних системных
     * диалогов», не получая доступа к самому [WifiConnector].
     */
    fun hasAttempted(ssid: String): Boolean = connector.hasAttempted(ssid)

    fun markAttempted(ssid: String) = connector.markAttempted(ssid)

    fun resetAttempts() = connector.resetAttempts()

    /**
     * Сети, чьё имя совпадает с серийником Куба из списка метролога.
     *
     * Сравнение без учёта регистра и кавычек: SSID приходит как `"CUBE-849201"`, а серийник в
     * списке — без кавычек. Наивное `ssid == serial` не сработало бы никогда — классическая
     * ошибка в этой задаче.
     */
    fun matchKnownNetworks(visibleSsids: List<String>): Map<String, CubeProfile> {
        val result = LinkedHashMap<String, CubeProfile>()
        visibleSsids.forEach { ssid ->
            val profile = knownCubes().firstOrNull { it.matchesSsid(ssid) }
            if (profile != null) result[ssid] = profile
        }
        return result
    }

    private fun knownCubes(): List<CubeProfile> = currentCubes

    @Volatile
    private var currentCubes: List<CubeProfile> = emptyList()

    fun updateKnownCubes(cubes: List<CubeProfile>) {
        currentCubes = cubes
    }

    /**
     * Поток кандидатов.
     *
     * Объединяем два независимых источника:
     *  - эфир (какие сети Кубов видны) — даёт SSID и понимание «сеть есть, но данных ещё нет»;
     *  - локальная сеть (кто в ней отозвался) — даёт адрес и порт.
     *
     * Именно это соединение двух потоков даёт требование «сеть видна, но данные ещё не читали»:
     * сеть в списке уже есть (по SSID), а Куб в ней ещё не отозвался.
     */
    fun candidates(visibleSsids: Flow<List<String>>): Flow<List<CubeCandidate>> {
        val discovered = discovery.discover()
        return combine(visibleSsids, discovered) { ssids, cubes ->
            buildCandidates(ssids, cubes)
        }
    }

    /**
     * Свести «что видно в эфире» и «кто отозвался в сети» в единый список кандидатов.
     *
     * Логика:
     *  - для каждой видимой сети, чей SSID = серийник известного Куба, создаём кандидата;
     *  - если для этой сети уже есть отозвавшийся Куб — подставляем его адрес;
     *  - Кубы, которые отозвались, но их сети нет в эфире (например, телефон уже подключён к этой
     *    сети, и скан не показывает текущую сеть на部分 устройствах), тоже попадают в список.
     */
    internal fun buildCandidates(
        visibleSsids: List<String>,
        discovered: List<DiscoveredCube>,
    ): List<CubeCandidate> {
        val cubes = currentCubes
        val result = LinkedHashMap<String, CubeCandidate>()

        fun serialOf(cube: DiscoveredCube): String? =
            cube.advertisedSerial ?: cubes.firstOrNull { profile ->
                profile.matchesSsid(visibleSsids.firstOrNull() ?: "")
            }?.serialNumber

        // 1. Сети, соответствующие известным Кубам.
        visibleSsids.forEach { ssid ->
            val profile = cubes.firstOrNull { it.matchesSsid(ssid) } ?: return@forEach
            // Ищем уже отозвавшийся Куб с этим серийником.
            val answered = discovered.firstOrNull { cube ->
                cube.advertisedSerial?.let { CubeProfile.normalizeSsid(it) == CubeProfile.normalizeSsid(profile.serialNumber) } == true
            }
            result[ssid] = CubeCandidate(
                ssid = ssid,
                advertisedSerial = answered?.advertisedSerial ?: profile.serialNumber,
                host = answered?.endpoint?.host,
                port = answered?.endpoint?.port,
                knownProfile = profile,
            )
        }

        // 2. Отозвавшиеся Кубы, чьей сети нет в эфире (в том числе чужие — их тоже надо показать).
        discovered.forEach { cube ->
            val key = cube.endpoint.host
            if (result.values.any { it.host == key }) return@forEach
            val profile = cube.advertisedSerial?.let { serial ->
                cubes.firstOrNull { it.matchesSsid(serial) }
            }
            val ssid = visibleSsids.firstOrNull { ssid -> profile?.matchesSsid(ssid) == true }
                ?: profile?.serialNumber
            result[ssid ?: key] = CubeCandidate(
                ssid = ssid,
                advertisedSerial = cube.advertisedSerial,
                host = cube.endpoint.host,
                port = cube.endpoint.port,
                knownProfile = profile,
            )
        }

        // Порядок: сначала кубы метролога, затем неизвестные.
        return result.values.sortedWith(
            compareBy({ it.knownProfile == null }, { it.knownProfile?.serialNumber ?: it.ssid ?: "" }),
        )
    }

    /**
     * Подключиться к сети кандидата, найти в ней Куб и проверить его.
     *
     * Порядок шагов важен: discovery запускается ТОЛЬКО после того, как получен IP-адрес в сети
     * Куба. Если начать искать раньше, пакеты уйдут через LTE и мы получим ложное «Куб не найден»,
     * хотя на самом деле мы просто искали не в той сети.
     */
    override suspend fun connect(
        candidate: CubeCandidate,
        expectedSerial: String?,
    ): ConnectionResult {
        // Шаг 1-2: подключение телефона к Wi-Fi (если ещё не подключены).
        val ssid = candidate.ssid
        if (ssid != null) {
            val current = binder.currentSsid()
            val alreadyIn = current != null &&
                CubeProfile.normalizeSsid(current) == CubeProfile.normalizeSsid(ssid)
            if (!alreadyIn) {
                when (val outcome = connector.connectToSsid(ssid, passphraseProvider(ssid))) {
                    is WifiConnector.ConnectOutcome.Connected -> {
                        Log.i(TAG, "connected to $ssid, local ip ${outcome.localIp}")
                    }

                    is WifiConnector.ConnectOutcome.ConnectedLegacy -> {
                        // Android 9 и ниже: объекта Network нет, но адрес получен.
                        Log.i(TAG, "connected (legacy path) to $ssid, local ip ${outcome.localIp}")
                    }

                    WifiConnector.ConnectOutcome.Cancelled ->
                        return ConnectionResult.WifiNotConnected(WifiFailureReason.USER_CANCELLED)

                    WifiConnector.ConnectOutcome.Unavailable ->
                        return ConnectionResult.WifiNotConnected(WifiFailureReason.UNAVAILABLE)

                    WifiConnector.ConnectOutcome.Timeout ->
                        return ConnectionResult.WifiNotConnected(WifiFailureReason.TIMEOUT)

                    is WifiConnector.ConnectOutcome.NoIpAddress -> {
                        // Подключились, но адрес не получен: discovery бессмысленен, потому что
                        // непонятно, в какой сети искать.
                        return ConnectionResult.WifiNotConnected(WifiFailureReason.NO_IP_ADDRESS)
                    }

                    WifiConnector.ConnectOutcome.Lost ->
                        return ConnectionResult.WifiNotConnected(WifiFailureReason.UNAVAILABLE)

                    is WifiConnector.ConnectOutcome.Failed ->
                        return ConnectionResult.Failed(outcome.cause)
                }
            }
        }

        // Шаг 3: адрес Куба и проверка по HTTP.
        val host = candidate.host
        val port = candidate.port
        if (host == null || port == null) {
            // Discovery не дал адреса. Это отдельная, честно называемая причина.
            return ConnectionResult.CubeNotFound(
                detail = "телефон в сети, но Куб не объявил о себе " +
                    "(проверьте, что он подключён к роутеру и не блокируется multicast)",
            )
        }

        return probeCube(CubeEndpoint(host, port), expectedSerial)
    }

    /** Проверка конкретного адреса: серийник, версия ПО, даты поверки. */
    suspend fun probeCube(
        endpoint: CubeEndpoint,
        expectedSerial: String?,
    ): ConnectionResult {
        return when (val probe = apiClient.probe(endpoint)) {
            is CubeProbeResult.Answered -> {
                val expected = expectedSerial ?: currentCubes.firstOrNull {
                    CubeProfile.normalizeSsid(it.serialNumber) ==
                        CubeProfile.normalizeSsid(probe.info.serialNumber)
                }?.serialNumber

                if (expected != null && !probe.info.matches(expected)) {
                    // Сеть называется серийником нашего Куба, а ответил другой прибор.
                    // Это не «ошибка сети», это отдельное состояние — подмена/ошибка настройки.
                    ConnectionResult.AlienCube(
                        actualSerial = probe.info.serialNumber,
                        expectedSerial = expected,
                    )
                } else {
                    ConnectionResult.Success(probe.info, endpoint)
                }
            }

            is CubeProbeResult.BadResponse -> ConnectionResult.CubeUnreachable(
                endpoint = endpoint.toString(),
                detail = probe.detail,
            )

            is CubeProbeResult.Unreachable -> ConnectionResult.CubeUnreachable(
                endpoint = endpoint.toString(),
                detail = probe.detail,
            )
        }
    }

    override fun discover(): Flow<List<CubeCandidate>> =
        discovery.discover().map { cubes -> buildCandidates(emptyList(), cubes) }

    /** Освободить всё, что способ 3 захватил. Обязательно вызывать при уходе с экрана. */
    override fun release() {
        binder.releaseAll()
        connector.resetAttempts()
    }

    companion object {
        private const val TAG = "RouterClientStrategy"
    }
}
