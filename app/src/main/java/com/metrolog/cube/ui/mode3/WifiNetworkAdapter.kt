package com.metrolog.cube.ui.mode3

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.metrolog.cube.R
import com.metrolog.cube.databinding.ItemWifiNetworkBinding

/**
 * Список ВСЕХ видимых Wi-Fi сетей.
 *
 * Показывает не только сети Куба, но и соседние: метрологу важно видеть, что эфир вообще есть,
 * и понимать, почему нужной сети рядом нет (роутер выключен / Куб ещё не настроен / мы не там).
 * Сети Куба при этом подсвечены отдельно.
 */
class WifiNetworkAdapter : ListAdapter<VisibleNetwork, WifiNetworkAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemWifiNetworkBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    class Holder(private val binding: ItemWifiNetworkBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(network: VisibleNetwork) {
            val context = binding.root.context
            binding.networkSsid.text = network.ssid

            // Подпись собирается из признаков, важных в полях.
            // level приходит в dBm (например, -64), это НЕ проценты: переводим в понятную шкалу.
            val parts = mutableListOf<String>()
            parts += "сигнал ${signalPercent(network.level)}%"
            parts += if (network.secured) "защищена" else "открытая"
            if (network.isCurrent) parts += "текущая сеть"
            network.matchedCube?.let { cube ->
                parts += "сеть Куба №${cube.serialNumber}"
            }
            binding.networkSubtitle.text = parts.joinToString(" · ")

            val colorRes = when {
                network.isCubeNetwork -> R.color.state_ok
                network.isCurrent -> R.color.state_visible
                network.level > 60 -> R.color.state_visible
                else -> R.color.state_unknown
            }
            binding.networkLevelBar.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(context, colorRes))

            binding.networkBadge.text = when {
                network.matchedCube != null -> "КУБ"
                network.isCurrent -> "СЕЙЧАС"
                else -> ""
            }
        }

        /**
         * Перевод dBm в проценты.
         *
         * `ScanResult.level` — уровень сигнала в dBm (отрицательное число: -30 отлично, -90 еле
         * ловится). Показывать его как «-64%» нельзя, поэтому раскладываем типичный диапазон
         * Wi-Fi (-100…-50 dBm) в 0…100 %.
         */
        private fun signalPercent(dbm: Int): Int {
            val clamped = dbm.coerceIn(MIN_DBM, MAX_DBM)
            return ((clamped - MIN_DBM) * 100) / (MAX_DBM - MIN_DBM)
        }
    }

    private companion object {
        const val MIN_DBM = -100
        const val MAX_DBM = -50
        val DIFF = object : DiffUtil.ItemCallback<VisibleNetwork>() {
            override fun areItemsTheSame(oldItem: VisibleNetwork, newItem: VisibleNetwork): Boolean =
                oldItem.ssid == newItem.ssid

            override fun areContentsTheSame(oldItem: VisibleNetwork, newItem: VisibleNetwork): Boolean =
                oldItem == newItem
        }
    }
}
