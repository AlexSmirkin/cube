package com.metrolog.cube.data

import com.metrolog.cube.core.model.CubeProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Список кубов метролога — то, что в реальном приложении приходит из учётной системы/БД.
 *
 * Для способа 3 этот список — ключевой вход: он превращается в список известных SSID
 * (SSID роутера = серийный номер Куба) и в эталон для сверки найденного Куба.
 *
 * ============================ ТОЧКА ИНТЕГРАЦИИ №1 ============================
 * ЭТО ЕДИНСТВЕННОЕ МЕСТО, которое нужно заменить при встраивании в основной проект.
 *
 * Серийники кубов НЕ должны быть зашиты в код: приложение обязано получать их из данных
 * метролога (БД, API учётной системы, файл). Тогда один и тот же APK работает на любом
 * объекте — пересобирать его под каждый объект не нужно.
 *
 * Подставить реальный источник — заменить реализацию этого интерфейса:
 *
 *   class RealMeterCubeRepository(private val api: CubeListApi) : MeterCubeRepository {
 *       override val cubes: Flow<List<CubeProfile>> =
 *           api.observeMeterCubes(meterologistId).map { list -> list.map { it.toProfile() } }
 *       ...
 *   }
 *
 * и вернуть её в CubeApp.cubeRepository вместо MeterCubeRepositoryImpl.demo().
 * ============================================================================
 */
interface MeterCubeRepository {
    val cubes: Flow<List<CubeProfile>>
    fun findBySerial(serial: String): CubeProfile?
    fun upsert(cube: CubeProfile)
}

class MeterCubeRepositoryImpl(initial: List<CubeProfile>) : MeterCubeRepository {

    private val state = MutableStateFlow(initial)

    override val cubes: Flow<List<CubeProfile>> = state.asStateFlow()

    override fun findBySerial(serial: String): CubeProfile? {
        val key = CubeProfile.normalizeSsid(serial)
        return state.value.firstOrNull { CubeProfile.normalizeSsid(it.serialNumber) == key }
    }

    override fun upsert(cube: CubeProfile) {
        val key = CubeProfile.normalizeSsid(cube.serialNumber)
        state.value = state.value.filterNot { CubeProfile.normalizeSsid(it.serialNumber) == key } + cube
    }

    companion object {
        /**
         * ДЕМОНСТРАЦИОННЫЕ ДАННЫЕ. Серийники ниже — ВЫДУМАННЫЕ, они не имеют отношения к реальным
         * кубам заказчика и нужны только чтобы показать работу экрана без учётной системы.
         *
         * На объекте приложение получает список из реального источника (см. комментарий к
         * интерфейсу выше) — пересобирать APK под каждый объект НЕ нужно.
         *
         * Запись «Домашний стенд» — SSID домашней сети автора, добавлена, чтобы прогнать
         * сценарий на живом роутере без Куба (роль Куба играет tools/fake_cube.py).
         */
        fun demo(): MeterCubeRepositoryImpl = MeterCubeRepositoryImpl(
            listOf(
                // СТЕНД: серийник = SSID домашней сети. Перед сдачей удаляется.
                CubeProfile(
                    serialNumber = "MTS_GPON_EDCE",
                    displayName = "Домашний стенд (MTS_GPON_EDCE)",
                    lastCalibrationDate = "2025-11-01",
                    nextCalibrationDate = "2026-11-01",
                ),
                // Ниже — выдуманные кубы: показывают состояния «сеть не найдена», «просрочена
                // поверка», «актуальна». На объекте вместо них придут реальные серийники.
                CubeProfile(
                    serialNumber = "CUBE-849201",
                    displayName = "Куб №849201 (демо)",
                    lastCalibrationDate = "2025-11-01",
                    nextCalibrationDate = "2026-11-01",
                ),
                CubeProfile(
                    serialNumber = "CUBE-771530",
                    displayName = "Куб №771530 (демо)",
                    lastCalibrationDate = "2024-03-12",
                    // Просроченная поверка — состояние CalibrationExpired проверяется на стенде.
                    nextCalibrationDate = "2025-03-12",
                ),
                CubeProfile(
                    serialNumber = "CUBE-100200",
                    displayName = "Куб №100200 (демо)",
                    lastCalibrationDate = "2025-06-20",
                    nextCalibrationDate = "2026-06-20",
                ),
            ),
        )
    }
}
