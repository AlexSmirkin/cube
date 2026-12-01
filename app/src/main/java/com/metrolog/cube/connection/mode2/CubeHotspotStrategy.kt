package com.metrolog.cube.connection.mode2

import com.metrolog.cube.connection.ConnectionCapabilities
import com.metrolog.cube.connection.ConnectionMode
import com.metrolog.cube.connection.ConnectionResult
import com.metrolog.cube.connection.CubeCandidate
import com.metrolog.cube.connection.CubeConnectionStrategy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * СПОСОБ 2: сеть раздаёт сам Куб, телефон подключается к нему напрямую.
 *
 * Здесь Куб — шлюз, поэтому его адрес известен заранее (адрес шлюза сети). Именно это отличие
 * подчёркивает задание, и именно поэтому способ 3 нельзя свести к способу 2: там адрес берётся из
 * свойств сети, а здесь его надо ещё найти.
 *
 * Реализация также оставлена в основном приложении; здесь — контракт и границы.
 */
class CubeHotspotStrategy : CubeConnectionStrategy {

    override val mode: ConnectionMode = ConnectionMode.CUBE_HOTSPOT

    override val capabilities = ConnectionCapabilities(
        requiresWifiJoin = true,
        addressKnownInAdvance = true,
        requiresMulticastLock = false,
        supportsMultipleCubes = false,
    )

    override fun discover(): Flow<List<CubeCandidate>> = flowOf(emptyList())

    override suspend fun connect(
        candidate: CubeCandidate,
        expectedSerial: String?,
    ): ConnectionResult = ConnectionResult.CubeNotFound(
        "Способ 2 реализован в основном приложении и здесь не дублируется",
    )

    override fun release() = Unit
}
