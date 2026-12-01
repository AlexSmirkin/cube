package com.metrolog.cube.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.Inet4Address
import java.net.Socket
import kotlin.coroutines.resume

/**
 * Владелец «привязки к сети» — объект, который отвечает за то, чтобы пакеты приложения уходили
 * в Wi-Fi Куба, а не в LTE.
 *
 * Подводный камень, который здесь закрывается (№1 из разбора): у объектового роутера обычно НЕТ
 * интернета. Android видит, что в этой сети интернета нет, объявляет её non-validated и продолжает
 * гнать трафик приложения через мобильную сеть. Запрос к 192.168.x.x уходит оператору и падает по
 * таймауту — при этом сеть «подключена» и ошибка выглядит необъяснимой.
 *
 * Решение: получить объект [Network] от ConnectivityManager и явно привязать к нему либо весь
 * процесс ([ConnectivityManager.bindProcessToNetwork]), либо конкретные сокеты
 * ([Network.bindSocket], [Network.openConnection]). Здесь поддерживаются оба варианта:
 *  - [bindProcess] — для HTTP-клиента на HttpURLConnection (просто и надёжно);
 *  - [socketFactory] / [bindSocket] — для UDP-сокетов discovery и mDNS.
 */
class NetworkBinder(private val context: Context) {

    private val connectivityManager: ConnectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val wifiManager: WifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    /** Текущая привязанная сеть. Храним сами: это единственный надёжный источник правды о том,
     *  к какой именно сети мы подключены (см. комментарий в [currentSsid]). */
    @Volatile
    var boundNetwork: Network? = null
        private set

    private var multicastLock: WifiManager.MulticastLock? = null

    private var processBound = false

    /**
     * Привязать весь процесс к сети.
     *
     * Важно: привязка процесса — грубый инструмент, она влияет на ВСЕ сетевые запросы приложения,
     * включая аналитику и синхронизацию. Поэтому её обязательно снимать ([unbind]) при уходе с
     * экрана, иначе приложение «залипнет» в сети Куба без интернета — это и есть тот самый
     * «залипший» сценарий из критериев приёмки.
     */
    fun bindProcess(network: Network) {
        boundNetwork = network
        processBound = connectivityManager.bindProcessToNetwork(network)
        Log.i(TAG, "bindProcessToNetwork($network) -> $processBound")
    }

    fun unbind() {
        if (processBound) {
            connectivityManager.bindProcessToNetwork(null)
            processBound = false
            Log.i(TAG, "bindProcessToNetwork(null)")
        }
        boundNetwork = null
    }

    /** Привязать конкретный сокет (для UDP-broadcast и mDNS). */
    fun bindSocket(socket: Socket, network: Network? = boundNetwork): Boolean {
        val target = network ?: return false
        return try {
            target.bindSocket(socket)
            true
        } catch (e: Exception) {
            Log.w(TAG, "bindSocket failed", e)
            false
        }
    }

    /**
     * Взять MulticastLock на время поиска Куба.
     *
     * Подводный камень №3: чтобы экономить батарею, Wi-Fi чип игнорирует multicast/broadcast
     * пакеты, когда экран погашен или приложение не проявляет активности. Куб «кричит» о себе
     * в сеть, но телефон его не слышит. Lock берётся ровно на время поиска и снимается в [release].
     */
    fun acquireMulticastLock(): Boolean = try {
        if (multicastLock == null) {
            multicastLock = wifiManager.createMulticastLock(MULTICAST_LOCK_TAG).apply {
                setReferenceCounted(true)
            }
        }
        val lock = multicastLock
        if (lock != null && !lock.isHeld) lock.acquire()
        true
    } catch (e: Exception) {
        // Часть устройств/прошивок не отдаёт multicast lock — это не повод падать,
        // discovery всё ещё может сработать через unicast-ответ.
        Log.w(TAG, "MulticastLock not acquired", e)
        false
    }

    fun releaseMulticastLock() {
        val lock = multicastLock ?: return
        try {
            if (lock.isHeld) lock.release()
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock release failed", e)
        }
    }

    /** Снять всё: и привязку процесса, и multicast lock. Вызывается в onCleared()/onStop экрана. */
    fun releaseAll() {
        releaseMulticastLock()
        unbind()
    }

    /**
     * SSID сети, к которой телефон подключён как КЛИЕНТ, либо null.
     *
     * Здесь принципиальный момент, который обычно упускают. `WifiManager.getConnectionInfo()`
     * deprecated с API 31 и, главное, возвращает ОСНОВНОЕ соединение системы. Сеть, поднятая через
     * WifiNetworkSpecifier, является "local-only connection" и может быть поднята как ВТОРАЯ,
     * конкурентная сессия — тогда в getConnectionInfo() её просто не будет, и «умный повторный
     * вход» сломается. Поэтому порядок такой:
     *   1) если у нас есть свой объект Network — спросить SSID именно у него;
     *   2) иначе спросить у системы (это случай, когда телефон подключён к роутеру обычным путём,
     *      например пользователь подключился руками или сеть была известна системе).
     */
    /**
     * SSID Wi-Fi сети, к которой подключён телефон, либо null.
     *
     * Здесь принципиальный момент, который обычно упускают. `WifiManager.getConnectionInfo()`
     * deprecated с API 31 и, главное, возвращает ОСНОВНОЕ соединение системы. Сеть, поднятая через
     * WifiNetworkSpecifier, является "local-only connection" и может быть поднята как ВТОРАЯ,
     * конкурентная сессия — тогда в getConnectionInfo() её просто не будет, и «умный повторный
     * вход» сломается.
     *
     * Второй, менее очевидный случай (проверено на живом устройстве): Wi-Fi сеть БЕЗ интернета
     * получает флаг EXITING, а `activeNetwork` начинает указывать на LTE. Если спрашивать SSID
     * только у активной сети, мы получим null — и «умный повторный вход» не сработает именно
     * там, где он нужнее всего (объектовый роутер без интернета!).
     *
     * Поэтому порядок такой:
     *   1) наша собственная привязанная сеть (самый точный источник);
     *   2) активная сеть, если это Wi-Fi;
     *   3) перебор ВСЕХ сетей в поисках Wi-Fi — закрывает случай EXITING.
     */
    fun currentSsid(): String? {
        boundNetwork?.let { network ->
            ssidOfNetwork(network)?.let { return it }
        }

        ssidOfActiveNetwork()?.let { return it }

        // Случай «Wi-Fi есть, но он не активен» (нет интернета → EXITING, активна мобильная сеть).
        return ssidOfAnyWifiNetwork()
    }

    /**
     * Найти объект Wi-Fi сети среди сетей устройства.
     *
     * Нужен для случая «умный повторный вход»: мы никуда не подключались, поэтому своей
     * привязанной сети ([boundNetwork]) нет, но телефон уже находится в сети Куба. Без реального
     * объекта Network невозможно ни привязать сокет для приёма broadcast, ни выполнить HTTP-запрос
     * в эту сеть — маршрут по умолчанию ведёт в LTE, потому что у сети Куба нет интернета.
     */
    fun findWifiNetwork(): Network? {
        boundNetwork?.let { return it }
        connectivityManager.activeNetwork?.let { active ->
            val caps = connectivityManager.getNetworkCapabilities(active)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) return active
        }
        return try {
            connectivityManager.allNetworks.firstOrNull { network ->
                connectivityManager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        } catch (e: Exception) {
            Log.w(TAG, "findWifiNetwork failed", e)
            null
        }
    }

    /** Перебор всех сетей устройства в поисках Wi-Fi. */
    private fun ssidOfAnyWifiNetwork(): String? {
        return try {
            val networks = connectivityManager.allNetworks
            var found: String? = null
            for (network in networks) {
                val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    caps.transportInfo as? WifiInfo
                } else {
                    @Suppress("DEPRECATION")
                    wifiManager.connectionInfo
                }
                val ssid = sanitizeSsid(info?.ssid)
                if (ssid != null) {
                    found = ssid
                    break
                }
            }
            if (found != null) {
                found
            } else {
                // Последний рубеж: прямой запрос у WifiManager.
                //
                // Нужен потому, что NetworkCapabilities.transportInfo для сторонних приложений
                // может не содержать WifiInfo (зависит от вендора и версии), а getConnectionInfo()
                // отдаёт SSID при выданном ACCESS_FINE_LOCATION. Проверено на Samsung Android 12:
                // транспорт WIFI в списке сетей есть, а transportInfo приходит без WifiInfo —
                // без этого fallback «умный повторный вход» молча не работал.
                @Suppress("DEPRECATION")
                val fromWifiManager = sanitizeSsid(wifiManager.connectionInfo?.ssid)
                if (fromWifiManager == null) {
                    Log.i(TAG, "currentSsid: Wi-Fi сеть не найдена среди ${networks.size} сетей устройства")
                }
                fromWifiManager
            }
        } catch (e: Exception) {
            Log.w(TAG, "ssidOfAnyWifiNetwork failed", e)
            null
        }
    }

    private fun ssidOfNetwork(network: Network): String? = try {
        val caps = connectivityManager.getNetworkCapabilities(network)
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            caps?.transportInfo as? WifiInfo
        } else {
            @Suppress("DEPRECATION")
            wifiManager.connectionInfo
        }
        sanitizeSsid(info?.ssid)
    } catch (e: Exception) {
        Log.w(TAG, "ssidOfNetwork failed", e)
        null
    }

    fun ssidOfActiveNetwork(): String? = try {
        val active = connectivityManager.activeNetwork
        if (active == null) {
            null
        } else {
            val caps = connectivityManager.getNetworkCapabilities(active)
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                null
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                sanitizeSsid((caps.transportInfo as? WifiInfo)?.ssid)
            } else {
                @Suppress("DEPRECATION")
                sanitizeSsid(wifiManager.connectionInfo?.ssid)
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "ssidOfActiveNetwork failed", e)
        null
    }

    /**
     * SSID приходит в кавычках (`"CUBE-1234"`), а при отсутствии разрешения — как
     * `<unknown ssid>`. Оба случая надо отсечь, иначе они попадут в сравнение с серийником
     * и дадут ложное «сеть не та».
     */
    private fun sanitizeSsid(raw: String?): String? {
        if (raw == null) return null
        val cleaned = raw.removeSurrounding("\"").trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.equals("<unknown ssid>", ignoreCase = true)) return null
        return cleaned
    }

    /** Свой IPv4-адрес и маска в текущей сети — нужен для fallback-сканирования подсети. */
    fun currentLinkProperties(network: Network? = boundNetwork): LinkProperties? {
        val target = network ?: connectivityManager.activeNetwork ?: return null
        return connectivityManager.getLinkProperties(target)
    }

    fun currentIpv4(): Inet4Address? =
        currentLinkProperties()?.linkAddresses
            ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            ?.address as? Inet4Address

    /**
     * Дождаться, пока система отдаст [Network], удовлетворяющую запросу.
     *
     * Возвращает Flow, а не suspend-функцию, потому что нам нужны ВСЕ переходы: onAvailable,
     * onLost, onUnavailable. Без обработки onUnavailable экран «залипнет» в состоянии
     * «Подключаюсь…» навсегда — прямой выстрел в критерий «нет зависаний и залипших состояний».
     */
    fun requestNetwork(request: NetworkRequest): Flow<NetworkEvent> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(NetworkEvent.Available(network))
            }

            override fun onLost(network: Network) {
                trySend(NetworkEvent.Lost(network))
            }

            override fun onUnavailable() {
                trySend(NetworkEvent.Unavailable)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(NetworkEvent.CapabilitiesChanged(network, caps))
            }
        }
        // Регистрация может не состояться (нет разрешения CHANGE_NETWORK_STATE, кривой запрос).
        // Тогда снимать коллбэк нельзя: система ответит "NetworkCallback was not registered" —
        // и это выглядело бы как ошибка очистки, хотя на самом деле ошибка в подключении.
        // Поэтому запоминаем, зарегистрировались ли мы на самом деле.
        var registered = false
        try {
            connectivityManager.requestNetwork(request, callback)
            registered = true
        } catch (e: Exception) {
            // SecurityException, если не выданы разрешения; IllegalArgumentException при кривом
            // запросе. Отдаём наверх как событие, чтобы экран показал причину, а не упал.
            Log.w(TAG, "requestNetwork failed", e)
            trySend(NetworkEvent.Failed(e))
            close()
        }
        awaitClose {
            if (!registered) return@awaitClose
            try {
                connectivityManager.unregisterNetworkCallback(callback)
            } catch (e: Exception) {
                // Сюда попадаем, если система уже сняла коллбэк сама. Это не ошибка сценария,
                // поэтому DEBUG, а не WARN: иначе лог выглядит тревожнее, чем есть.
                Log.d(TAG, "unregisterNetworkCallback: already unregistered")
            }
        }
    }

    /**
     * Ждать линк после onAvailable.
     *
     * `onAvailable` говорит «сеть есть», но IP-адрес может быть ещё не назначен, а
     * `LinkProperties` — пуст. Если сразу стартовать discovery, пакеты уйдут «в никуда» и мы
     * получим ложное «Куб не отвечает». Поэтому ждём именно непустой IPv4.
     */
    suspend fun awaitIpv4(network: Network, timeoutMillis: Long = 10_000): Inet4Address? =
        suspendCancellableCoroutine { cont ->
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                    val ip = lp.linkAddresses
                        .firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
                        ?.address as? Inet4Address
                    if (ip != null && cont.isActive) {
                        try {
                            connectivityManager.unregisterNetworkCallback(this)
                        } catch (_: Exception) {
                        }
                        cont.resume(ip)
                    }
                }
            }
            try {
                connectivityManager.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .build(),
                    callback,
                )
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                try {
                    connectivityManager.unregisterNetworkCallback(callback)
                } catch (_: Exception) {
                }
            }
            // Проверяем, не назначен ли адрес уже — иначе при мгновенном подключении
            // коллбэк может не прийти вовсе.
            currentLinkProperties(network)?.linkAddresses
                ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
                ?.address?.let { ip ->
                    if (cont.isActive) {
                        try {
                            connectivityManager.unregisterNetworkCallback(callback)
                        } catch (_: Exception) {
                        }
                        cont.resume(ip as Inet4Address)
                    }
                }
        }

    sealed interface NetworkEvent {
        data class Available(val network: Network) : NetworkEvent
        data class Lost(val network: Network) : NetworkEvent
        data class CapabilitiesChanged(val network: Network, val caps: NetworkCapabilities) :
            NetworkEvent

        data object Unavailable : NetworkEvent
        data class Failed(val cause: Throwable) : NetworkEvent
    }

    private companion object {
        const val TAG = "NetworkBinder"
        const val MULTICAST_LOCK_TAG = "cube:discovery"
    }
}
