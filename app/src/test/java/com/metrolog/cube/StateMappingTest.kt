package com.metrolog.cube

import com.metrolog.cube.core.model.CubeInfo
import com.metrolog.cube.core.model.CubeProfile
import com.metrolog.cube.core.model.CubeEndpoint
import com.metrolog.cube.core.model.DiscoveredCube
import com.metrolog.cube.core.model.DiscoverySource
import com.metrolog.cube.ui.mode3.CubeListItemState
import com.metrolog.cube.ui.mode3.StateMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Тесты логики подсветки состояний списка и разбора дат поверки.
 *
 * Это ответ на вопрос «как проверяешь решение»: самая рискованная часть — не UI и не сеть, а
 * правила «какой пункт каким цветом». Ошибка здесь означает, что метролог уедет с объекта,
 * не заметив просроченную поверку, или откажется поверять исправный Куб.
 */
class StateMappingTest {

    private val today = LocalDate.of(2026, 5, 15)

    private val cube849201 = CubeProfile(
        serialNumber = "CUBE-849201",
        displayName = "Куб №849201",
        nextCalibrationDate = "2026-11-01",
    )
    private val cube771530 = CubeProfile(
        serialNumber = "CUBE-771530",
        displayName = "Куб №771530",
        nextCalibrationDate = "2025-03-12",
    )

    @Test
    fun `куб из списка без видимой сети - NotFound`() {
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201),
            visibleSsids = emptyList(),
            discovered = emptyList(),
        )
        assertEquals(1, items.size)
        assertEquals(CubeListItemState.NotFound, items[0].state)
    }

    @Test
    fun `сеть видна но данные не читали - NetworkVisible`() {
        // Ключевое требование задания: «сеть видна, но данные ещё не читали».
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201),
            visibleSsids = listOf("CUBE-849201"),
            discovered = emptyList(),
        )
        assertEquals(CubeListItemState.NetworkVisible, items[0].state)
        assertTrue(items[0].subtitle.contains("данные ещё не читали"))
    }

    @Test
    fun `ssid в кавычках всё равно совпадает с серийником`() {
        // Android отдаёт SSID как "\"CUBE-849201\"" — наивное сравнение сломало бы весь сценарий.
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201),
            visibleSsids = listOf("\"CUBE-849201\""),
            discovered = emptyList(),
        )
        assertEquals(CubeListItemState.NetworkVisible, items[0].state)
    }

    @Test
    fun `регистр ssid не важен`() {
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201),
            visibleSsids = listOf("cube-849201"),
            discovered = emptyList(),
        )
        assertEquals(CubeListItemState.NetworkVisible, items[0].state)
    }

    @Test
    fun `куб отозвался но ещё не проверен - Verifying`() {
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201),
            visibleSsids = listOf("CUBE-849201"),
            discovered = listOf(announce("CUBE-849201", "192.168.1.115", 8080)),
        )
        assertTrue(items[0].state is CubeListItemState.Verifying)
    }

    @Test
    fun `проверенный куб с актуальной поверкой - ConnectedValid`() {
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201),
            visibleSsids = listOf("CUBE-849201"),
            discovered = listOf(announce("CUBE-849201", "192.168.1.115", 8080)),
            probeResults = mapOf(
                "192.168.1.115:8080" to com.metrolog.cube.connection.ConnectionResult.Success(
                    info = CubeInfo("CUBE-849201", "2.4.1", "2025-11-01", "2026-11-01"),
                    endpoint = CubeEndpoint("192.168.1.115", 8080),
                ),
            ),
            today = today,
        )
        val state = items[0].state
        assertTrue("ожидалось ConnectedValid, получено $state", state is CubeListItemState.ConnectedValid)
    }

    @Test
    fun `просроченная поверка - CalibrationExpired`() {
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube771530),
            visibleSsids = listOf("CUBE-771530"),
            discovered = listOf(announce("CUBE-771530", "192.168.1.77", 8080)),
            probeResults = mapOf(
                "192.168.1.77:8080" to com.metrolog.cube.connection.ConnectionResult.Success(
                    info = CubeInfo("CUBE-771530", "2.1.0", "2024-03-12", "2025-03-12"),
                    endpoint = CubeEndpoint("192.168.1.77", 8080),
                ),
            ),
            today = today,
        )
        val state = items[0].state
        assertTrue("ожидалось CalibrationExpired, получено $state", state is CubeListItemState.CalibrationExpired)
        assertTrue(items[0].subtitle.contains("просрочена"))
    }

    @Test
    fun `чужой куб попадает в список отдельным пунктом`() {
        // Куб отозвался, но его нет в списке метролога — прятать нельзя.
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201),
            visibleSsids = emptyList(),
            discovered = listOf(announce("ALIEN-999", "192.168.1.200", 8080)),
        )
        val alien = items.firstOrNull { !it.isKnown }
        assertTrue("чужой Куб должен быть в списке", alien != null)
        assertTrue(alien!!.state is CubeListItemState.AlienCube)
    }

    @Test
    fun `несколько кубов метролога одновременно`() {
        // Требование: «Кубы могут отвечать одновременно — экран должен показывать несколько».
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201, cube771530),
            visibleSsids = listOf("CUBE-849201", "CUBE-771530"),
            discovered = listOf(
                announce("CUBE-849201", "192.168.1.115", 8080),
                announce("CUBE-771530", "192.168.1.116", 8080),
            ),
        )
        assertEquals(2, items.size)
        assertTrue(items.all { it.state is CubeListItemState.Verifying })
    }

    @Test
    fun `фокус на конкретном кубе поднимает его первым`() {
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201, cube771530),
            visibleSsids = listOf("CUBE-849201", "CUBE-771530"),
            discovered = emptyList(),
            focusedSerial = "CUBE-771530",
        )
        assertEquals("CUBE-771530", items[0].serial)
        assertTrue(items[0].isFocused)
        assertFalse(items[1].isFocused)
    }

    @Test
    fun `фокус работает если серийник пришёл в другом регистре`() {
        val items = StateMapping.buildItems(
            knownCubes = listOf(cube849201),
            visibleSsids = emptyList(),
            discovered = emptyList(),
            focusedSerial = "cube-849201",
        )
        assertTrue(items[0].isFocused)
    }

    // ---- Разбор дат поверки ---------------------------------------------------------------

    @Test
    fun `ISO дата распознаётся`() {
        assertEquals(LocalDate.of(2026, 12, 31), StateMapping.parseDate("2026-12-31"))
    }

    @Test
    fun `дата с точками распознаётся`() {
        assertEquals(LocalDate.of(2026, 12, 31), StateMapping.parseDate("31.12.2026"))
    }

    @Test
    fun `дата со временем отбрасывает время`() {
        assertEquals(LocalDate.of(2026, 12, 31), StateMapping.parseDate("2026-12-31T10:30:00Z"))
    }

    @Test
    fun `неизвестная дата не считается просроченной`() {
        // Осознанный компромисс: ложное «просрочено» хуже отсутствия отметки.
        assertFalse(StateMapping.isCalibrationExpired(null, today))
        assertFalse(StateMapping.isCalibrationExpired("не дата", today))
        assertFalse(StateMapping.isCalibrationExpired("", today))
    }

    @Test
    fun `вчерашняя дата - просрочено`() {
        assertTrue(StateMapping.isCalibrationExpired("2026-05-14", today))
    }

    @Test
    fun `завтрашняя дата - не просрочено`() {
        assertFalse(StateMapping.isCalibrationExpired("2026-05-16", today))
    }

    @Test
    fun `сегодняшняя дата ещё действительна`() {
        assertFalse(StateMapping.isCalibrationExpired("2026-05-15", today))
    }

    private fun announce(serial: String, host: String, port: Int) = DiscoveredCube(
        endpoint = CubeEndpoint(host, port),
        advertisedSerial = serial,
        serviceName = null,
        source = DiscoverySource.UDP_BROADCAST,
        discoveredAtMillis = System.currentTimeMillis(),
    )
}
