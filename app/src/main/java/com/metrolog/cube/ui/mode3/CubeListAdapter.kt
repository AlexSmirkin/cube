package com.metrolog.cube.ui.mode3

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.metrolog.cube.R
import com.metrolog.cube.databinding.ItemCubeBinding

/**
 * Список Кубов со цветовой индикацией состояния.
 *
 * Каждому состоянию — свой цвет и своя подпись (подпись формируется в [StateMapping], здесь только
 * визуализация). Разделение важно: тесты проверяют логику состояний, не поднимая UI.
 */
class CubeListAdapter(
    private val onConnect: (CubeListItem) -> Unit,
) : ListAdapter<CubeListItem, CubeListAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemCubeBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding, onConnect)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    class Holder(
        private val binding: ItemCubeBinding,
        private val onConnect: (CubeListItem) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: CubeListItem) {
            val context = binding.root.context
            binding.itemTitle.text = item.title
            binding.itemSubtitle.text = item.subtitle
            binding.itemFocused.visibility = if (item.isFocused) View.VISIBLE else View.GONE

            val colorRes = colorFor(item.state)
            binding.stateBar.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(context, colorRes))

            // Кнопка активна только там, где действие осмысленно: нельзя «подключиться» к Кубу,
            // которого нет. Это часть требования про «залипшие» состояния выбора.
            val actionable = item.state is CubeListItemState.NetworkVisible ||
                item.state is CubeListItemState.Unreachable
            binding.itemAction.isEnabled = actionable
            binding.root.isEnabled = actionable
            binding.itemAction.text = when (item.state) {
                is CubeListItemState.Unreachable -> "Повторить"
                is CubeListItemState.ConnectedValid,
                is CubeListItemState.CalibrationExpired,
                -> "Открыть"

                else -> "Подключить"
            }

            binding.itemAction.setOnClickListener { onConnect(item) }
            binding.root.setOnClickListener { if (actionable) onConnect(item) }
        }

        private fun colorFor(state: CubeListItemState): Int = when (state) {
            CubeListItemState.NotFound -> R.color.state_unknown
            CubeListItemState.NetworkVisible -> R.color.state_visible
            CubeListItemState.Connecting,
            CubeListItemState.WaitingForAnnounce,
            is CubeListItemState.Verifying,
            -> R.color.state_busy

            is CubeListItemState.ConnectedValid -> R.color.state_ok
            is CubeListItemState.CalibrationExpired -> R.color.state_warning
            is CubeListItemState.AlienCube -> R.color.state_error
            is CubeListItemState.Unreachable -> R.color.state_error
            is CubeListItemState.Failed -> R.color.state_error
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<CubeListItem>() {
            override fun areItemsTheSame(oldItem: CubeListItem, newItem: CubeListItem): Boolean =
                oldItem.key == newItem.key

            override fun areContentsTheSame(oldItem: CubeListItem, newItem: CubeListItem): Boolean =
                oldItem == newItem
        }
    }
}
