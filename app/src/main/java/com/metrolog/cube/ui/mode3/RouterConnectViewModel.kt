package com.metrolog.cube.ui.mode3

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.metrolog.cube.connection.ConnectionResult
import com.metrolog.cube.connection.CubeCandidate
import com.metrolog.cube.connection.WifiFailureReason
import com.metrolog.cube.connection.mode3.RouterClientStrategy
import com.metrolog.cube.core.model.CubeEndpoint
import com.metrolog.cube.core.model.CubeProfile
import com.metrolog.cube.core.model.DiscoveredCube
import com.metrolog.cube.core.model.DiscoverySource
import com.metrolog.cube.discovery.CompositeCubeDiscovery
import com.metrolog.cube.discovery.CubeDiscovery
import com.metrolog.cube.discovery.FakeCubeDiscovery
import com.metrolog.cube.discovery.NsdCubeDiscovery
import com.metrolog.cube.discovery.UdpBroadcastCubeDiscovery
import com.metrolog.cube.network.CubeApiClient
import com.metrolog.cube.network.NetworkBinder
import com.metrolog.cube.network.WifiConnector
import com.metrolog.cube.network.WifiScanner
import com.metrolog.cube.permissions.Permissions
import com.metrolog.cube.permissions.Prerequisites
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * ViewModel экрана способа 3.
 *
 * Отвечает за три вещи:
 *  1. автопоиск — постоянно, пока экран открыт, без кнопки «Искать»;
 *  2. умный повторный вход — если телефон уже в сети Куба, не заставлять проходить всё заново;
 *  3. превращение доменных результатов в состояния экрана ([StateMapping]).
 *
 * Что здесь НЕ делается: ни одной строки работы с Wi-Fi API напрямую. Всё уходит в
 * [RouterClientStrategy]. Это и есть изоляция способа 3.
 */
class RouterConnectViewModel(
    application: Application,
    private val strategy: RouterClientStrategy,
    private val binder: NetworkBinder,
    /**
     * Источник обнаружения — ОБЯЗАТЕЛЬНАЯ зависимость конструктора, а не изменяемое свойство.
     *
     * Так было не сразу, и это стоило падения на старте: свойство выставлялось снаружи уже
     * после создания ViewModel, а `init { observeRepository() }` успевал вызвать recompute(),
     * который читает `discovery.name` — NullPointerException ещё до первого кадра экрана.
     * Зависимость, без которой объект неработоспособен, обязана быть в конструкторе: тогда
     * такое состояние просто невозможно выразить.
     */
    val discovery: CubeDiscovery,
    private val scanner: WifiScanner = WifiScanner(application),
) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(RouterConnectUiState())
    val state: StateFlow<RouterConnectUiState> = _state.asStateFlow()

    /** Разовые команды экрану (запрос разрешений, открытие настроек). */
    private val _effects = MutableSharedFlow<UiEffect>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val effects: SharedFlow<UiEffect> = _effects.asSharedFlow()

    private val knownCubes = MutableStateFlow<List<CubeProfile>>(emptyList())
    private val visibleSsids = MutableStateFlow<List<String>>(emptyList())
    private val discovered = MutableStateFlow<List<DiscoveredCube>>(emptyList())
    private val probeResults = MutableStateFlow<Map<String, ConnectionResult.Success>>(emptyMap())

    /** Серийник Куба, известный из сценария поверки. Фокус экрана. */
    private var focusedSerial: String? = null

    /** Сети, к которым мы уже пытались подключиться: защита от повторных системных диалогов. */
    private val connectJobs = mutableMapOf<String, Job>()

    /** Ключи пунктов, для которых уже запущена проверка по HTTP — защита от дублирующих опросов. */
    private val verifyingKeys = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )

    private var scanJob: Job? = null
    private var discoveryJob: Job? = null
    private var lifecycleStarted = false

    init {
        observeRepository()
    }

    private fun observeRepository() {
        viewModelScope.launch {
            (getApplication() as? com.metrolog.cube.CubeApp)?.cubeRepository?.cubes
                ?.collectLatest { cubes ->
                    knownCubes.value = cubes
                    strategy.updateKnownCubes(cubes)
                    recompute()
                }
        }
    }

    /** Установить фокус на конкретном Кубе (серийник пришёл из сценария поверки). */
    fun setFocusedSerial(serial: String?) {
        focusedSerial = serial
        recompute()
    }

    /**
     * Экран стал видимым. Именно здесь запускается автопоиск — и он идемпотентен: повторный
     * вызов (например, после поворота экрана) не создаёт второй цикл сканирования.
     */
    fun onStart() {
        if (lifecycleStarted) return
        lifecycleStarted = true
        viewModelScope.launch { startPipeline() }
    }

    /** Экран ушёл в фон: останавливаем сканирование и отпускаем ресурсы. */
    fun onStop() {
        lifecycleStarted = false
        stopPipeline()
        strategy.release()
    }

    private suspend fun startPipeline() {
        val prerequisites = Prerequisites.check(getApplication())
        _state.update { it.copy(prerequisites = prerequisites) }

        if (!prerequisites.permissionsSatisfied) {
            _state.update {
                it.copy(
                    phase = Phase.PrerequisitesMissing(prerequisites),
                    message = StatusMessage.permissionsMissing(prerequisites.missingPermissions),
                )
            }
            return
        }
        if (!prerequisites.wifiEnabled) {
            _state.update {
                it.copy(
                    phase = Phase.PrerequisitesMissing(prerequisites),
                    message = StatusMessage.wifiDisabled(),
                )
            }
            return
        }
        if (!prerequisites.locationEnabled) {
            _state.update {
                it.copy(
                    phase = Phase.PrerequisitesMissing(prerequisites),
                    message = StatusMessage.locationDisabled(),
                )
            }
            return
        }

        // Умный повторный вход: если телефон уже в сети Куба — не заставляем подключаться заново.
        val currentSsid = strategy.currentJoinedSsid()
        val alreadyJoined = currentSsid != null &&
            knownCubes.value.any { it.matchesSsid(currentSsid) }

        if (alreadyJoined) {
            Log.i(TAG, "smart resume: уже в сети $currentSsid")
            _state.update {
                it.copy(
                    phase = Phase.DiscoveringCube(
                        ssid = currentSsid!!,
                        serial = knownCubes.value.first { profile -> profile.matchesSsid(currentSsid) }.serialNumber,
                    ),
                )
            }
        }

        // Сканирование запускаем ВСЕГДА, в том числе при «умном входе».
        //
        // Раньше оно шло только в ветке else, и это было ошибкой: при повторном входе экран не
        // показывал список сетей вообще, поэтому метролог не мог понять, какие сети рядом и
        // почему, например, второй Куб не виден. Скан дешёвый и уже ограничен троттлингом.
        startScanning()

        // Поиск Куба в сети идёт в любом случае: и после подключения, и при повторном входе.
        startDiscovery()
    }

    private fun startScanning() {
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            scanner.scanResults()
                .catch { e -> Log.w(TAG, "scan failed", e) }
                .collect { snapshot ->
                    visibleSsids.value = snapshot.results.map { it.SSID ?: "" }.filter { it.isNotEmpty() }

                    // Полный список сетей для экрана: с уровнем сигнала и признаком «это сеть Куба».
                    // Дубликаты по SSID убираем (у одного роутера бывает несколько точек доступа),
                    // оставляя точку с лучшим сигналом.
                    val currentSsid = strategy.currentJoinedSsid()
                    val networks = snapshot.results
                        .filter { !it.SSID.isNullOrBlank() }
                        .groupBy { CubeProfile.normalizeSsid(it.SSID!!) }
                        .map { (_, group) ->
                            val best = group.maxByOrNull { it.level } ?: group.first()
                            val ssid = best.SSID!!
                            VisibleNetwork(
                                ssid = ssid,
                                level = best.level,
                                // Признак шифрования берём из capabilities: у открытой сети там
                                // только [ESS], у защищённой появляются WPA/WEP/SAE/PSK.
                                secured = best.capabilities.contains("WPA") ||
                                    best.capabilities.contains("WEP") ||
                                    best.capabilities.contains("SAE") ||
                                    best.capabilities.contains("PSK"),
                                matchedCube = knownCubes.value.firstOrNull { it.matchesSsid(ssid) },
                                isCurrent = currentSsid != null &&
                                    CubeProfile.normalizeSsid(currentSsid) ==
                                    CubeProfile.normalizeSsid(ssid),
                            )
                        }
                        .sortedWith(
                            // Сначала сети Куба, затем текущая, затем по уровню сигнала.
                            // level — это dBm (отрицательное число), поэтому «больше» = «сильнее»;
                            // в проценты он переводится только при отображении (WifiNetworkAdapter).
                            compareByDescending<VisibleNetwork> { it.isCubeNetwork }
                                .thenByDescending { it.isCurrent }
                                .thenByDescending { it.level },
                        )

                    val visibleKnown = networks.count { it.isCubeNetwork }
                    _state.update { it.copy(visibleNetworks = networks) }
                    if (_state.value.phase !is Phase.ConnectingToRouter &&
                        _state.value.phase !is Phase.VerifyingCube &&
                        _state.value.phase !is Phase.Ready
                    ) {
                        _state.update {
                            it.copy(
                                phase = Phase.Scanning(
                                    visibleCubes = visibleKnown,
                                    visibleNetworks = visibleSsids.value.size,
                                ),
                            )
                        }
                    }
                    recompute()
                }
        }
    }

    private fun startDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = viewModelScope.launch {
            // MulticastLock берём на время поиска и снимаем в finally:
            // забытый lock — это разряженная батарея к моменту следующей поверки.
            binder.acquireMulticastLock()
            try {
                discovery.discover()
                    .catch { e -> Log.w(TAG, "discovery failed", e) }
                    .collect { cubes ->
                        discovered.value = cubes
                        recompute()
                    }
            } finally {
                binder.releaseMulticastLock()
            }
        }
    }

    private fun stopPipeline() {
        scanJob?.cancel()
        scanJob = null
        discoveryJob?.cancel()
        discoveryJob = null
        connectJobs.values.forEach { it.cancel() }
        connectJobs.clear()
    }

    /** Пересобрать состояние экрана из текущих данных. Единственная точка правды для UI. */
    private fun recompute() {
        val items = StateMapping.buildItems(
            knownCubes = knownCubes.value,
            visibleSsids = visibleSsids.value,
            discovered = discovered.value,
            probeResults = probeResults.value,
            focusedSerial = focusedSerial,
        )
        _state.update { current ->
            current.copy(
                items = items,
                focusedSerial = focusedSerial,
                lastDiscoveryMechanism = discovery.name,
            )
        }

        // Автоматическое подключение, когда серийник известен заранее.
        maybeAutoConnect()

        // И автоматическая проверка, когда адрес уже известен и телефон в нужной сети.
        maybeAutoVerify()
    }

    /**
     * Проверить Куб автоматически, если адрес найден, а телефон уже находится в его сети.
     *
     * Зачем отдельно от [maybeAutoConnect]: в сценарии «умного повторного входа» подключаться к
     * Wi-Fi не нужно (мы уже там), поэтому [connect] не вызывается — и без этого метода экран
     * навсегда застревал в состоянии «Проверяем Куб по адресу…», хотя Куб уже отвечал.
     *
     * Повторные проверки не запускаются: результат складывается в [probeResults], и запись
     * в этом множестве — признак, что по адресу уже опрашивали.
     */
    private fun maybeAutoVerify() {
        val item = _state.value.items.firstOrNull { candidate ->
            val state = candidate.state
            val host = candidate.host
            val port = candidate.port
            state is CubeListItemState.Verifying && host != null && port != null &&
                probeResults.value["$host:$port"] == null &&
                verifyingKeys.add(candidate.key)
        } ?: return

        viewModelScope.launch {
            try {
                val result = strategy.probeCube(
                    endpoint = CubeEndpoint(item.host!!, item.port!!),
                    expectedSerial = item.serial,
                )
                handleConnectResult(item, result)
            } catch (e: Exception) {
                Log.e(TAG, "auto verify failed", e)
            } finally {
                verifyingKeys.remove(item.key)
            }
        }
    }

    /**
     * Автоподключение в режиме фокуса.
     *
     * Тонкость, из-за которой это нельзя делать «просто при появлении сети»: подключение
     * показывает СИСТЕМНЫЙ диалог. Если запускать его на каждое обновление списка (а список
     * обновляется каждые несколько секунд), диалог будет переоткрываться бесконечно. Поэтому:
     *  - подключаемся только когда серийник известен из поверки;
     *  - только один раз на сеть ([WifiConnector.hasAttempted]);
     *  - и только если телефон ещё не в этой сети.
     */
    private fun maybeAutoConnect() {
        val serial = focusedSerial ?: return
        val item = _state.value.items.firstOrNull {
            it.isFocused && it.state is CubeListItemState.NetworkVisible
        } ?: return
        val ssid = item.serial ?: return
        if (strategy.currentJoinedSsid()?.let { CubeProfile.normalizeSsid(it) } ==
            CubeProfile.normalizeSsid(ssid)
        ) {
            return
        }
        if (strategy.hasAttempted(ssid)) return
        connect(item)
    }

    /**
     * Подключиться к Кубу, которому соответствует пункт списка.
     * Вызывается и по тапу пользователя, и автоматически в режиме фокуса.
     */
    fun connect(item: CubeListItem) {
        val ssid = item.serial
        if (ssid == null) {
            // Неизвестное устройство: подключаться некуда, сеть не определена.
            _effects.tryEmit(UiEffect.ShowMessage(StatusMessage.unknown(
                "Для этого устройства не определена сеть. Подключитесь к нужному Wi-Fi вручную.",
            )))
            return
        }
        if (connectJobs[ssid]?.isActive == true) return // уже подключаемся — не дублируем

        strategy.markAttempted(ssid)
        setItemState(item.key, CubeListItemState.Connecting)
        _state.update {
            it.copy(
                phase = Phase.ConnectingToRouter(ssid, item.serial ?: ssid),
                message = null,
            )
        }

        connectJobs[ssid] = viewModelScope.launch {
            try {
                val candidate = CubeCandidate(
                    ssid = ssid,
                    advertisedSerial = item.serial,
                    host = item.host,
                    port = item.port,
                    knownProfile = knownCubes.value.firstOrNull {
                        CubeProfile.normalizeSsid(it.serialNumber) == CubeProfile.normalizeSsid(ssid)
                    },
                )

                // Если адрес ещё не известен, после подключения ждём анонс.
                if (candidate.host == null) {
                    _state.update { it.copy(phase = Phase.DiscoveringCube(ssid, item.serial)) }
                    setItemState(item.key, CubeListItemState.WaitingForAnnounce)
                }

                val result = strategy.connect(candidate, item.serial)
                handleConnectResult(item, result)
            } catch (e: Exception) {
                Log.e(TAG, "connect failed", e)
                setItemState(item.key, CubeListItemState.Failed(e.message ?: "неизвестная ошибка"))
                _state.update { it.copy(message = StatusMessage.unknown(e.message ?: "ошибка")) }
            } finally {
                connectJobs.remove(ssid)
            }
        }
    }

    private fun handleConnectResult(item: CubeListItem, result: ConnectionResult) {
        when (result) {
            is ConnectionResult.Success -> {
                probeResults.update { it + (result.endpoint.toString() to result) }
                val state = StateMapping.stateForVerified(
                    profile = item.let {
                        knownCubes.value.firstOrNull { profile ->
                            CubeProfile.normalizeSsid(profile.serialNumber) ==
                                CubeProfile.normalizeSsid(result.info.serialNumber)
                        }
                    } ?: CubeProfile(serialNumber = result.info.serialNumber),
                    info = result.info,
                    host = result.endpoint.host,
                    port = result.endpoint.port,
                )
                setItemState(item.key, state)
                _state.update {
                    it.copy(
                        phase = Phase.Ready(
                            serial = result.info.serialNumber,
                            host = result.endpoint.host,
                            port = result.endpoint.port,
                        ),
                        message = if (state is CubeListItemState.CalibrationExpired) {
                            StatusMessage(
                                kind = StatusMessage.Kind.WARNING,
                                title = "Поверка просрочена",
                                detail = "Куб №${result.info.serialNumber} найден и отвечает, " +
                                    "но срок поверки истёк: ${state.nextCalibrationDate ?: "дата неизвестна"}. " +
                                    "Проведение поверки может быть невозможно.",
                            )
                        } else {
                            null
                        },
                    )
                }
                recompute()
            }

            is ConnectionResult.AlienCube -> {
                setItemState(item.key, CubeListItemState.AlienCube(result.actualSerial, result.expectedSerial))
                _state.update {
                    it.copy(
                        message = StatusMessage.alienCube(result.actualSerial, result.expectedSerial),
                        phase = Phase.Scanning(0, visibleSsids.value.size),
                    )
                }
            }

            is ConnectionResult.CubeNotFound -> {
                setItemState(item.key, CubeListItemState.WaitingForAnnounce)
                _state.update {
                    it.copy(
                        message = StatusMessage.cubeDidNotAnnounce(item.serial ?: ""),
                        phase = Phase.DiscoveringCube(item.serial ?: "", item.serial ?: ""),
                    )
                }
            }

            is ConnectionResult.CubeUnreachable -> {
                setItemState(item.key, CubeListItemState.Unreachable(result.endpoint, result.detail))
                _state.update {
                    it.copy(message = StatusMessage.cubeUnreachable(result.endpoint, result.detail))
                }
            }

            is ConnectionResult.WifiNotConnected -> {
                setItemState(item.key, CubeListItemState.NetworkVisible)
                val ssid = item.serial ?: ""
                val message = when (result.reason) {
                    WifiFailureReason.USER_CANCELLED -> StatusMessage.userCancelled(ssid)
                    WifiFailureReason.UNAVAILABLE -> StatusMessage.wifiUnavailable(ssid)
                    WifiFailureReason.TIMEOUT -> StatusMessage.wifiTimeout(ssid)
                    WifiFailureReason.NO_IP_ADDRESS -> StatusMessage.noIpAddress(ssid)
                }
                _state.update {
                    it.copy(
                        message = message,
                        phase = Phase.Scanning(0, visibleSsids.value.size),
                    )
                }
            }

            is ConnectionResult.Failed -> {
                setItemState(item.key, CubeListItemState.Failed(result.cause.message ?: "ошибка"))
                _state.update {
                    it.copy(message = StatusMessage.unknown(result.cause.message ?: "ошибка"))
                }
            }
        }
    }

    private fun setItemState(key: String, state: CubeListItemState) {
        _state.update { current ->
            current.copy(items = current.items.map { if (it.key == key) it.copy(state = state) else it })
        }
    }

    /** Повторить подключение к пункту (кнопка «Повторить» в сообщении об ошибке). */
    fun retry(item: CubeListItem) {
        val ssid = item.serial ?: return
        strategy.resetAttempts()
        connect(item)
    }

    fun dismissMessage() {
        _state.update { it.copy(message = null) }
    }

    /** Развернуть/свернуть полный список видимых сетей. */
    fun toggleAllNetworks() {
        _state.update { it.copy(allNetworksExpanded = !it.allNetworksExpanded) }
    }

    /** Пользователь нажал действие в сообщении. */
    fun onMessageAction(action: MessageAction) {
        when (action) {
            MessageAction.REQUEST_PERMISSIONS -> {
                val missing = Permissions.missing(getApplication())
                _effects.tryEmit(UiEffect.RequestPermissions(missing.toTypedArray()))
            }

            MessageAction.OPEN_WIFI_SETTINGS -> _effects.tryEmit(UiEffect.OpenWifiSettings)
            MessageAction.OPEN_LOCATION_SETTINGS -> _effects.tryEmit(UiEffect.OpenLocationSettings)
            MessageAction.RETRY_CONNECT -> {
                val item = _state.value.items.firstOrNull { it.isFocused }
                    ?: _state.value.items.firstOrNull { it.state is CubeListItemState.NetworkVisible }
                item?.let { retry(it) }
            }
        }
    }

    /** Разрешения выданы/отозваны — перезапускаем конвейер с новыми условиями. */
    fun onPermissionsChanged() {
        lifecycleStarted = false
        onStart()
    }

    override fun onCleared() {
        stopPipeline()
        strategy.release()
        super.onCleared()
    }

    companion object {
        private const val TAG = "RouterConnectVM"
    }
}

/** Разовые действия экрана. */
sealed interface UiEffect {
    data class RequestPermissions(val permissions: Array<String>) : UiEffect
    data object OpenWifiSettings : UiEffect
    data object OpenLocationSettings : UiEffect
    data class ShowMessage(val message: StatusMessage) : UiEffect
}
