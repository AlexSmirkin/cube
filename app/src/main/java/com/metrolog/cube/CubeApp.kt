package com.metrolog.cube

import android.app.Application
import com.metrolog.cube.data.MeterCubeRepository
import com.metrolog.cube.data.MeterCubeRepositoryImpl

/**
 * Точка сборки зависимостей.
 *
 * Намеренно простой Service Locator вместо DI-фреймворка: в окружении сборки нет Hilt/Dagger,
 * а ручная сборка графа здесь даже нагляднее — видно, что способ 3 собирается из своих
 * компонентов и не тянет за собой способы 1 и 2.
 */
class CubeApp : Application() {

    /**
     * ТОЧКА ИНТЕГРАЦИИ: список кубов метролога.
     *
     * Сейчас здесь ДЕМО-ДАННЫЕ с выдуманными серийниками — они нужны только для показа экрана
     * без учётной системы заказчика.
     *
     * При встраивании в основной проект эту строку нужно заменить на реальный источник, например:
     *
     *   val cubeRepository: MeterCubeRepository by lazy { RealMeterCubeRepository(cubeListApi) }
     *
     * После этого серийники приходят из данных метролога, и один и тот же APK работает
     * на любом объекте — пересобирать его под каждый объект НЕ требуется.
     */
    val cubeRepository: MeterCubeRepository by lazy { MeterCubeRepositoryImpl.demo() }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: CubeApp
            private set
    }
}
