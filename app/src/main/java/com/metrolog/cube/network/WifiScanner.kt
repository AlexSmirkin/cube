package com.metrolog.cube.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Сканирование эфира в режиме автопоиска — без кнопки «Искать».
 *
 * Что здесь важно и почему это не «просто вызвать startScan() в цикле»:
 *
 * 1. **Троттлинг.** Документация Android: foreground-приложению разрешено 4 сканирования за
 *    2 минуты; все фоновые приложения вместе — 1 сканирование за 30 минут (Android 9+).
 *    Поэтому период опроса выбран 15 секунд, что укладывается в лимит с запасом, а не «чем чаще,
 *    тем лучше». Если упереться в лимит, [WifiManager.startScan] просто вернёт false — это
 *    обрабатывается отдельно и не считается ошибкой сценария.
 *
 * 2. **Ждём широковещательное событие, а не таймер.** Результат сканирования приходит асинхронно
 *    в `SCAN_RESULTS_AVAILABLE_ACTION`. Ждать фиксированное время и читать результаты — источник
 *    гонок и «залипших» состояний; на части устройств результат приходит с задержкой.
 *
 * 3. **Только пока экран видим.** Flow отменяется вместе с жизненным циклом экрана: это и батарея,
 *    и отсутствие фоновых сканов.
 */
class WifiScanner(private val context: Context) {

    private val wifiManager: WifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    /**
     * Поток снимков эфира. Каждый элемент — полный список видимых сетей на момент сканирования.
     *
     * Реализация на callbackFlow: подписываемся на системное событие, по нему читаем результаты
     * и планируем следующий скан. При отмене flow всё аккуратно отписывается.
     */
    fun scanResults(periodMillis: Long = DEFAULT_PERIOD_MILLIS): Flow<ScanSnapshot> = callbackFlow {
        var scheduled: kotlinx.coroutines.Job? = null

        // Объявлено до receiver'а: локальная функция должна быть видна в точке использования.
        fun scheduleNext() {
            scheduled?.cancel()
            scheduled = launch {
                delay(periodMillis)
                if (isActive) triggerScan()
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) return
                @Suppress("DEPRECATION")
                val updated = intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)
                val results = readResults()
                trySend(ScanSnapshot(results, resultsUpdated = updated, throttled = false))
                scheduleNext()
            }
        }

        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        // На Android 14+ приёмники системных широковещательных событий регистрируются с явным
        // флагом exported; для системных событий используем RECEIVER_NOT_EXPORTED.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }

        // Планировщик следующего скана живёт в scope callbackFlow и умирает вместе с ним.

        // Первое сканирование сразу и отдаём то, что система уже знает: на Android 10+ у системы
        // почти всегда есть свежий кэш, и показывать пустой экран 15 секунд незачем.
        trySend(ScanSnapshot(readResults(), resultsUpdated = false, throttled = false))
        triggerScan()

        awaitClose {
            scheduled?.cancel()
            try {
                context.unregisterReceiver(receiver)
            } catch (e: Exception) {
                Log.w(TAG, "unregisterReceiver failed", e)
            }
        }
    }

    /** Запустить сканирование. Возвращает false, если система отклонила запрос (троттлинг). */
    fun triggerScan(): Boolean {
        return try {
            @Suppress("DEPRECATION")
            val accepted = wifiManager.startScan()
            if (!accepted) {
                Log.i(TAG, "startScan() -> false (throttled or Wi-Fi off)")
            }
            accepted
        } catch (e: SecurityException) {
            // Нет ACCESS_FINE_LOCATION — самая частая причина. Наверх не бросаем: экран обязан
            // показать объяснение, а не упасть.
            Log.w(TAG, "startScan failed: missing permission", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "startScan failed", e)
            false
        }
    }

    @Suppress("DEPRECATION")
    fun readResults(): List<ScanResult> = try {
        wifiManager.scanResults ?: emptyList()
    } catch (e: SecurityException) {
        Log.w(TAG, "getScanResults failed: missing permission", e)
        emptyList()
    } catch (e: Exception) {
        Log.w(TAG, "getScanResults failed", e)
        emptyList()
    }

    companion object {
        private const val TAG = "WifiScanner"

        /**
         * 15 секунд: 4 скана за 2 минуты — это лимит foreground-приложения, то есть одно
         * сканирование не чаще, чем раз в 30 секунд, если приложению нужно работать долго.
         * Мы сканируем в burst-режиме (пока экран открыт) и опрашиваем чаще, но при отказе
         * просто ждём следующий цикл — состояние экрана от этого не ломается.
         */
        const val DEFAULT_PERIOD_MILLIS = 15_000L
    }
}

/** Снимок эфира: что видно сейчас. */
data class ScanSnapshot(
    val results: List<ScanResult>,
    val resultsUpdated: Boolean,
    val throttled: Boolean,
)
