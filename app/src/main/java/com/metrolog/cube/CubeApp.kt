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
