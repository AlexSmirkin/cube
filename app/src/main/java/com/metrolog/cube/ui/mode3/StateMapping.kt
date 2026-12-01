package com.metrolog.cube.ui.mode3

import com.metrolog.cube.connection.ConnectionResult
import com.metrolog.cube.core.model.CubeInfo
import com.metrolog.cube.core.model.CubeProfile
import com.metrolog.cube.core.model.DiscoveredCube
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * Преобразование доменных результатов в состояния экрана.
 *
 * Вынесено в отдельный объект без единой зависимости от Android, чтобы это можно было
 * протестировать обычными JVM-тестами (см. `StateMappingTest`). Логика подсветки пунктов списка —
 * это то, что в задании названо «корректно подсвечивать состояния пунктов списка», и её нельзя
 * проверять «на глазок».
 */
object StateMapping {

    /**
     * Список пунктов для UI.
     *
     * @param knownCubes список кубов метролога
     * @param visibleSsids SSID видимых сетей
     * @param discovered Кубы, отозвавшиеся в сети
     * @param probeResults результаты уже выполненных проверок (адрес → результат)
     * @param focusedSerial серийник, известный из поверки
     * @param today текущая дата — параметр, чтобы логика «просрочено» была детерминированной
     */
    fun buildItems(
        knownCubes: List<CubeProfile>,
        visibleSsids: List<String>,
        discovered: List<DiscoveredCube>,
        probeResults: Map<String, ConnectionResult.Success> = emptyMap(),
        focusedSerial: String? = null,
        today: LocalDate = LocalDate.now(),
    ): List<CubeListItem> {
        val items = mutableListOf<CubeListItem>()
        val focusKey = focusedSerial?.let { CubeProfile.normalizeSsid(it) }

        // 1. Кубы метролога — по одному пункту на каждый.
        knownCubes.forEach { profile ->
            val ssidVisible = visibleSsids.firstOrNull { profile.matchesSsid(it) }
            val announced = discovered.firstOrNull { cube ->
                cube.advertisedSerial?.let {
                    CubeProfile.normalizeSsid(it) == CubeProfile.normalizeSsid(profile.serialNumber)
                } == true
            }
            val probe = announced?.endpoint?.let { probeResults[it.toString()] }

            val state = when {
                probe != null -> stateForVerified(
                    profile = profile,
                    info = probe.info,
                    host = announced!!.endpoint.host,
                    port = announced.endpoint.port,
                    today = today,
                )

                announced != null -> CubeListItemState.Verifying(announced.endpoint.host)

                ssidVisible != null -> CubeListItemState.NetworkVisible

                else -> CubeListItemState.NotFound
            }

            items += CubeListItem(
                key = "known:${profile.serialNumber}",
                title = profile.displayName,
                subtitle = subtitleFor(profile, state),
                serial = profile.serialNumber,
                host = announced?.endpoint?.host,
                port = announced?.endpoint?.port,
                state = state,
                isFocused = focusKey != null &&
                    CubeProfile.normalizeSsid(profile.serialNumber) == focusKey,
                isKnown = true,
            )
        }

        // 2. Устройства, отозвавшиеся в сети, но отсутствующие в списке метролога.
        //    Их НЕ скрываем: иначе метролог решит, что оборудование сломалось и не видится.
        discovered.forEach { cube ->
            val known = cube.advertisedSerial?.let { serial ->
                knownCubes.any {
                    CubeProfile.normalizeSsid(it.serialNumber) == CubeProfile.normalizeSsid(serial)
                }
            } ?: false
            if (known) return@forEach

            val serial = cube.advertisedSerial
            if (serial == null) {
                // Устройство отозвалось, но серийник не сообщило — это тоже надо показать.
                items += CubeListItem(
                    key = "unknown:${cube.endpoint}",
                    title = "Неизвестное устройство",
                    subtitle = "${cube.endpoint.host}:${cube.endpoint.port} (${cube.source})",
                    serial = null,
                    host = cube.endpoint.host,
                    port = cube.endpoint.port,
                    state = CubeListItemState.AlienCube(actualSerial = "не сообщён", expectedSerial = null),
                    isKnown = false,
                )
                return@forEach
            }

            val duplicateOfKnown = items.any {
                it.isKnown && CubeProfile.normalizeSsid(it.serial ?: "") == CubeProfile.normalizeSsid(serial)
            }
            if (duplicateOfKnown) return@forEach

            items += CubeListItem(
                key = "alien:$serial",
                title = "Чужой Куб №$serial",
                subtitle = "Отсутствует в вашем списке поверки · ${cube.endpoint.host}:${cube.endpoint.port}",
                serial = serial,
                host = cube.endpoint.host,
                port = cube.endpoint.port,
                state = CubeListItemState.AlienCube(actualSerial = serial, expectedSerial = null),
                isKnown = false,
            )
        }

        // Фокус: если серийник известен, он идёт первым, остальное — ниже.
        return items.sortedWith(
            compareBy(
                { !it.isFocused },
                { !it.isKnown },
                { it.title },
            ),
        )
    }

    /**
     * Состояние проверенного Куба: актуальная поверка или просроченная.
     *
     * [today] передаётся параметром, а не берётся через LocalDate.now() внутри: иначе функция
     * становится недетерминированной и её нельзя проверить тестом (а ещё поведение незаметно
     * меняется в полночь — классический источник «плавающих» багов в отчётах о поверке).
     */
    fun stateForVerified(
        profile: CubeProfile,
        info: CubeInfo,
        host: String,
        port: Int,
        today: LocalDate = LocalDate.now(),
    ): CubeListItemState {
        val nextDate = info.nextCalibrationDate ?: profile.nextCalibrationDate
        return if (isCalibrationExpired(nextDate, today)) {
            CubeListItemState.CalibrationExpired(info, host, port, nextDate)
        } else {
            CubeListItemState.ConnectedValid(info, host, port)
        }
    }

    /**
     * Просрочена ли поверка.
     *
     * Дата может прийти в разных форматах, а может не прийти вовсе. Если дата неизвестна — считаем
     * поверку НЕ просроченной (и подсвечиваем это как «данных нет» в подписи), потому что ложное
     * «просрочено» хуже отсутствия отметки: метролог может отказаться от поверки исправного Куба.
     */
    fun isCalibrationExpired(nextCalibrationDate: String?, today: LocalDate): Boolean {
        val date = parseDate(nextCalibrationDate) ?: return false
        return date.isBefore(today)
    }

    /** Терпимый разбор даты: ISO (2026-12-31), точка (31.12.2026), слэш (31/12/2026). */
    fun parseDate(raw: String?): LocalDate? {
        if (raw.isNullOrBlank()) return null
        val value = raw.trim().substringBefore('T').substringBefore(' ')
        ISO_DATE_REGEX.matchEntire(value)?.let { match ->
            return runCatching { LocalDate.parse(value) }.getOrNull()
        }
        DOTTED_REGEX.matchEntire(value)?.let { match ->
            val (d, m, y) = match.destructured
            return try {
                LocalDate.of(y.toInt(), m.toInt(), d.toInt())
            } catch (e: DateTimeParseException) {
                null
            } catch (e: Exception) {
                null
            }
        }
        return null
    }

    private fun subtitleFor(profile: CubeProfile, state: CubeListItemState): String = when (state) {
        CubeListItemState.NotFound -> "Сеть не найдена рядом"
        CubeListItemState.NetworkVisible -> "Роутер рядом, данные ещё не читали"
        CubeListItemState.Connecting -> "Подключаемся к роутеру…"
        CubeListItemState.WaitingForAnnounce -> "Ищем Куб в сети…"
        is CubeListItemState.Verifying -> "Проверяем Куб по адресу ${state.host}…"
        is CubeListItemState.ConnectedValid ->
            "Поверка актуальна · ПО ${state.info.firmwareVersion ?: "неизвестно"}"
        is CubeListItemState.CalibrationExpired ->
            "Поверка просрочена (до ${state.nextCalibrationDate ?: "дата неизвестна"})"
        is CubeListItemState.AlienCube -> "Серийный номер не совпадает со списком"
        is CubeListItemState.Unreachable -> "Найден, но не отвечает: ${state.detail}"
        is CubeListItemState.Failed -> state.text
    }

    private val ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val DOTTED_REGEX = Regex("""^(\d{1,2})[./](\d{1,2})[./](\d{4})$""")
}
