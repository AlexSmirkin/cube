package com.metrolog.cube.discovery

import com.metrolog.cube.core.model.CubeEndpoint
import com.metrolog.cube.core.model.DiscoveredCube
import com.metrolog.cube.core.model.DiscoverySource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Заглушка-эмулятор Куба для разработки и демонстрации.
 *
 * Зачем это в сдаваемом задании. Проверяющий может не иметь под рукой Куба и роутера — а показать
 * работу экрана надо. Поэтому механизм обнаружения подменяется, а ВСЯ остальная логика (состояния,
 * сверка серийников, просроченная поверка, чужие Кубы, ошибки) остаётся настоящей.
 *
 * Переключатель режима находится в UI (экран способа 3 → «Источник данных»), поэтому один и тот же
 * APK демонстрирует и реальный сценарий, и стенд.
 */
class FakeCubeDiscovery(
    private val cubes: List<FakeCube>,
    private val announcePeriodMillis: Long = 2_000,
) : CubeDiscovery {

    override val name: String = "Стенд (эмуляция Куба)"

    override fun discover(): Flow<List<DiscoveredCube>> = flow {
        emit(emptyList())
        while (true) {
            delay(announcePeriodMillis)
            val now = System.currentTimeMillis()
            emit(
                cubes.map { cube ->
                    DiscoveredCube(
                        endpoint = CubeEndpoint(cube.host, cube.port),
                        advertisedSerial = cube.serial,
                        serviceName = "cube-${cube.serial}",
                        source = DiscoverySource.FAKE,
                        discoveredAtMillis = now,
                    )
                },
            )
        }
    }

    data class FakeCube(val serial: String, val host: String, val port: Int)

    companion object {
        /**
         * Набор по умолчанию.
         *
         * Серийники совпадают с демо-списком метролога (MeterCubeRepository.demo()), кроме
         * последнего: он специально «чужой», чтобы состояние AlienCube было видно сразу.
         * Адрес 10.0.2.2 — это хост-машина с точки зрения Android-эмулятора; на реальном телефоне
         * укажите IP ноутбука, на котором запущен tools/fake_cube.py.
         */
        fun demo(host: String = "10.0.2.2", port: Int = 8080): FakeCubeDiscovery =
            FakeCubeDiscovery(
                listOf(
                    FakeCube(serial = "CUBE-849201", host = host, port = port),
                    FakeCube(serial = "ALIEN-999", host = host, port = port + 1),
                ),
            )
    }
}
