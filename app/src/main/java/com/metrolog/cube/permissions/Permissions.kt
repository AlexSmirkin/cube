package com.metrolog.cube.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings

/**
 * Матрица разрешений, вычисляемая В РАНТАЙМЕ, а не на этапе сборки.
 *
 * Зачем так. Требование задания — «поддержка разных версий ОС». Разные версии Android требуют
 * разные разрешения для одних и тех же действий, и при этом набор требований зависит не только от
 * версии ОС, но и от `targetSdk` самого приложения. Поэтому один и тот же исходник должен:
 *
 *  - на Android <= 16 (targetSdk 36): не запрашивать ACCESS_LOCAL_NETWORK вообще (его там нет,
 *    доступ к локальной сети выдаётся неявно вместе с INTERNET);
 *  - на Android 17+ (targetSdk 37): сначала запросить ACCESS_LOCAL_NETWORK, иначе весь трафик к
 *    Кубу (HTTP на 192.168.x.x, UDP-broadcast, NsdManager) будет заблокирован ядром сети.
 *
 * Документация Android прямо запрещает запрашивать это разрешение при targetSdk <= 36
 * («For these lower target SDKs, don't add ACCESS_LOCAL_NETWORK to your manifest or request it at
 * runtime»), поэтому решение обязано быть рантаймовым, а не «на всякий случай попросим».
 */
object Permissions {

    /** Android 13: NEARBY_WIFI_DEVICES приходит на смену ACCESS_FINE_LOCATION для connect-API. */
    private const val API_NEARBY_WIFI_DEVICES = 33

    /** Android 17: локальная сеть закрыта по умолчанию для приложений с targetSdk >= 37. */
    private const val API_LOCAL_NETWORK_ENFORCED = 37

    private const val TARGET_SDK_LOCAL_NETWORK_ENFORCED = 37

    /**
     * Разрешения, которые нужно запросить у пользователя для работы способа 3 на ЭТОМ устройстве.
     *
     * Порядок важен: сначала то, без чего скан не имеет смысла, затем доступ к локальной сети.
     */
    fun runtimePermissions(context: Context): List<String> {
        val result = mutableListOf<String>()

        // Сканирование эфира. ACCESS_FINE_LOCATION требуется для startScan()/getScanResults()
        // на всех версиях, включая 13+ (см. документацию «Request permission to access nearby
        // Wi-Fi devices», раздел «Previous versions and some APIs require location permission»).
        result += Manifest.permission.ACCESS_FINE_LOCATION

        // Подключение к сети и чтение её SSID: на 13+ достаточно NEARBY_WIFI_DEVICES,
        // но FINE_LOCATION выше уже покрывает и более старые версии.
        if (Build.VERSION.SDK_INT >= API_NEARBY_WIFI_DEVICES) {
            result += Manifest.permission.NEARBY_WIFI_DEVICES
        }

        // Доступ к локальной сети. Именно эта ветка делает «оба пути» рабочими из одного APK.
        if (isLocalNetworkPermissionRequired(context)) {
            result += LOCAL_NETWORK_ACCESS
        }

        return result
    }

    /**
     * Имя разрешения ACCESS_LOCAL_NETWORK.
     *
     * Записано строкой и достаётся из Build.VERSION_CODES по номеру, а не через
     * Manifest.permission.ACCESS_LOCAL_NETWORK, потому что константы в SDK нет для compileSdk 36:
     * иначе проект не собрался бы под младший compileSdk. Значение стабильно и совпадает с
     * объявленным в AndroidManifest.xml.
     */
    const val LOCAL_NETWORK_ACCESS: String = "android.permission.ACCESS_LOCAL_NETWORK"

    /**
     * Требуется ли на этом устройстве запрашивать ACCESS_LOCAL_NETWORK.
     *
     * Условие ровно такое, как в документации: ОС >= 17 И targetSdk приложения >= 37.
     * Проверяем оба множителя, а не только версию ОС, — иначе на Android 17 с targetSdk 36
     * приложение откроет системный диалог за разрешением, которого в этой конфигурации быть не
     * должно, и получит отказ.
     */
    fun isLocalNetworkPermissionRequired(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < API_LOCAL_NETWORK_ENFORCED) return false
        return targetSdk(context) >= TARGET_SDK_LOCAL_NETWORK_ENFORCED
    }

    /** targetSdkVersion, с которым собрано установленное приложение. */
    fun targetSdk(context: Context): Int = context.applicationInfo.targetSdkVersion

    /** Есть ли разрешение (для ACCESS_LOCAL_NETWORK на старых ОС всегда true — оно не нужно). */
    fun isGranted(context: Context, permission: String): Boolean {
        if (permission == LOCAL_NETWORK_ACCESS && !isLocalNetworkPermissionRequired(context)) {
            // На Android <= 16 локальная сеть доступна неявно; разрешение не требуется.
            return true
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    /** Какие из требуемых разрешений ещё не выданы. */
    fun missing(context: Context): List<String> =
        runtimePermissions(context).filterNot { isGranted(context, it) }

    /**
     * Разрешение, отказ в котором делает весь сценарий неработоспособным и которое нельзя
     * «пережить» частичной функциональностью (в отличие, например, от геолокации, где можно
     * показать экран объяснения).
     */
    fun isCritical(permission: String): Boolean =
        permission == Manifest.permission.ACCESS_FINE_LOCATION || permission == LOCAL_NETWORK_ACCESS
}

/**
 * Состояние «предусловий» экрана: то, что должно быть выполнено ДО поиска сетей.
 *
 * Разложение на отдельные признаки (а не один boolean) — требование задания: сообщение об ошибке
 * должно объяснять причину, а причины здесь разные и лечатся по-разному.
 */
data class Prerequisites(
    val missingPermissions: List<String>,
    val wifiEnabled: Boolean,
    val locationEnabled: Boolean,
) {
    val permissionsSatisfied: Boolean get() = missingPermissions.isEmpty()

    val allSatisfied: Boolean
        get() = permissionsSatisfied && wifiEnabled && locationEnabled

    companion object {
        fun check(context: Context): Prerequisites = Prerequisites(
            missingPermissions = Permissions.missing(context),
            wifiEnabled = isWifiEnabled(context),
            locationEnabled = isLocationEnabled(context),
        )

        fun isWifiEnabled(context: Context): Boolean {
            val wm = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return false
            return wm.isWifiEnabled
        }

        /**
         * Включена ли геолокация в системе.
         *
         * Это НЕ то же самое, что выданное разрешение, и это самая частая причина «пустого списка
         * сетей»: разрешение выдано, а ползунок в шторке выключен — тогда startScan() возвращает
         * пустой результат без единой ошибки. Поэтому проверяем отдельно и говорим об этом прямо.
         */
        fun isLocationEnabled(context: Context): Boolean {
            val cr = context.contentResolver
            val mode = Settings.Secure.getInt(
                cr,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_OFF,
            )
            return mode != Settings.Secure.LOCATION_MODE_OFF
        }
    }
}
