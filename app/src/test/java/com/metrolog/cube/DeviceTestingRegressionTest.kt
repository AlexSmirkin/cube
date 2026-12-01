package com.metrolog.cube

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Регрессионные проверки, появившиеся после прогона на живом устройстве.
 *
 * Каждая из них закрывает конкретный дефект, который уже случался и который НЕ ловится
 * обычным юнит-тестом (нужен реальный Android), но прекрасно ловится проверкой исходников.
 * Смысл: не дать этим дефектам вернуться при рефакторинге.
 */
class DeviceTestingRegressionTest {

    private val sourceRoot: File = run {
        val candidates = listOf(
            File("src/main/java/com/metrolog/cube"),
            File("app/src/main/java/com/metrolog/cube"),
        )
        candidates.firstOrNull { it.exists() } ?: error("Не найден каталог с исходниками")
    }

    /**
     * Каталог src/main — от него строятся все пути к манифесту и ресурсам.
     *
     * sourceRoot = app/src/main/java/com/metrolog/cube, поэтому поднимаемся на 4 уровня вверх.
     * Пути считаются от файла, а не от рабочей директории: рабочая директория у JVM-тестов
     * Gradle — это каталог модуля, и полагаться на неё в проверках хрупко.
     */
    private val mainDir: File = sourceRoot.resolve("../../../..").canonicalFile

    private val manifest = File(mainDir, "AndroidManifest.xml")

    private fun file(relative: String) = File(sourceRoot, relative)

    /**
     * Дефект: отсутствие CHANGE_NETWORK_STATE.
     *
     * `ConnectivityManager.requestNetwork()` с `WifiNetworkSpecifier` без этого разрешения падает:
     *   SecurityException: was not granted either of these permissions:
     *   android.permission.CHANGE_NETWORK_STATE, android.permission.WRITE_SETTINGS
     * Разрешение не runtime, поэтому достаточно объявления в манифесте — и его легко забыть.
     */
    @Test
    fun `объявлен CHANGE_NETWORK_STATE для requestNetwork`() {
        assertTrue("манифест не найден: $manifest", manifest.exists())
        val text = manifest.readText()

        // Проверяем именно ОБЪЯВЛЕНИЕ разрешения, а не упоминание строки в комментарии.
        // Иначе тест проходил бы даже после удаления строки, если имя осталось в пояснении.
        val declared = Regex(
            """<uses-permission\s+android:name="android\.permission\.CHANGE_NETWORK_STATE"\s*/>""",
        ).containsMatchIn(text)
        assertTrue(
            "В манифесте нет объявления CHANGE_NETWORK_STATE: ConnectivityManager.requestNetwork() " +
                "с WifiNetworkSpecifier упадёт с SecurityException (проверено на устройстве)",
            declared,
        )
    }

    /**
     * Дефект: отсутствие CHANGE_WIFI_MULTICAST_STATE.
     *
     * Без него `WifiManager.createMulticastLock()` падает с SecurityException
     * (WifiServiceImpl.enforceMulticastChangePermission), а без multicast-приёма телефон
     * не слышит ни mDNS-, ни broadcast-анонсы Куба — обнаружение не работает вообще.
     */
    @Test
    fun `объявлен CHANGE_WIFI_MULTICAST_STATE для MulticastLock`() {
        val text = manifest.readText()
        val declared = Regex(
            """<uses-permission\s+android:name="android\.permission\.CHANGE_WIFI_MULTICAST_STATE"\s*/>""",
        ).containsMatchIn(text)
        assertTrue(
            "В манифесте нет объявления CHANGE_WIFI_MULTICAST_STATE: MulticastLock не будет взят, " +
                "и анонсы Куба не дойдут до приложения",
            declared,
        )
    }

    /**
     * Дефект: отсутствие сети в release-политике безопасности.
     *
     * Android 9+ запрещает открытый HTTP. Куб отдаёт данные по http://, поэтому политика
     * обязана быть подключена к приложению — иначе запрос падает с
     * «Cleartext HTTP traffic to <ip> not permitted».
     */
    @Test
    fun `политика сетевой безопасности подключена и не разрешает cleartext глобально в release`() {
        val manifestText = manifest.readText()
        assertTrue(
            "В манифесте не подключён android:networkSecurityConfig — HTTP к Кубу будет заблокирован",
            manifestText.contains("android:networkSecurityConfig"),
        )

        val releaseConfig = File(mainDir, "res/xml/network_security_config.xml")
        assertTrue("нет release-политики: $releaseConfig", releaseConfig.exists())
        val releaseText = releaseConfig.readText()
        assertTrue(
            "Release-политика не должна разрешать открытый HTTP глобально: " +
                "это лишний риск и замечание на ревью",
            releaseText.contains("""<base-config cleartextTrafficPermitted="false" />"""),
        )

        // Debug-версия, наоборот, обязана разрешать: адрес Куба выдаётся DHCP и неизвестен заранее.
        val appDir = mainDir.parentFile!!.parentFile!! // app/
        val debugConfig = File(appDir, "src/debug/res/xml/network_security_config.xml")
        assertTrue("нет debug-политики: $debugConfig", debugConfig.exists())
        assertTrue(
            "Debug-политика должна разрешать открытый HTTP, иначе стенд не заработает",
            debugConfig.readText().contains("""<base-config cleartextTrafficPermitted="true" />"""),
        )
    }

    /**
     * Дефект: `port = -1` в UDP-сокете.
     *
     * Внутри `DatagramSocket(null).apply { ... }` имя `port` разрешается к свойству получателя,
     * а не к параметру конструктора, поэтому в bind() уходило -1 и сокет падал с
     * «IllegalArgumentException: port out of range:-1». Дефект молчаливый: исключение
     * проглатывалось, и это выглядело просто как «анонсов нет».
     */
    @Test
    fun `порт UDP-сокета читается вне apply-блока`() {
        val text = file("discovery/UdpBroadcastCubeDiscovery.kt").readText()

        assertTrue(
            "Порт должен читаться в локальную переменную ДО apply-блока: внутри apply имя `port` " +
                "затеняется свойством DatagramSocket и в bind() уходит -1",
            text.contains("val listenPort =") ,
        )
        assertTrue(
            "bind() должен использовать локальную переменную listenPort, а не `port`",
            text.contains("InetSocketAddress(listenPort)"),
        )
    }

    /**
     * Дефект: сканирование запускалось только когда телефон НЕ в сети Куба.
     *
     * Из-за этого при «умном повторном входе» список сетей оставался пустым: метролог не видел,
     * какие сети вообще есть рядом.
     */
    @Test
    fun `сканирование сетей не зависит от ветки умного входа`() {
        val lines = file("ui/mode3/RouterConnectViewModel.kt").readLines()

        val resumeLine = lines.indexOfFirst { it.contains("if (alreadyJoined)") }
        assertTrue("не найден блок умного повторного входа", resumeLine >= 0)

        val scanLine = lines.indexOfFirst { it.trim() == "startScanning()" }
        assertTrue("startScanning() не найден", scanLine >= 0)

        assertTrue(
            "startScanning() вызывается РАНЬШЕ блока умного входа: при повторном входе " +
                "список сетей останется пустым",
            scanLine > resumeLine,
        )

        // Ищем `} else {` на том же уровне отступа сразу после блока умного входа:
        // именно такая конструкция означала, что при уже выполненном входе скан не запускался.
        val elseAfterResume = lines.drop(resumeLine).takeWhile { it.trim() != "startScanning()" }
            .any { it.trim() == "} else {" }
        assertTrue(
            "После блока умного входа остался `} else {`, то есть startScanning() по-прежнему " +
                "вызывается только когда телефон НЕ в сети Куба",
            !elseAfterResume,
        )
    }

    /**
     * Дефект: уровень сигнала показывался как «-64%».
     *
     * `ScanResult.level` — это dBm, а не проценты. Проверяем, что есть перевод в шкалу 0…100.
     */
    @Test
    fun `уровень сигнала переводится из dBm в проценты`() {
        val text = file("ui/mode3/WifiNetworkAdapter.kt").readText()
        assertTrue(
            "Нет перевода dBm в проценты: подпись покажет «сигнал -64%», что бессмысленно",
            text.contains("signalPercent"),
        )
        assertTrue(
            "Неверный формат подписи: level — это dBm, добавлять к нему знак % нельзя",
            !text.contains("""сигнал ${'$'}{network.level}%"""),
        )
    }
}
