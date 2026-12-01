package com.metrolog.cube.discovery

import android.util.Log
import com.metrolog.cube.core.model.CubeEndpoint
import com.metrolog.cube.core.model.DiscoveredCube
import com.metrolog.cube.core.model.DiscoverySource
import com.metrolog.cube.network.NetworkBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Обнаружение Куба по широковещательным UDP-анонсам.
 *
 * Это второй по вероятности механизм после mDNS: устройство раз в 1–3 секунды шлёт пакет на
 * широковещательный адрес с указанием своего IP, порта HTTP и (часто) серийного номера.
 *
 * Почему это отдельная реализация, а не «запасной вариант внутри mDNS»:
 *  - mDNS может быть вырезан роутером (IGMP snooping) — тогда остаётся только broadcast;
 *  - наоборот, broadcast часто режется изоляцией клиентов (AP isolation), которая не мешает mDNS.
 *    То есть механизмы независимы, и попытка «угадать один» — риск не найти Куб вообще.
 *
 * Технические тонкости:
 *  - сокет привязывается к сети Куба через [NetworkBinder.bindSocket]: без этого на Android
 *    broadcast-пакеты с Wi-Fi не доходят до приложения, если маршрут по умолчанию ведёт в LTE;
 *  - `SO_REUSEADDR` обязателен, иначе второй запуск поиска падает с BindException;
 *  - `soTimeout` нужен, чтобы цикл приёма мог проверять отмену корутины;
 *  - адрес отправителя берём из самого пакета: некоторые Кубы пишут в полезной нагрузке не свой
 *    IP, а что-то другое (или не пишут вовсе).
 */
class UdpBroadcastCubeDiscovery(
    private val binder: NetworkBinder,
    private val port: Int = DEFAULT_PORT,
) : CubeDiscovery {

    override val name: String = "UDP-broadcast"

    override fun discover(): Flow<List<DiscoveredCube>> = callbackFlow {
        val found = LinkedHashMap<String, DiscoveredCube>()

        val job = launch(Dispatchers.IO) {
            var socket: DatagramSocket? = null
            // Читаем параметр в локальную переменную ДО apply-блока: внутри apply имя `port`
            // разрешается к свойству получателя (DatagramSocket), а не к параметру конструктора,
            // из-за чего в bind() уходило -1 и сокет падал с "port out of range:-1".
            val listenPort = this@UdpBroadcastCubeDiscovery.port
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = SOCKET_TIMEOUT_MILLIS
                    bind(java.net.InetSocketAddress(listenPort))
                }
                Log.i(TAG, "UDP-сокет открыт: localPort=${socket.localPort} " +
                    "broadcast=${socket.broadcast}")
                // Привязываем сокет к сети Куба, иначе пакеты могут уходить/приходить не туда.
                //
                // Случай «умный повторный вход»: boundNetwork пуст (мы никуда не подключались,
                // телефон уже был в сети). Тогда пакеты broadcast не доходят, если сокет не
                // привязан к Wi-Fi: маршрут по умолчанию ведёт в LTE (у сети Куба нет интернета,
                // система помечает её EXITING). Поэтому, если своей сети нет — ищем Wi-Fi среди
                // сетей устройства и привязываемся к ней.
                val target = binder.boundNetwork ?: binder.findWifiNetwork()
                if (target != null) {
                    try {
                        target.bindSocket(socket)
                        Log.i(TAG, "сокет привязан к сети $target")
                    } catch (e: Exception) {
                        Log.w(TAG, "bindSocket failed; продолжаю по маршруту по умолчанию", e)
                    }
                } else {
                    Log.w(TAG, "Wi-Fi сеть не найдена: broadcast может не дойти")
                }

                val buffer = ByteArray(MAX_PACKET_SIZE)
                Log.i(TAG, "слушаю UDP-анонсы на порту $listenPort " +
                    "(boundNetwork=${binder.boundNetwork})")
                while (isActive) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        // Нормальная ситуация: Куб мог уйти в офлайн. Продолжаем слушать,
                        // но старые записи не считаем вечно живыми — их отсекает TTL в композите.
                        continue
                    } catch (e: Exception) {
                        if (isActive) Log.w(TAG, "receive failed", e)
                        continue
                    }

                    val from = packet.address
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    Log.i(TAG, "UDP-анонс от ${from?.hostAddress}: ${text.take(160)}")
                    val parsed = UdpAnnouncementParser.parse(text)
                    val endpoint = CubeEndpoint(
                        // Адрес отправителя надёжнее того, что написано в полезной нагрузке:
                        // устройство может сообщать не свой IP. Поэтому порядок именно такой.
                        host = from?.hostAddress ?: parsed?.host ?: continue,
                        port = parsed?.port ?: UdpAnnouncementParser.DEFAULT_HTTP_PORT,
                    )
                    val record = DiscoveredCube(
                        endpoint = endpoint,
                        advertisedSerial = parsed?.serial,
                        serviceName = null,
                        source = DiscoverySource.UDP_BROADCAST,
                        discoveredAtMillis = System.currentTimeMillis(),
                    )
                    found[endpoint.toString()] = record
                    trySend(found.values.toList())
                }
            } catch (e: Exception) {
                Log.w(TAG, "UDP discovery stopped", e)
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    try {
                        socket?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        awaitClose { job.cancel() }
    }

    companion object {
        private const val TAG = "UdpCubeDiscovery"

        /**
         * Порт для приёма анонсов. Значение — точка адаптации при интеграции; на стенде
         * tools/fake_cube.py рассылает на этот же порт.
         */
        const val DEFAULT_PORT = 45678

        private const val MAX_PACKET_SIZE = 4096
        private const val SOCKET_TIMEOUT_MILLIS = 2000
    }
}

/**
 * Разбор полезной нагрузки UDP-анонса Куба.
 *
 * Вынесен из [UdpBroadcastCubeDiscovery] в отдельный объект по двум причинам:
 *  - это единственное место, которое придётся править, когда появится спецификация протокола;
 *  - его можно покрыть обычными JVM-тестами, без сокетов и Android-контекста.
 *
 * Парсер намеренно терпимый: формат в задании не задан, поэтому принимаются и JSON с разными
 * именами полей, и «голый» текст с портом. При этом он не выдумывает данные: если серийного
 * номера нет — возвращает null, и вызывающий код обязан сам решить, что с этим делать.
 */
object UdpAnnouncementParser {

    const val DEFAULT_HTTP_PORT = 8080

    /** Результат разбора анонса. */
    data class Announcement(val port: Int, val host: String?, val serial: String?)

    private val PORT_REGEX = Regex("""\b(\d{2,5})\b""")

    fun parse(text: String): Announcement? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("{")) {
            val json = try {
                JSONObject(trimmed)
            } catch (e: Exception) {
                Log.w("UdpAnnouncementParser", "анонс не является валидным JSON: ${trimmed.take(120)}")
                return null
            }
            val port = json.optInt("port", 0).takeIf { it > 0 }
                ?: json.optInt("http_port", 0).takeIf { it > 0 }
                ?: DEFAULT_HTTP_PORT
            val host = firstNonBlank(json, "ip", "host", "address")
            val serial = firstNonBlank(json, "serial", "sn", "serial_number", "serialNumber")
            return Announcement(port, host, serial)
        }

        // Не JSON: пробуем вытащить порт из текста (частый минимализм в прошивках).
        val port = PORT_REGEX.find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return Announcement(port, null, null)
    }

    private fun firstNonBlank(json: JSONObject, vararg keys: String): String? {
        keys.forEach { key ->
            if (json.has(key) && !json.isNull(key)) {
                val value = json.optString(key, "").trim()
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }
}

/** Вспомогательное: адрес широковещательной рассылки в подсети (для send-side, если понадобится). */
internal fun broadcastAddressFor(ip: InetAddress, prefixLength: Int): InetAddress? {
    val addr = ip.address
    if (addr.size != 4) return null
    val mask = if (prefixLength in 1..32) {
        (-1 shl (32 - prefixLength))
    } else {
        return null
    }
    val result = ByteArray(4) { i ->
        (addr[i].toInt() or mask shr (24 - i * 8) and 0xFF).toByte()
    }
    return InetAddress.getByAddress(result)
}
