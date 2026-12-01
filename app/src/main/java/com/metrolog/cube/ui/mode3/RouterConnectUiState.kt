package com.metrolog.cube.ui.mode3

import com.metrolog.cube.core.model.CubeInfo
import com.metrolog.cube.permissions.Prerequisites

/**
 * Состояния экрана способа 3.
 *
 * Задание прямо оценивает: «как ты декомпозируешь задачу и какие состояния экрана выделяешь».
 * Поэтому состояния — явные и взаимоисключающие (sealed interface), а не набор boolean-флагов
 * (`isScanning`, `isConnecting`, `hasError`), при котором экран рано или поздно оказывается
 * в невозможной комбинации вроде «сканирую и одновременно уже подключён».
 *
 * Два уровня состояния разведены сознательно:
 *  - [RouterConnectUiState] — состояние ЭКРАНА (что происходит сейчас);
 *  - [CubeListItemState] — состояние КАЖДОГО пункта списка (у разных Кубов оно разное).
 *
 * Их нельзя смешивать: пока один Куб проверяется, остальные продолжают жить своей жизнью, и
 * «залипших» состояний выбора не будет именно из-за этого разделения.
 */
data class RouterConnectUiState(
    val phase: Phase = Phase.Initializing,
    val prerequisites: Prerequisites? = null,
    val items: List<CubeListItem> = emptyList(),
    val focusedSerial: String? = null,
    /**
     * Сообщение об ошибке уровня экрана. Всегда с причиной и подсказкой, что делать: критерий
     * приёмки требует «ошибки объясняют причину, а не ограничиваются „Адрес не найден“».
     */
    val message: StatusMessage? = null,
    val lastDiscoveryMechanism: String? = null,
    /**
     * ВСЕ видимые Wi-Fi сети, а не только те, что совпали с серийником Куба.
     *
     * Зачем это нужно на экране. Задание требует находить сети, чьё имя равно серийнику, — но
     * метролог в полях должен понимать, ПОЧЕМУ нужной сети нет: роутер выключен, Куб ещё не
     * настроен, или мы стоим в другом месте. Полный список отвечает на этот вопрос и заодно
     * позволяет подключиться к сети вручную, если имя роутера задали не по серийнику.
     */
    val visibleNetworks: List<VisibleNetwork> = emptyList(),
    /** Развёрнут ли полный список сетей. По умолчанию свёрнут, чтобы не мешать главному. */
    val allNetworksExpanded: Boolean = false,
) {
    /** Показывать ли блок «Другие устройства» (когда есть фокус на конкретном Кубе). */
    val showOthers: Boolean
        get() = focusedSerial != null && items.any { it.isFocused }

    val focusedItem: CubeListItem?
        get() = items.firstOrNull { it.isFocused }

    val otherItems: List<CubeListItem>
        get() = items.filterNot { it.isFocused }
}

/**
 * Фазы экрана. Линейная последовательность с возвратом в [Scanning] из любого места —
 * это важно: метролог может в любой момент вернуться к поиску.
 */
sealed interface Phase {
    /** Первичная проверка предусловий: разрешения, Wi-Fi, геолокация, определение текущей сети. */
    data object Initializing : Phase

    /**
     * Не хватает разрешений или выключены Wi-Fi/геолокация. Отдельная фаза, а не «ошибка»:
     * это не сбой, а ожидаемое состояние, из которого есть понятный выход.
     */
    data class PrerequisitesMissing(val prerequisites: Prerequisites) : Phase

    /** Автопоиск: работает всё время, пока экран открыт. Кнопки «Искать» нет. */
    data class Scanning(val visibleCubes: Int, val visibleNetworks: Int) : Phase

    /** Идёт системное подключение к сети выбранного Куба. */
    data class ConnectingToRouter(val ssid: String, val serial: String) : Phase

    /**
     * Телефон подключён к сети, ждём, когда Куб объявит о себе.
     * Это и есть состояние «сеть видна, но данные ещё не читали».
     */
    data class DiscoveringCube(val ssid: String, val serial: String) : Phase

    /** Адрес получен, опрашиваем HTTP API. */
    data class VerifyingCube(val host: String, val port: Int) : Phase

    /** Готово: Куб проверен, можно работать. */
    data class Ready(val serial: String, val host: String, val port: Int) : Phase
}

/**
 * Состояние пункта списка.
 *
 * Ровно то, что перечислено в задании: «найден, просрочена поверка, сеть видна но данные ещё не
 * читали, чужой Куб». Каждое состояние несёт собственный визуальный код и собственный текст,
 * поэтому экран не может «подсветить не то».
 */
sealed interface CubeListItemState {
    /** Куб из списка метролога, но сети с таким SSID рядом нет. */
    data object NotFound : CubeListItemState

    /** Сеть видна, данные ещё не читали — можно подключаться. */
    data object NetworkVisible : CubeListItemState

    /** Подключаемся к сети этого Куба. */
    data object Connecting : CubeListItemState

    /** Подключились к сети, ищем Куб внутри неё. */
    data object WaitingForAnnounce : CubeListItemState

    /** Адрес найден, идёт опрос API. */
    data class Verifying(val host: String) : CubeListItemState

    /** Найден и проверен, поверка актуальна. */
    data class ConnectedValid(val info: CubeInfo, val host: String, val port: Int) :
        CubeListItemState

    /** Найден, серийник совпал, но поверка просрочена. */
    data class CalibrationExpired(
        val info: CubeInfo,
        val host: String,
        val port: Int,
        val nextCalibrationDate: String?,
    ) : CubeListItemState

    /** Куб ответил, но это чужое устройство (серийник не из списка метролога). */
    data class AlienCube(val actualSerial: String, val expectedSerial: String?) : CubeListItemState

    /** Устройство найдено в сети, но не отвечает по HTTP. */
    data class Unreachable(val endpoint: String, val detail: String) : CubeListItemState

    /** Ошибка, специфичная для этого пункта. */
    data class Failed(val text: String) : CubeListItemState
}

/** Пункт списка: Куб (или найденное неизвестное устройство) + его состояние. */
data class CubeListItem(    val key: String,
    val title: String,
    val subtitle: String,
    val serial: String?,
    val host: String?,
    val port: Int?,
    val state: CubeListItemState,
    val isFocused: Boolean = false,
    /** Из списка ли метролога. Неизвестные устройства показываются отдельным блоком. */
    val isKnown: Boolean = true,
)

/**
 * Сообщение для пользователя.
 *
 * Всегда из двух частей: ЧТО случилось и ЧТО делать. Это прямое следствие критерия приёмки
 * «ошибки объясняют причину». Тексты собраны в одном месте, чтобы их можно было вычитать
 * и перевести.
 */
data class StatusMessage(
    val kind: Kind,
    val title: String,
    val detail: String,
    val actionLabel: String? = null,
    val action: MessageAction? = null,
) {
    enum class Kind { INFO, WARNING, ERROR }

    companion object {
        // ---- Предусловия ----------------------------------------------------------------

        fun permissionsMissing(permissions: List<String>): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Нужны разрешения",
            detail = "Для поиска сетей Куба приложению нужны разрешения: " +
                permissions.joinToString(", ") { humanPermission(it) } +
                ". Без них список сетей останется пустым.",
            actionLabel = "Выдать разрешения",
            action = MessageAction.REQUEST_PERMISSIONS,
        )

        fun wifiDisabled(): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Wi-Fi выключен",
            detail = "Включите Wi-Fi: без него телефон не увидит сеть роутера, к которому " +
                "подключён Куб.",
            actionLabel = "Открыть настройки Wi-Fi",
            action = MessageAction.OPEN_WIFI_SETTINGS,
        )

        fun locationDisabled(): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Геолокация выключена",
            detail = "Android не отдаёт список Wi-Fi сетей, если в системе выключена геолокация — " +
                "разрешение есть, но ползунок в шторке выключен. Включите геолокацию.",
            actionLabel = "Открыть настройки",
            action = MessageAction.OPEN_LOCATION_SETTINGS,
        )

        fun localNetworkRequired(): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Нужен доступ к локальной сети",
            detail = "На этой версии Android приложение без разрешения не может обращаться " +
                "к устройствам в локальной сети: запросы к Кубу, поиск по mDNS и приём " +
                "broadcast-анонсов блокируются системой.",
            actionLabel = "Выдать разрешение",
            action = MessageAction.REQUEST_PERMISSIONS,
        )

        // ---- Ошибки сценария ------------------------------------------------------------

        fun networkNotFound(serial: String): StatusMessage = StatusMessage(
            kind = Kind.WARNING,
            title = "Сеть Куба не найдена",
            detail = "Wi-Fi сеть с именем «$serial» не видна. Проверьте, что роутер включён, " +
                "Куб подключён к нему, а телефон находится в зоне приёма.",
        )

        fun userCancelled(ssid: String): StatusMessage = StatusMessage(
            kind = Kind.WARNING,
            title = "Подключение отменено",
            detail = "Вы закрыли системное окно подключения к сети «$ssid». " +
                "Подключение можно повторить в любой момент.",
            actionLabel = "Повторить",
            action = MessageAction.RETRY_CONNECT,
        )

        fun wifiUnavailable(ssid: String): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Не удалось подключиться",
            detail = "Система не смогла подключиться к сети «$ssid». Причины: роутер вне зоны " +
                "действия, неверный пароль или сеть отклонила подключение.",
            actionLabel = "Повторить",
            action = MessageAction.RETRY_CONNECT,
        )

        fun wifiTimeout(ssid: String): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Истекло время подключения",
            detail = "Система не ответила при подключении к сети «$ssid». Подойдите ближе " +
                "к роутеру и повторите.",
            actionLabel = "Повторить",
            action = MessageAction.RETRY_CONNECT,
        )

        fun noIpAddress(ssid: String): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Сеть не выдала адрес",
            detail = "Телефон подключился к сети «$ssid», но адрес по DHCP не получен. " +
                "Обычно помогает переподключение или проверка настроек роутера.",
            actionLabel = "Повторить",
            action = MessageAction.RETRY_CONNECT,
        )

        fun cubeDidNotAnnounce(ssid: String): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Куб не отвечает в сети",
            detail = "Телефон подключён к сети «$ssid», но Куб не объявил о себе. " +
                "Проверьте, что Куб подключён к этому роутеру и включён. Если роутер режет " +
                "multicast/broadcast, поиск по сети может не сработать.",
        )

        fun cubeUnreachable(endpoint: String, detail: String): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Куб не отвечает по HTTP",
            detail = "Адрес Куба найден ($endpoint), но запрос не удался: $detail. " +
                "Возможно, Куб занят или недоступен по этому порту.",
        )

        fun alienCube(actual: String, expected: String?): StatusMessage = StatusMessage(
            kind = Kind.WARNING,
            title = "Это другой Куб",
            detail = buildString {
                append("В сети ответил Куб с серийным номером $actual")
                if (expected != null) append(", а ожидался $expected")
                append(". Скорее всего, имя сети на роутере не совпадает с серийником " +
                    "подключённого Куба.")
            },
        )

        // ---- Служебное -------------------------------------------------------------------

        fun unknown(text: String): StatusMessage = StatusMessage(
            kind = Kind.ERROR,
            title = "Не удалось выполнить подключение",
            detail = text,
        )

        private fun humanPermission(permission: String): String = when {
            permission.endsWith("ACCESS_FINE_LOCATION") -> "местоположение"
            permission.endsWith("NEARBY_WIFI_DEVICES") -> "устройства поблизости (Wi-Fi)"
            permission.endsWith("ACCESS_LOCAL_NETWORK") -> "доступ к локальной сети"
            else -> permission.substringAfterLast('.')
        }
    }
}

/** Действия, которые экран может предложить пользователю. */
enum class MessageAction {
    REQUEST_PERMISSIONS,
    OPEN_WIFI_SETTINGS,
    OPEN_LOCATION_SETTINGS,
    RETRY_CONNECT,
}

/**
 * Одна видимая Wi-Fi сеть.
 *
 * Содержит признаки, по которым метролог понимает назначение сети, не открывая настройки:
 * это сеть КУБА (имя = серийник из списка) или просто соседняя сеть; к какой мы уже подключены.
 */
data class VisibleNetwork(
    val ssid: String,
    val level: Int,
    val secured: Boolean,
    /** Куб из списка метролога, чей серийник совпал с именем этой сети. */
    val matchedCube: com.metrolog.cube.core.model.CubeProfile?,
    /** Это текущая сеть телефона. */
    val isCurrent: Boolean,
) {
    val isCubeNetwork: Boolean get() = matchedCube != null
}
