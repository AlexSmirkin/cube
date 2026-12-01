package com.metrolog.cube.network

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address

/**
 * Подключение к Wi-Fi на Android 9 и ниже (`WifiManager.addNetwork` + `enableNetwork`).
 *
 * Задание требует поддержки разных версий ОС, поэтому ветка существует. На современных устройствах
 * она не исполняется: с API 29 эти методы помечены deprecated и без системных привилегий не
 * работают — их место занимает [WifiConnector.connectToSsid] через WifiNetworkSpecifier.
 *
 * Класс выделен отдельно, чтобы устаревший API не «протекал» в основной код: всё, что связано с
 * WifiConfiguration, заперто здесь и помечено @Suppress("DEPRECATION") в одном месте.
 */
@Suppress("DEPRECATION")
internal object LegacyWifiConnector {

    private const val TAG = "LegacyWifiConnector"

    suspend fun connect(
        context: Context,
        binder: NetworkBinder,
        ssid: String,
        passphrase: String?,
        timeoutMillis: Long,
    ): WifiConnector.ConnectOutcome = withContext(Dispatchers.IO) {
        val wifiManager = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return@withContext WifiConnector.ConnectOutcome.Failed(
                IllegalStateException("WifiManager недоступен"),
            )

        val configuration = WifiConfiguration().apply {
            SSID = "\"$ssid\""
            if (passphrase.isNullOrEmpty()) {
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
            } else {
                preSharedKey = "\"$passphrase\""
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
            }
        }

        val networkId = try {
            wifiManager.addNetwork(configuration)
        } catch (e: SecurityException) {
            Log.w(TAG, "addNetwork denied", e)
            -1
        }
        if (networkId < 0) {
            return@withContext WifiConnector.ConnectOutcome.Unavailable
        }

        // Отключаем всё остальное и включаем нужную сеть: цель — остаться именно в сети Куба.
        try {
            wifiManager.configuredNetworks?.forEach { existing ->
                if (existing.networkId != networkId) {
                    wifiManager.disableNetwork(existing.networkId)
                }
            }
            if (!wifiManager.enableNetwork(networkId, true)) {
                return@withContext WifiConnector.ConnectOutcome.Unavailable
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "enableNetwork denied", e)
            return@withContext WifiConnector.ConnectOutcome.Unavailable
        }

        // Ждём назначения IPv4. Именно непустой адрес — признак готовности сети,
        // а не сам факт «подключено».
        val ip = withTimeoutOrNull(timeoutMillis) {
            var address: String? = null
            while (address == null) {
                address = binder.currentIpv4()?.hostAddress
                if (address == null) delay(POLL_INTERVAL_MILLIS)
            }
            address
        }

        if (ip.isNullOrEmpty()) {
            return@withContext WifiConnector.ConnectOutcome.Timeout
        }

        Log.i(TAG, "legacy connect ok, ip=$ip")
        // На этом уровне (API < 29) система не выдаёт объект Network для привязки процесса:
        // запросы идут по системному маршруту, который после enableNetwork и есть Wi-Fi Куба.
        // Поэтому сообщаем вызывающему, что IP есть, а объекта Network нет.
        WifiConnector.ConnectOutcome.ConnectedLegacy(ip)
    }

    private const val POLL_INTERVAL_MILLIS = 400L
}
