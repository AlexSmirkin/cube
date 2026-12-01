package com.metrolog.cube.discovery

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import com.metrolog.cube.core.model.CubeEndpoint
import com.metrolog.cube.core.model.DiscoveredCube
import com.metrolog.cube.core.model.DiscoverySource
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Обнаружение Куба через mDNS/DNS-SD (NsdManager).
 *
 * Тонкости, из-за которых наивная реализация не работает:
 *
 * 1. **Разрешение сервиса обязательно.** `discoverServices` даёт только имя сервиса; адрес и порт
 *    приходят после `resolveService`. Причём на Android 12+ появился
 *    `registerServiceInfoCallback`, а `resolveService` deprecated с API 34 — поэтому ветка по
 *    версии ОС, а не один вызов.
 *
 * 2. **NsdManager не любит повторную регистрацию одного listener'а.** Повторный вызов
 *    `discoverServices` с тем же listener бросает IllegalArgumentException; отсюда отдельный
 *    listener на каждый запуск и аккуратная отмена в `awaitClose`.
 *
 * 3. **Multicast.** Без MulticastLock (см. NetworkBinder) часть устройств не слышит mDNS вообще.
 *
 * 4. **Имя сервиса не равно серийнику.** В TXT-записях может лежать серийник — читаем их, но не
 *    считаем истиной: настоящая сверка идёт по HTTP-ответу Куба (серийник в ответе API).
 */
class NsdCubeDiscovery(
    private val context: Context,
    private val binder: com.metrolog.cube.network.NetworkBinder,
    private val serviceTypes: List<String> = DEFAULT_SERVICE_TYPES,
) : CubeDiscovery {

    override val name: String = "mDNS (NsdManager)"

    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager

    override fun discover(): Flow<List<DiscoveredCube>> = callbackFlow {
        val manager = nsdManager
        if (manager == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }

        // Копилка найденного: NsdManager отдаёт события по одному, а экрану нужен список.
        val found = ConcurrentHashMap<String, DiscoveredCube>()
        val listeners = mutableListOf<NsdManager.DiscoveryListener>()

        fun publish() {
            trySend(found.values.sortedBy { it.endpoint.host })
        }

        /**
         * Разрешение сервиса в адрес/порт. На Android 12+ (API 31+) доступен
         * registerServiceInfoCallback, который не блокирует и не имеет проблемы
         * «одновременно можно разрешать только один сервис».
         */
        fun onResolved(info: NsdServiceInfo) {
            val host = info.host?.hostAddress ?: return
            val port = info.port
            if (port <= 0) return
            val serial = info.attributes?.get("serial")
                ?.toString(Charsets.UTF_8)
                ?: info.attributes?.get("sn")?.toString(Charsets.UTF_8)
            found[info.serviceName] = DiscoveredCube(
                endpoint = CubeEndpoint(host, port),
                advertisedSerial = serial,
                serviceName = info.serviceName,
                source = DiscoverySource.NSD,
                discoveredAtMillis = System.currentTimeMillis(),
            )
            publish()
        }

        fun resolve(service: NsdServiceInfo) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    manager.registerServiceInfoCallback(
                        service,
                        context.mainExecutor,
                        object : NsdManager.ServiceInfoCallback {
                            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                                Log.w(TAG, "serviceInfoCallback registration failed: $errorCode")
                            }

                            override fun onServiceUpdated(info: NsdServiceInfo) {
                                onResolved(info)
                            }

                            override fun onServiceLost() {
                                found.remove(service.serviceName)
                                publish()
                            }

                            override fun onServiceInfoCallbackUnregistered() = Unit
                        },
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "registerServiceInfoCallback failed, falling back", e)
                    resolveLegacy(manager, service) { onResolved(it) }
                }
            } else {
                resolveLegacy(manager, service) { onResolved(it) }
            }
        }

        fun startFor(serviceType: String) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {
                    Log.i(TAG, "discovery started: $regType")
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    Log.i(TAG, "service found: ${service.serviceName} (${service.serviceType})")
                    resolve(service)
                }

                override fun onServiceLost(service: NsdServiceInfo) {
                    found.remove(service.serviceName)
                    publish()
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    Log.i(TAG, "discovery stopped: $serviceType")
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    // Типичные коды: отсутствие разрешений или уже запущенное обнаружение.
                    Log.w(TAG, "startDiscovery failed ($serviceType): $errorCode")
                    trySend(emptyList())
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "stopDiscovery failed ($serviceType): $errorCode")
                }
            }
            listeners += listener
            try {
                manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (e: Exception) {
                Log.w(TAG, "discoverServices failed for $serviceType", e)
            }
        }

        serviceTypes.forEach(::startFor)
        trySend(emptyList())

        awaitClose {
            listeners.forEach { listener ->
                try {
                    manager.stopServiceDiscovery(listener)
                } catch (e: Exception) {
                    Log.w(TAG, "stopServiceDiscovery failed", e)
                }
            }
            listeners.clear()
        }
    }

    private fun resolveLegacy(
        manager: NsdManager,
        service: NsdServiceInfo,
        onResolved: (NsdServiceInfo) -> Unit,
    ) {
        @Suppress("DEPRECATION")
        try {
            manager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "resolve failed for ${serviceInfo.serviceName}: $errorCode")
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    onResolved(serviceInfo)
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "resolveService failed", e)
        }
    }

    companion object {
        private const val TAG = "NsdCubeDiscovery"

        /**
         * Типы сервисов, которые стоит слушать.
         *
         * `_http._tcp` — самый вероятный вариант (Куб отдаёт HTTP API). Остальные добавлены,
         * потому что точный тип сервиса в задании не указан; лишние discovery-запуски стоят
         * немного, а вот пропущенный тип = «Куб не найден». В README это отмечено как допущение,
         * которое при интеграции сужается до одного типа.
         */
        val DEFAULT_SERVICE_TYPES = listOf("_http._tcp", "_cube._tcp", "_kub._tcp")
    }
}

/** Небольшая утилита: дождаться первой привязки к Wi-Fi, если она нужна вызывающему коду. */
internal suspend fun ConnectivityManager.awaitWifiNetwork(): Network? =
    suspendCancellableCoroutine { cont ->
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                unregister()
                if (cont.isActive) cont.resume(network)
            }

            private fun unregister() {
                try {
                    unregisterNetworkCallback(this)
                } catch (_: Exception) {
                }
            }
        }
        try {
            registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(null)
            return@suspendCancellableCoroutine
        }
        cont.invokeOnCancellation {
            try {
                unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
        }
    }
