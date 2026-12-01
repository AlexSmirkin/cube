package com.metrolog.cube.discovery

import com.metrolog.cube.core.model.DiscoveredCube
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * Объединение нескольких механизмов обнаружения в один поток.
 *
 * Зачем: неизвестно, каким именно способом Куб публикует себя (mDNS или UDP-broadcast). Вместо
 * угадывания запускаем оба и объединяем результаты — Куб найдётся любым из них.
 *
 * Дедупликация по адресу+порту: один и тот же Куб может быть найден обоими механизмами, и в списке
 * он должен появиться ОДИН раз (иначе метролог видит «два Куба» там, где он один).
 *
 * Записи с истечением срока: если Куб перестал анонсироваться, он должен исчезнуть из списка,
 * а не висеть там вечно «найденным».
 */
class CompositeCubeDiscovery(
    private val sources: List<CubeDiscovery>,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
) : CubeDiscovery {

    override val name: String = sources.joinToString(" + ") { it.name }

    override fun discover(): Flow<List<DiscoveredCube>> {
        if (sources.isEmpty()) return kotlinx.coroutines.flow.flowOf(emptyList())
        // Каждый источник уже отдаёт список; combine дожидается первого элемента от каждого
        // и дальше пересобирает результат при любом обновлении.
        val flows: List<Flow<List<DiscoveredCube>>> = sources.map { source -> source.discover() }
        return combine(flows) { snapshots: Array<List<DiscoveredCube>> ->
            merge(snapshots.toList())
        }
    }

    private fun merge(snapshots: List<List<DiscoveredCube>>): List<DiscoveredCube> {
        val now = System.currentTimeMillis()
        val byKey = LinkedHashMap<String, DiscoveredCube>()
        snapshots.flatten().forEach { cube ->
            if (now - cube.discoveredAtMillis > ttlMillis) return@forEach
            val key = cube.endpoint.toString()
            val existing = byKey[key]
            // Если запись уже есть, сохраняем более информативную: с известным серийником.
            byKey[key] = when {
                existing == null -> cube
                existing.advertisedSerial == null && cube.advertisedSerial != null -> cube
                else -> existing
            }
        }
        return byKey.values.sortedWith(compareBy({ it.advertisedSerial ?: "\uFFFF" }, { it.endpoint.host }))
    }

    companion object {
        /**
         * 8 секунд: Куб анонсируется раз в 1–3 секунды, поэтому три пропущенных анонса — уже
         * повод убрать его из списка (например, устройство выключили).
         */
        const val DEFAULT_TTL_MILLIS = 8_000L
    }
}
