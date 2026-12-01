package com.metrolog.cube

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Тест изоляции способа 3 от способов 1 и 2.
 *
 * Требование задания: «Код структурирован так, чтобы третий способ был изолирован от первых двух».
 * Это утверждение легко написать в README и невозможно проверить глазами на большом проекте.
 * Поэтому оно проверяется машинно: тест читает исходники и падает, если между пакетами появилась
 * запрещённая зависимость.
 *
 * Проверяются три правила:
 *  1. mode3 не зависит от mode1 и mode2 (и наоборот);
 *  2. экран и ViewModel способа 3 не работают с Wi-Fi API напрямую — только через стратегию;
 *  3. discovery-реализации не знают друг о друге и об UI.
 */
class ArchitectureIsolationTest {

    private val sourceRoot: File = run {
        // Тест запускается из каталога модуля app/.
        val candidates = listOf(
            File("src/main/java/com/metrolog/cube"),
            File("app/src/main/java/com/metrolog/cube"),
        )
        candidates.firstOrNull { it.exists() }
            ?: error("Не найден каталог с исходниками. Проверьте рабочую директорию теста.")
    }

    @Test
    fun `исходники найдены`() {
        assertTrue("каталог исходников должен существовать: ${sourceRoot.absolutePath}", sourceRoot.isDirectory)
        assertTrue(sourceRoot.walkTopDown().any { it.name == "RouterClientStrategy.kt" })
    }

    @Test
    fun `способ 3 не зависит от способов 1 и 2`() {
        val mode3Files = filesIn("connection/mode3")
        assertTrue("должны найтись файлы способа 3", mode3Files.isNotEmpty())
        mode3Files.forEach { file ->
            val text = file.readText()
            assertNoForbiddenImports(
                file = file,
                text = text,
                forbidden = listOf("connection.mode1", "connection.mode2"),
                why = "Способ 3 обязан быть изолирован: он не должен знать о способах 1 и 2",
            )
        }
    }

    @Test
    fun `способы 1 и 2 не зависят от способа 3`() {
        listOf("connection/mode1", "connection/mode2").forEach { dir ->
            filesIn(dir).forEach { file ->
                assertNoForbiddenImports(
                    file = file,
                    text = file.readText(),
                    forbidden = listOf("connection.mode3"),
                    why = "Существующие способы не должны зависеть от нового: иначе его правка их сломает",
                )
            }
        }
    }

    @Test
    fun `экран способа 3 не трогает Wi-Fi API напрямую`() {
        // Признак нарушения изоляции: если экран начнёт сам вызывать WifiManager/NsdManager,
        // логика подключения расползётся по UI и станет непроверяемой.
        val uiFiles = filesIn("ui/mode3").filter {
            it.name == "RouterConnectActivity.kt" || it.name == "RouterConnectViewModel.kt"
        }
        assertTrue("файлы экрана должны существовать", uiFiles.isNotEmpty())
        uiFiles.forEach { file ->
            val text = file.readText()
            assertNoForbiddenImports(
                file = file,
                text = text,
                forbidden = listOf(
                    "android.net.wifi.WifiManager",
                    "android.net.wifi.WifiNetworkSpecifier",
                    "android.net.nsd.NsdManager",
                ),
                why = "Экран не должен работать с Wi-Fi напрямую — только через RouterClientStrategy",
            )
        }
    }

    @Test
    fun `реализации discovery не знают друг о друге`() {
        filesIn("discovery").filter { it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            // Импорты конкретных реализаций внутри пакета discovery допустимы только в композите.
            if (file.name == "CompositeCubeDiscovery.kt" || file.name == "CubeDiscovery.kt") return@forEach
            assertTrue(
                "Файл ${file.name} не должен импортировать другие реализации discovery",
                !text.contains("import com.metrolog.cube.discovery."),
            )
        }
    }

    @Test
    fun `доменная модель не зависит от Android`() {
        // Модели и правила должны быть проверяемы JVM-тестами без эмулятора.
        filesIn("core/model").forEach { file ->
            assertTrue(
                "Модель ${file.name} не должна импортировать android.*",
                !file.readText().contains("import android."),
            )
        }
    }

    @Test
    fun `перечисления состояний не зависят от Android`() {
        val file = File(sourceRoot, "ui/mode3/RouterConnectUiState.kt")
        assertTrue("файл состояний должен существовать", file.exists())
        // Исключение — Prerequisites: он проверяет системные условия, поэтому зависит от Context.
        val androidImports = file.readLines().filter { it.startsWith("import android.") }
        assertTrue(
            "Состояния экрана должны быть чистыми данными, найдено: $androidImports",
            androidImports.isEmpty(),
        )
    }

    private fun filesIn(relativeDir: String): List<File> {
        val dir = File(sourceRoot, relativeDir)
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f -> f.extension == "kt" }?.toList() ?: emptyList()
    }

    private fun assertNoForbiddenImports(
        file: File,
        text: String,
        forbidden: List<String>,
        why: String,
    ) {
        forbidden.forEach { needle ->
            assertTrue(
                "$why. Нарушение в файле ${file.name}: найдено «$needle»",
                !text.contains(needle),
            )
        }
    }
}
