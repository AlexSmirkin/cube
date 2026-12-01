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
         * Демонстрационные данные для стенда.
         *
         * В README описано, как подставить свой домашний SSID: именно так проверяется сценарий
         * на реальном роутере без Куба (см. tools/fake_cube.py).
         */
        fun demo(): MeterCubeRepositoryImpl = MeterCubeRepositoryImpl(
            listOf(
                // СТЕНД: серийник = SSID домашней сети, чтобы проверить сценарий на живом
                // роутере без Куба. Роль Куба играет ноутбук с tools/fake_cube.py.
                // Перед сдачей обе записи стенда можно удалить.
                CubeProfile(
                    serialNumber = "MTS_GPON_EDCE",
                    displayName = "Домашний стенд (MTS_GPON_EDCE)",
                    lastCalibrationDate = "2025-11-01",
                    nextCalibrationDate = "2026-11-01",
                ),
                CubeProfile(
                    serialNumber = "CUBE-849201",
                    displayName = "Куб №849201",
                    lastCalibrationDate = "2025-11-01",
                    nextCalibrationDate = "2026-11-01",
                ),
                CubeProfile(
                    serialNumber = "CUBE-771530",
                    displayName = "Куб №771530",
                    lastCalibrationDate = "2024-03-12",
                    // Просроченная поверка — состояние CalibrationExpired проверяется на стенде.
                    nextCalibrationDate = "2025-03-12",
                ),
                CubeProfile(
                    serialNumber = "CUBE-100200",
                    displayName = "Куб №100200",
                    lastCalibrationDate = "2025-06-20",
                    nextCalibrationDate = "2026-06-20",
                ),
            ),
        )
    }
}
