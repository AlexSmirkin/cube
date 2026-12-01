package com.metrolog.cube

import com.metrolog.cube.network.CubeInfoParser
import com.metrolog.cube.discovery.UdpAnnouncementParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Тесты разбора ответов Куба.
 *
 * Смысл: точный формат неизвестен (в задании «детали в API Куба»), поэтому парсер обязан быть
 * терпимым, но не должен «фантазировать» — если в ответе нет серийного номера, лучше честно
 * вернуть null и показать ошибку, чем подставить пустую строку и выдать неизвестный Куб
 * за проверенный.
 */
class CubeInfoParserTest {

    @Test
    fun `канонический ответ разбирается`() {
        val info = CubeInfoParser.parse(
            """
            {"serial_number":"CUBE-849201","firmware_version":"2.4.1",
             "calibration_date":"2025-11-01","next_calibration_date":"2026-11-01"}
            """.trimIndent(),
        )
        assertNotNull(info)
        assertEquals("CUBE-849201", info!!.serialNumber)
        assertEquals("2.4.1", info.firmwareVersion)
        assertEquals("2026-11-01", info.nextCalibrationDate)
    }

    @Test
    fun `сокращённые имена полей принимаются`() {
        val info = CubeInfoParser.parse("""{"sn":"CUBE-1","fw":"1.0","valid_until":"2027-01-01"}""")
        assertNotNull(info)
        assertEquals("CUBE-1", info!!.serialNumber)
        assertEquals("2027-01-01", info.nextCalibrationDate)
    }

    @Test
    fun `ответ в конверте data разбирается`() {
        val info = CubeInfoParser.parse("""{"data":{"serial_number":"CUBE-2","firmware_version":"3.0"}}""")
        assertNotNull(info)
        assertEquals("CUBE-2", info!!.serialNumber)
    }

    @Test
    fun `ответ без серийного номера не принимается`() {
        // Иначе неизвестное устройство можно принять за проверенный Куб.
        assertNull(CubeInfoParser.parse("""{"firmware_version":"1.0"}"""))
    }

    @Test
    fun `не JSON не принимается`() {
        assertNull(CubeInfoParser.parse("<html>404 Not Found</html>"))
        assertNull(CubeInfoParser.parse(""))
    }

    @Test
    fun `серийный номер сравнивается без учёта регистра и кавычек`() {
        val info = CubeInfoParser.parse("""{"serial_number":"cube-849201"}""")!!
        org.junit.Assert.assertTrue(info.matches("CUBE-849201"))
        org.junit.Assert.assertTrue(info.matches("\"cube-849201\""))
    }
}

/**
 * Тесты разбора UDP-анонса Куба.
 * Формат в задании не задан — проверяем, что парсер выдерживает разумные варианты
 * и не падает на мусоре (упавший парсер = «Куб не найден»).
 *
 * Разбор вынесен в отдельный объект [UdpAnnouncementParser] именно ради этой возможности:
 * он не требует ни сокета, ни Android-контекста.
 */
class UdpAnnouncementParserTest {

    @Test
    fun `полный JSON анонс разбирается`() {
        val parsed = UdpAnnouncementParser.parse(
            """{"device":"CUBE","serial":"CUBE-849201","ip":"192.168.1.115","port":8080}""",
        )
        assertNotNull(parsed)
        assertEquals(8080, parsed!!.port)
        assertEquals("192.168.1.115", parsed.host)
        assertEquals("CUBE-849201", parsed.serial)
    }

    @Test
    fun `анонс без порта использует порт по умолчанию`() {
        val parsed = UdpAnnouncementParser.parse("""{"serial":"CUBE-1"}""")
        assertNotNull(parsed)
        assertEquals(UdpAnnouncementParser.DEFAULT_HTTP_PORT, parsed!!.port)
        assertEquals("CUBE-1", parsed.serial)
    }

    @Test
    fun `сокращённые имена полей принимаются`() {
        val parsed = UdpAnnouncementParser.parse("""{"sn":"CUBE-2","http_port":9090,"address":"10.0.0.5"}""")
        assertNotNull(parsed)
        assertEquals(9090, parsed!!.port)
        assertEquals("10.0.0.5", parsed.host)
        assertEquals("CUBE-2", parsed.serial)
    }

    @Test
    fun `не-JSON анонс с портом разбирается`() {
        val parsed = UdpAnnouncementParser.parse("CUBE 8080")
        assertNotNull(parsed)
        assertEquals(8080, parsed!!.port)
        assertNull(parsed.serial)
    }

    @Test
    fun `пустой и мусорный анонс не роняет парсер`() {
        assertNull(UdpAnnouncementParser.parse(""))
        assertNull(UdpAnnouncementParser.parse("   "))
        assertNull(UdpAnnouncementParser.parse("{"))
        assertNull(UdpAnnouncementParser.parse("нет цифр вообще"))
    }
}
