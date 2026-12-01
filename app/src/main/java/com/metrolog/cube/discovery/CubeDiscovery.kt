package com.metrolog.cube.discovery

import com.metrolog.cube.core.model.DiscoveredCube
import kotlinx.coroutines.flow.Flow

/**
 * Механизм обнаружения Куба в локальной сети.
 *
 * Это ГЛАВНАЯ абстракция решения. Задание говорит «Куб умеет сообщать о себе, детали в API Куба»,
 * но самой спецификации протокола нет. Поэтому весь непредсказуемый слой спрятан за этим
 * интерфейсом, и подмена mDNS на UDP-broadcast (или на что-то третье) — это замена одной
 * реализации, а не переписывание экрана.
 *
 * Реализации:
 *  - [NsdCubeDiscovery] — mDNS/DNS-SD через NsdManager (стандартный путь);
 *  - [UdpBroadcastCubeDiscovery] — приём широковещательных UDP-анонсов;
 *  - [FakeCubeDiscovery] — стенд разработчика (эмулятор Куба — tools/fake_cube.py);
 *  - [CompositeCubeDiscovery] — объединяет несколько механизмов и убирает дубликаты.
 */
interface CubeDiscovery {

    /**
     * Поток найденных Кубов.
     *
     * Именно Flow, а не suspend-функция «найди всех»: задание требует автопоиск без кнопки
     * «Искать», то есть список обязан обновляться сам, пока экран открыт, и Кубы могут
     * появляться и исчезать.
     */
    fun discover(): Flow<List<DiscoveredCube>>

    /** Человекочитаемое имя механизма — попадает в UI и в сообщения об ошибках. */
    val name: String
}
