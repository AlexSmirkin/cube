package com.metrolog.cube.ui.mode3

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.metrolog.cube.CubeApp
import com.metrolog.cube.R
import com.metrolog.cube.connection.mode3.RouterClientStrategy
import com.metrolog.cube.databinding.ActivityRouterConnectBinding
import com.metrolog.cube.discovery.CubeDiscovery
import com.metrolog.cube.discovery.FakeCubeDiscovery
import com.metrolog.cube.discovery.NsdCubeDiscovery
import com.metrolog.cube.discovery.UdpBroadcastCubeDiscovery
import com.metrolog.cube.discovery.CompositeCubeDiscovery
import com.metrolog.cube.network.CubeApiClient
import com.metrolog.cube.network.NetworkBinder
import com.metrolog.cube.network.WifiConnector
import com.metrolog.cube.network.WifiScanner
import kotlinx.coroutines.launch

/**
 * Экран способа 3.
 *
 * Вся логика — в [RouterConnectViewModel]; здесь только:
 *  - подписка на состояние с учётом жизненного цикла (автопоиск не работает в фоне);
 *  - запрос разрешений;
 *  - переходы в системные настройки;
 *  - отображение сообщений.
 *
 * Такой тонкий экран — следствие требования изоляции: экран не знает ни про Wi-Fi API, ни про
 * mDNS, ни про HTTP. Поэтому способ 3 невозможно «случайно сломать», меняя UI.
 */
class RouterConnectActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRouterConnectBinding
    private lateinit var binder: NetworkBinder
    private lateinit var knownAdapter: CubeListAdapter
    private lateinit var othersAdapter: CubeListAdapter
    private lateinit var networksAdapter: WifiNetworkAdapter

    private val viewModel: RouterConnectViewModel by viewModels {
        object : ViewModelProvider.Factory {
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return createViewModel() as T
            }
        }
    }

    /**
     * Серийник из сценария поверки: если он передан, экран фокусируется на этом Кубе,
     * а не на всём списке (прямое требование задания).
     */
    private val focusedSerial: String? get() = intent.getStringExtra(EXTRA_SERIAL)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        // Результат может быть частичным: например, выдали Wi-Fi, но отказали в геолокации.
        // Поэтому не «всё или ничего», а перезапуск проверки предусловий.
        viewModel.onPermissionsChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRouterConnectBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binder = NetworkBinder(this)
        knownAdapter = CubeListAdapter { viewModel.connect(it) }
        othersAdapter = CubeListAdapter { viewModel.connect(it) }
        networksAdapter = WifiNetworkAdapter()

        binding.knownList.layoutManager = LinearLayoutManager(this)
        binding.knownList.adapter = knownAdapter
        binding.othersList.layoutManager = LinearLayoutManager(this)
        binding.othersList.adapter = othersAdapter
        binding.networksList.layoutManager = LinearLayoutManager(this)
        binding.networksList.adapter = networksAdapter

        // Полный список сетей: переключатель, потому что он вспомогательный —
        // главное на экране это Кубы метролога.
        binding.toggleNetworks.setOnClickListener { viewModel.toggleAllNetworks() }

        viewModel.setFocusedSerial(focusedSerial)

        binding.messageAction.setOnClickListener {
            viewModel.state.value.message?.action?.let(viewModel::onMessageAction)
        }
        binding.messageCard.setOnClickListener { viewModel.dismissMessage() }

        observeState()
        observeEffects()
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state -> render(state) }
            }
        }
    }

    private fun observeEffects() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.effects.collect { effect ->
                    when (effect) {
                        is UiEffect.RequestPermissions -> {
                            // На Android 17 (targetSdk 37) сюда попадает ACCESS_LOCAL_NETWORK;
                            // на более старых версиях он в список не включается — см. Permissions.
                            if (effect.permissions.isNotEmpty()) {
                                permissionLauncher.launch(effect.permissions)
                            }
                        }

                        UiEffect.OpenWifiSettings -> openWifiSettings()
                        UiEffect.OpenLocationSettings -> openLocationSettings()
                        is UiEffect.ShowMessage -> Unit // показывается через state.message
                    }
                }
            }
        }
    }

    private fun render(state: RouterConnectUiState) {
        binding.phaseText.text = when (val phase = state.phase) {
            Phase.Initializing -> "Проверяем разрешения и состояние Wi-Fi…"
            is Phase.PrerequisitesMissing -> "Не хватает условий для поиска"
            is Phase.Scanning -> when {
                phase.visibleCubes > 0 -> "Найдено кубов: ${phase.visibleCubes}"
                phase.visibleNetworks > 0 -> "Сетей видно: ${phase.visibleNetworks}, кубов пока нет"
                else -> getString(R.string.status_searching)
            }

            is Phase.ConnectingToRouter -> "Подключаемся к сети «${phase.ssid}»…"
            is Phase.DiscoveringCube -> "Ищем Куб №${phase.serial} в сети «${phase.ssid}»…"
            is Phase.VerifyingCube -> "Проверяем Куб ${phase.host}:${phase.port}…"
            is Phase.Ready -> "Куб №${phase.serial} готов (${phase.host}:${phase.port})"
        }

        binding.progress.visibility = when (state.phase) {
            is Phase.PrerequisitesMissing, is Phase.Ready -> View.GONE
            else -> View.VISIBLE
        }

        val message = state.message
        if (message == null) {
            binding.messageCard.visibility = View.GONE
        } else {
            binding.messageCard.visibility = View.VISIBLE
            binding.messageTitle.text = message.title
            binding.messageDetail.text = message.detail
            binding.messageAction.visibility =
                if (message.actionLabel != null) View.VISIBLE else View.GONE
            binding.messageAction.text = message.actionLabel
        }

        // В режиме фокуса список метролога показывает только целевой Куб, остальное — ниже.
        val focused = state.focusedItem
        val known = if (state.focusedSerial != null && focused != null) {
            listOf(focused)
        } else {
            state.items.filter { it.isKnown }
        }
        knownAdapter.submitList(known)

        val others = if (state.focusedSerial != null) {
            state.items.filterNot { it.isFocused }
        } else {
            state.items.filterNot { it.isKnown }
        }
        binding.othersHeader.visibility = if (others.isEmpty()) View.GONE else View.VISIBLE
        binding.othersList.visibility = if (others.isEmpty()) View.GONE else View.VISIBLE
        binding.knownHeader.text = if (state.focusedSerial != null) {
            "Ваш Куб (из сценария поверки)"
        } else {
            getString(R.string.section_known)
        }
        binding.othersHeader.text = if (state.focusedSerial != null) {
            "Другие устройства"
        } else {
            getString(R.string.section_others)
        }
        othersAdapter.submitList(others)

        // Полный список видимых сетей. Кнопка показывается всегда, когда эфир просканирован:
        // это ответ на вопрос «почему нужной сети нет рядом».
        val networks = state.visibleNetworks
        binding.toggleNetworks.visibility = if (networks.isEmpty()) View.GONE else View.VISIBLE
        binding.toggleNetworks.text = if (state.allNetworksExpanded) {
            getString(R.string.hide_all_networks) + " (${networks.size})"
        } else {
            getString(R.string.show_all_networks) + " (${networks.size})"
        }
        binding.networksList.visibility =
            if (state.allNetworksExpanded && networks.isNotEmpty()) View.VISIBLE else View.GONE
        networksAdapter.submitList(if (state.allNetworksExpanded) networks else emptyList())
    }

    /**
     * Открыть настройки Wi-Fi.
     *
     * На Android 10+ используем Settings.Panel — компактную панель, а не полный экран настроек.
     * Это мелочь, но именно она отличает «аккуратный UX в полях» от «выкинуло в дебри настроек».
     */
    private fun openWifiSettings() {
        val panelIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        runCatching { startActivity(panelIntent) }
            .onFailure { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
    }

    private fun openLocationSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onStart()
    }

    override fun onStop() {
        super.onStop()
        // Останавливаем автопоиск и освобождаем ресурсы (MulticastLock, привязку процесса,
        // NetworkCallback). Именно здесь закрывается «залипший» сценарий: ушли с экрана —
        // приложение больше не держит трафик в сети без интернета.
        viewModel.onStop()
    }

    /** Собрать ViewModel вручную: так видно, из чего состоит способ 3. */
    private fun createViewModel(): RouterConnectViewModel {
        val discovery: CubeDiscovery = if (intent.getBooleanExtra(EXTRA_USE_FAKE, false)) {
            FakeCubeDiscovery.demo(host = intent.getStringExtra(EXTRA_FAKE_HOST) ?: "10.0.2.2")
        } else {
            CompositeCubeDiscovery(
                listOf(
                    NsdCubeDiscovery(this, binder),
                    UdpBroadcastCubeDiscovery(binder),
                ),
            )
        }
        val repository = (application as CubeApp).cubeRepository
        val scanner = WifiScanner(this)
        val strategy = RouterClientStrategy(
            context = this,
            binder = binder,
            scanner = scanner,
            connector = WifiConnector(this, binder),
            discovery = discovery,
            apiClient = CubeApiClient(binder),
            repository = repository,
        )
        // discovery передаётся в конструктор: ViewModel не может существовать без источника
        // обнаружения, поэтому «окна», в котором его ещё нет, не бывает.
        return RouterConnectViewModel(application, strategy, binder, discovery, scanner)
    }

    companion object {
        /** Серийник Куба, известный из поверки. */
        const val EXTRA_SERIAL = "extra_serial"

        /** Демонстрационный режим: эмулятор Куба вместо реального поиска. */
        const val EXTRA_USE_FAKE = "extra_use_fake"

        const val EXTRA_FAKE_HOST = "extra_fake_host"
    }
}
