package com.metrolog.cube.network

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Подключение телефона к Wi-Fi роутера, к которому подключён Куб.
 *
 * Здесь закрывается подводный камень №2: начиная с Android 10 приложение не может молча
 * переключить телефон в другую сеть. `requestNetwork()` с [WifiNetworkSpecifier] показывает
 * системный диалог, и если вызвать его в цикле автопоиска — диалог будет спамить и заблокирует
 * экран. Поэтому:
 *
 *  - **сканирование** эфира ([WifiScanner]) диалогов не показывает вообще;
 *  - **подключение** ([connectToSsid]) вызывается только по явному действию пользователя либо
 *    ОДИН раз автоматически, если серийник Куба уже известен из сценария поверки;
 *  - а если пользователь нажал «Отмена» в системном диалоге, мы получаем [ConnectOutcome.Cancelled]
 *    и показываем это как отдельную, понятную ошибку — а не как «адрес не найден».
 *
 * Android 10+ — [WifiNetworkSpecifier]. Android 9 и ниже — устаревший WifiManager.addNetwork().
 * Ветка выбирается по [Build.VERSION.SDK_INT], а не по вкусу: на 29+ старый путь просто не работает.
 */
class WifiConnector(
    private val context: Context,
    private val binder: NetworkBinder,
) {

    private val guard = ConnectGuard()

    /** Уже показывали системный диалог для этого SSID в рамках текущего открытия экрана? */
    fun hasAttempted(ssid: String): Boolean = guard.hasAttempted(ssid)

    fun markAttempted(ssid: String) = guard.markAttempted(ssid)

    fun resetAttempts() = guard.reset()

    /**
     * Подключиться к сети с указанным SSID.
     *
     * @param passphrase пароль сети; null — открытая сеть.
     * @param timeoutMillis сколько ждать ответа системы. Диалог может висеть на экране, пока
     *   пользователь думает, поэтому таймаут здесь — только страховка от вечного ожидания.
     */
    suspend fun connectToSsid(
        ssid: String,
        passphrase: String? = null,
        timeoutMillis: Long = DIALOG_TIMEOUT_MILLIS,
    ): ConnectOutcome {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            connectWithSpecifier(ssid, passphrase, timeoutMillis)
        } else {
            connectLegacy(ssid, passphrase, timeoutMillis)
        }
    }

    private suspend fun connectWithSpecifier(
        ssid: String,
        passphrase: String?,
        timeoutMillis: Long,
    ): ConnectOutcome {
        val builder = WifiNetworkSpecifier.Builder().setSsid(ssid)
        if (!passphrase.isNullOrEmpty()) {
            // Здесь возможны варианты WPA2/WPA3; для тестового задания берём WPA2 как наиболее
            // распространённый. Если протокол неизвестен — нужно перебирать варианты,
            // см. README («Пароль роутера»).
            builder.setWpa2Passphrase(passphrase)
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(builder.build())
            .build()

        val result = withTimeoutOrNull(timeoutMillis) {
            binder.requestNetwork(request)
                .map { event ->
                    when (event) {
                        is NetworkBinder.NetworkEvent.Available -> {
                            binder.bindProcess(event.network)
                            // Ждём назначения IPv4: без адреса discovery бессмысленен.
                            val ip = binder.awaitIpv4(event.network, IP_TIMEOUT_MILLIS)
                            if (ip == null) {
                                ConnectOutcome.NoIpAddress(event.network)
                            } else {
                                ConnectOutcome.Connected(event.network, ip.hostAddress ?: "")
                            }
                        }

                        is NetworkBinder.NetworkEvent.Unavailable ->
                            // Так система сообщает в том числе об отмене пользователем
                            // системного диалога. Отличить «отменил» от «сеть не найдена»
                        // на этом API нельзя — говорим об этом в тексте ошибки.
                            ConnectOutcome.Cancelled

                        is NetworkBinder.NetworkEvent.Lost -> ConnectOutcome.Lost

                        is NetworkBinder.NetworkEvent.Failed ->
                            ConnectOutcome.Failed(event.cause)

                        is NetworkBinder.NetworkEvent.CapabilitiesChanged -> null
                    }
                }
                .first { it != null }
        }
        return result ?: ConnectOutcome.Timeout
    }

    /**
     * Android 9 и ниже: `WifiManager.addNetwork()` + `enableNetwork()`.
     *
     * Оставлено ради требования «поддержка разных версий ОС». На современных устройствах эта ветка
     * не исполняется: с API 29 методы помечены deprecated и не работают без системных привилегий.
     */
    private suspend fun connectLegacy(
        ssid: String,
        passphrase: String?,
        timeoutMillis: Long,
    ): ConnectOutcome {
        return LegacyWifiConnector.connect(context, binder, ssid, passphrase, timeoutMillis)
    }

    sealed interface ConnectOutcome {
        data class Connected(val network: android.net.Network, val localIp: String) :
            ConnectOutcome

        /**
         * Подключение на Android 9 и ниже: система не выдаёт объект Network для привязки,
         * но адрес получен. Запросы идут по системному маршруту (это и есть Wi-Fi Куба).
         */
        data class ConnectedLegacy(val localIp: String) : ConnectOutcome

        /** Пользователь закрыл системный диалог (или система отклонила запрос). */
        data object Cancelled : ConnectOutcome

        /** Сеть пропала сразу после подключения. */
        data object Lost : ConnectOutcome

        /** Система сразу отклонила запрос (сети нет в зоне / запрос невозможен). */
        data object Unavailable : ConnectOutcome

        /** Диалог/system callback не ответили за отведённое время. */
        data object Timeout : ConnectOutcome

        /** Подключились, но IP не назначен (редкий, но реальный случай кривого DHCP). */
        data class NoIpAddress(val network: android.net.Network) : ConnectOutcome

        data class Failed(val cause: Throwable) : ConnectOutcome
    }

    /**
     * Защита от повторного показа системного диалога.
     *
     * Требование «нет лишних системных диалогов» выполняется именно здесь: экран в режиме
     * автопоиска может много раз увидеть сеть нужного Куба, но диалог должен появиться один раз.
     */
    private class ConnectGuard {
        private val attempted = mutableSetOf<String>()
        private val lock = Any()

        fun hasAttempted(ssid: String): Boolean = synchronized(lock) {
            attempted.contains(normalize(ssid))
        }

        fun markAttempted(ssid: String) = synchronized(lock) {
            attempted.add(normalize(ssid))
        }

        fun reset() = synchronized(lock) { attempted.clear() }

        private fun normalize(ssid: String) = ssid.trim().uppercase()
    }

    private companion object {
        const val TAG = "WifiConnector"

        /** Сколько ждём системный диалог. Пользователь может думать долго, но не бесконечно. */
        const val DIALOG_TIMEOUT_MILLIS = 60_000L

        const val IP_TIMEOUT_MILLIS = 10_000L
    }
}
