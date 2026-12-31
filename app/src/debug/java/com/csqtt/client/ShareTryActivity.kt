package com.csqtt.client

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Plain buttons over [ShareManager], for the phone runs of card p3-share-helper. In no release build. */
class ShareTryActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var said = ""

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(32, 32, 32, 32)
        }
        val state = TextView(this).apply { setTextIsSelectable(true) }
        list.addView(state)
        fun button(text: String, action: suspend () -> Unit) = list.addView(
            Button(this).apply {
                this.text = text
                setOnClickListener {
                    scope.launch { runCatching { action() }.onFailure { said = "ошибка: $it" } }
                }
            },
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        button("1. Разрешения") { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS, ShareManager.LOCAL_NETWORK), 1) }
        button("2. Настройки разработчика") {
            startActivity(SharePairing.debuggingSettings())
        }
        button("2а. Сразу «Отладка по Wi-Fi»") {
            startActivity(
                Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES").setPackage("com.android.settings").putExtra(
                    Intent.EXTRA_COMPONENT_NAME,
                    ComponentName("com.android.settings", "com.android.settings.development.qstile.DevelopmentTiles\$WirelessDebugging"),
                ),
            )
        }
        button("3. Код: ждать окно") { SharePairing.begin(this, paired = false) }
        button("4. Запустить помощника") { said = "помощник: ${ShareManager.wakeHelper()?.log ?: "работает"}" }
        button("5. Проба без VPN") { ShareManager.tryPhone() }
        button("6. Раздать") { ShareManager.on() }
        button("7. Остановить") { ShareManager.off() }
        button("Стенд: вместо VPN и ядра") {
            TunnelManager.running.value = true
            // reads nothing of the guests' packets, but keeps the network's descriptor and the connection, as the core does
            kotlin.concurrent.thread(isDaemon = true) {
                val server = android.net.LocalServerSocket(ShareLink.SOCKET)
                while (true) server.accept().let { core ->
                    kotlin.concurrent.thread(isDaemon = true) {
                        core.inputStream.read(ByteArray(64))
                        val network = core.ancillaryFileDescriptors.orEmpty()
                        core.outputStream.write(1)
                        core.inputStream.read()
                        network.forEach { android.system.Os.close(it) }
                        core.close()
                    }
                }
            }
        }
        button("Точка доступа телефона") {
            startActivity(Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"))
        }
        button("Убить csqtt (раздача должна погаснуть)") { android.os.Process.killProcess(android.os.Process.myPid()) }
        button("Выключить функцию совсем") { ShareManager.enable(false) }
        button("Включить функцию") { ShareManager.enable(true) }
        setContentView(ScrollView(this).apply { addView(list) })
        scope.launch {
            while (isActive) {
                val now = "${ShareManager.state.value}\nкод: ${SharePairing.state.value}\nне хватает: ${ShareManager.missing() ?: "ничего"}\n$said"
                // set only when new: a page that redraws all the time cannot be read by uiautomator
                if (state.text.toString() != now) state.text = now
                delay(500)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
