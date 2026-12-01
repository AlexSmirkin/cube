package com.metrolog.cube.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.metrolog.cube.databinding.ActivityMainBinding
import com.metrolog.cube.ui.mode3.RouterConnectActivity

/**
 * Точка входа: выбор способа подключения.
 *
 * Способы 1 и 2 здесь — заглушки: по условию задания они уже реализованы в основном приложении,
 * а моя задача — не сломать их и добавить третий. Экран показывает это разделение явно.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.buttonMode3.setOnClickListener {
            startActivity(
                Intent(this, RouterConnectActivity::class.java).apply {
                    // Пробрасываем серийник, если он пришёл из сценария поверки.
                    // В реальном приложении экран открывается ИЗ карточки поверки, и серийник
                    // уже известен — тогда способ 3 работает в режиме фокуса: показывает один
                    // нужный Куб и подключается к нему сам, без выбора из списка.
                    intent.getStringExtra(RouterConnectActivity.EXTRA_SERIAL)?.let {
                        putExtra(RouterConnectActivity.EXTRA_SERIAL, it)
                    }
                    // Отладочный флаг стенда (эмулятор Куба вместо реального поиска).
                    if (intent.getBooleanExtra(RouterConnectActivity.EXTRA_USE_FAKE, false)) {
                        putExtra(RouterConnectActivity.EXTRA_USE_FAKE, true)
                    }
                },
            )
        }
        binding.buttonMode1.setOnClickListener {
            binding.modeInfo.text = getString(com.metrolog.cube.R.string.mode_stub_note)
        }
        binding.buttonMode2.setOnClickListener {
            binding.modeInfo.text = getString(com.metrolog.cube.R.string.mode_stub_note)
        }
    }
}
