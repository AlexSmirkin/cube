package com.metrolog.cube.connection.mode1

import com.metrolog.cube.connection.ConnectionCapabilities
import com.metrolog.cube.connection.ConnectionMode
import com.metrolog.cube.connection.ConnectionResult
import com.metrolog.cube.connection.CubeCandidate
import com.metrolog.cube.connection.CubeConnectionStrategy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * СПОСОБ 1: телефон раздаёт сеть, Куб подключается к ней.
 *
 * По условию задания этот способ УЖЕ РАБОТАЕТ в основном приложении. Здесь он присутствует как
 * реализация того же контракта — это и есть доказательство, что третий способ добавлен рядом, а не
 * врезан в общую логику: обе стороны подчиняются одному интерфейсу и не знают друг о друге.
 *
 * Настоящая логика (LocalOnlyHotspot + ожидание клиента) намеренно не дублируется: дублирование
 * существующего кода — это как раз то, что «ломает способы 1 и 2».
 */
class PhoneHotspotStrategy : CubeConnectionStrategy {

    override val mode: ConnectionMode = ConnectionMode.PHONE_HOTSPOT

    override val capabilities = ConnectionCapabilities(
        requiresWifiJoin = false,
        addressKnownInAdvance = false,
        requiresMulticastLock = true,
        supportsMultipleCubes = false,
    )

    override fun discover(): Flow<List<CubeCandidate>> = flowOf(emptyList())

    override suspend fun connect(
        candidate: CubeCandidate,
        expectedSerial: String?,
    ): ConnectionResult = ConnectionResult.CubeNotFound(
        "Способ 1 реализован в основном приложении и здесь не дублируется",
    )

    override fun release() = Unit
}
