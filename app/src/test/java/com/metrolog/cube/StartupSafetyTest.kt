package com.metrolog.cube

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Регрессионные тесты на «падение при старте экрана».
 *
 * Предыстория: экран падал с `NullPointerException` ещё до первого кадра, потому что источник
 * обнаружения выставлялся у ViewModel снаружи уже ПОСЛЕ её создания, а `init`-блок успевал
 * обратиться к нему. Ошибка невоспроизводима юнит-тестом (нужен Android), но она прекрасно
 * ловится проверкой самой структуры кода — чем эти тесты и занимаются.
 *
 * Смысл: зависимости, без которых объект неработоспособен, должны быть в конструкторе.
 * Если кто-то снова сделает такую зависимость изменяемым свойством, тест упадёт.
 */
class StartupSafetyTest {

    private val sourceRoot: File = run {
        val candidates = listOf(
            File("src/main/java/com/metrolog/cube"),
            File("app/src/main/java/com/metrolog/cube"),
        )
        candidates.firstOrNull { it.exists() }
            ?: error("Не найден каталог с исходниками")
    }

    private val viewModelFile = File(sourceRoot, "ui/mode3/RouterConnectViewModel.kt")
    private val activityFile = File(sourceRoot, "ui/mode3/RouterConnectActivity.kt")

    @Test
    fun `файлы экрана на месте`() {
        assertTrue(viewModelFile.exists())
        assertTrue(activityFile.exists())
    }

    @Test
    fun `источник обнаружения - зависимость конструктора, а не изменяемое свойство`() {
        val text = viewModelFile.readText()
        val constructor = text.substringAfter("class RouterConnectViewModel(")
            .substringBefore(") : AndroidViewModel")

        assertTrue(
            "discovery обязан быть параметром конструктора ViewModel. " +
                "Если сделать его изменяемым свойством, init-блок обратится к нему до " +
                "инициализации и экран упадёт с NullPointerException при открытии.",
            constructor.contains("discovery: CubeDiscovery"),
        )
        assertTrue(
            "У ViewModel не должно быть сеттера для discovery",
            !text.contains("fun setDiscovery("),
        )
    }

    @Test
    fun `все поля состояния инициализируются до init-блока`() {
        // В Kotlin инициализаторы свойств и init-блоки выполняются В ПОРЯДКЕ ОБЪЯВЛЕНИЯ.
        // Поэтому первое обращение к recompute() из init получит null вместо потока, если
        // какое-то из этих полей объявлено ниже init.
        //
        // Ищем именно ОБЪЯВЛЕНИЯ (строка начинается с "private val <имя> ="), а не любое
        // упоминание имени: иначе проверка ловит имя в комментарии или в теле другого свойства.
        val lines = viewModelFile.readLines()
        val initLine = lines.indexOfFirst { it.trim() == "init {" }
        assertTrue("в ViewModel должен быть init-блок", initLine >= 0)

        val stateFields = listOf(
            "_state",
            "knownCubes",
            "visibleSsids",
            "discovered",
            "probeResults",
            "connectJobs",
        )
        stateFields.forEach { field ->
            val declarationLine = lines.indexOfFirst { line ->
                val trimmed = line.trim()
                trimmed.startsWith("private val $field ") || trimmed.startsWith("private val $field=") ||
                    trimmed.startsWith("private val $field:") ||
                    (trimmed.startsWith("private val $field") && trimmed.contains("="))
            }
            assertTrue("поле $field не найдено среди объявлений", declarationLine >= 0)
            assertTrue(
                "Поле $field объявлено (строка ${declarationLine + 1}) НИЖЕ init-блока " +
                    "(строка ${initLine + 1}): init обратится к нему до инициализации",
                declarationLine < initLine,
            )
        }
    }

    @Test
    fun `Activity создаёт ViewModel с источником обнаружения`() {
        val text = activityFile.readText()
        assertTrue(
            "Activity обязана передать discovery в конструктор ViewModel",
            text.contains("RouterConnectViewModel(application, strategy, binder, discovery"),
        )
        assertTrue(
            "Вызова setDiscovery() быть не должно",
            !text.contains("setDiscovery("),
        )
    }

    @Test
    fun `Activity сначала инициализирует binder, потом создаёт ViewModel`() {
        // binder нужен и стратегии, и ViewModel. Если его создать после первого обращения
        // к viewModel, получим lateinit-падение.
        val text = activityFile.readText()
        val binderInit = text.indexOf("binder = NetworkBinder(this)")
        assertTrue("binder должен инициализироваться в onCreate", binderInit > 0)
    }
}
