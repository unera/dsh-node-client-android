package ru.uvw.dshnc

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import ru.uvw.dshnc.api.NodeApi
import ru.uvw.dshnc.logic.WatchAction
import ru.uvw.dshnc.logic.Watchdog
import ru.uvw.dshnc.service.Heartbeat
import ru.uvw.dshnc.service.NodeService
import ru.uvw.dshnc.store.TokenStore
import java.util.UUID

/**
 * The node's main screen.
 *
 * On top a panel with the menu, below it one big toggle: on — the node works and pings,
 * off — there is no network activity at all, the app only lets one go into the settings
 * and prepare the connection.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var store: TokenStore
    private lateinit var status: TextView
    private lateinit var counters: TextView
    private lateinit var toggle: TextView
    private lateinit var details: TextView
    private lateinit var linkRow: LinearLayout
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    /** Один запрос к GitHub за одно открытие экрана, и один вопрос об установке. */
    private var updateCheckStarted = false
    private var updateAsked = false

    /** The scan result: the contents of the QR code — the same link as from the admin panel. */
    private val scanner = registerForActivityResult(
        com.journeyapps.barcodescanner.ScanContract(),
    ) { result ->
        val text = result.contents
        if (!text.isNullOrBlank()) pair(text.trim()) else status.text = getString(R.string.menu_scan_cancelled)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = TokenStore(this)
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            CrashLog.write(this, error)
            android.os.Process.killProcess(android.os.Process.myPid())
        }

        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#141414"))
        }

        // the panel: the title and the way into the menu
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.title)
                textSize = 18f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(this@MainActivity).apply {
                text = "⋮"
                textSize = 26f
                setPadding(pad, 0, 0, 0)
                setOnClickListener {
                    try {
                        startActivity(Intent(this@MainActivity, MenuActivity::class.java))
                    } catch (error: Throwable) {
                        status.text = "меню: ${error.message}"
                    }
                }
            })
        })

        counters = TextView(this).apply {
            textSize = 32f
            gravity = Gravity.CENTER
            setPadding(0, pad * 2, 0, pad)
        }
        root.addView(counters)

        toggle = TextView(this).apply {
            isClickable = true
            isFocusable = true
            textSize = 44f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(pad * 6, pad * 6).apply { gravity = Gravity.CENTER_HORIZONTAL }
            setOnClickListener {
                    try {
                        applyEnabled(!store.enabled)
                    } catch (error: Throwable) {
                        status.text = "переключатель: ${error.message}"
                    }
                }
        }
        root.addView(toggle)

        // the status block belongs right under the big button, as it always was: only the
        // microphone was meant to move to the bottom of the screen
        status = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            val gap = (24 * resources.displayMetrics.density).toInt()
            setPadding(0, gap, 0, pad)
        }
        root.addView(status)

        // what has been happening: commands, ping, delay, version
        details = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            alpha = 0.7f
        }
        root.addView(details)

        // until connected — scanning only: entering the link lives in the menu,
        // so that the main screen stays two buttons and a counter
        linkRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (store.token == null) View.VISIBLE else View.GONE
        }
        linkRow.addView(Ui.button(this, getString(R.string.menu_scan_qr)) { startScanner() })
        root.addView(linkRow)

        // whatever is left goes between the text and the microphone: the button stays pinned to
        // the bottom edge, the text stays where it belongs
        root.addView(android.view.View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        })

        val voiceSize = (80 * resources.displayMetrics.density).toInt()
        val voiceMargin = (16 * resources.displayMetrics.density).toInt()
        root.addView(TextView(this).apply {
            text = "🎤"
            textSize = 30f
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.voice_chat_title)
            layoutParams = LinearLayout.LayoutParams(voiceSize, voiceSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, voiceMargin, 0, voiceMargin)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20 * resources.displayMetrics.density
                setColor(Color.parseColor("#1f2937"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                try {
                    startActivity(Intent(this@MainActivity, VoiceChatActivity::class.java))
                } catch (error: Throwable) {
                    status.text = "голосовой чат: ${error.message}"
                }
            }
        })

        setContentView(root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (store.enabled) Heartbeat.schedule(this)
        // the service comes up by the same rule as everywhere else: a token to knock with, or a
        // uuid to ask for one. Without either there is nothing to start, and the screen shows
        // the scanner instead of pretending to connect.
        watchdog(store)
        startTicker()
    }

    /** Turning the node on and off: off means no network activity. */
    private fun applyEnabled (on: Boolean) {
        store.enabled = on
        if (on) {
            // a press on "on" is the one intent that revives a displaced node: the flag is
            // cleared here and nowhere else, because a timer waking the node up is not a
            // person — that is exactly how two instances ended up ping-ponging every ten
            // minutes, each reviving the one the other had displaced
            store.replaced = false
            // on means "come up if there is anything to come up with": a token, or a uuid to
            // ask for one; with neither there is only the scanner, and render() shows it
            watchdog(store)
        } else {
            Heartbeat.cancel(this)
            NodeService.stop(this)
        }
        render()
    }

    /**
     * The details line: only facts about the channel itself.
     *
     * Whether questions pop up over the screen used to be printed here as well, with a tap
     * that led into the system permission. That is a setting, not a property of the
     * connection, so it lives in the menu now, next to the other permissions.
     */
    private fun renderDetails () {
        val state = TokenStore(this)
        val now = System.currentTimeMillis()
        fun ago (at: Long): String = if (at <= 0L) "—" else "${(now - at) / 1000} с назад"
        details.text = listOf(
            "последняя команда: ${ago(state.heartbeat)}",
            "последний пинг: ${ago(state.lastPong)}" + (if (state.lastRtt > 0) " (${state.lastRtt} мс)" else ""),
            "версия: ${BuildConfig.VERSION_NAME}",
        ).joinToString("\n")
        details.setOnClickListener(null)
    }

    private fun render () {
        val on = store.enabled
        toggle.text = if (on) "❚❚" else "▶"
        toggle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (on) Color.parseColor("#22c55e") else Color.parseColor("#4b5563"))
        }
        renderLive()
    }

    /**
     * What changes on its own with time: the state word, the counter, the details, the scanner
     * button and the watchman.
     *
     * Called once a second, so it must not rebuild what does not change by itself — the toggle
     * stays in `render()`.
     */
    private fun renderLive () {
        val state = TokenStore(this)
        status.text = when {
            !state.enabled -> getString(R.string.status_off)
            state.connected -> getString(R.string.status_connected)
            // a request is waiting for a person: that is whose turn it is, and saying
            // "connecting" instead would look like a broken network for hours
            state.enrollPending -> getString(R.string.status_awaiting_approval)
            state.token == null -> getString(R.string.status_need_link)
            else -> getString(R.string.status_connecting)
        }
        // Without a token the node has nothing to knock with, and the way back in is a link
        // from the admin panel. The button belongs on the main screen: it used to live only in
        // the menu, and a node whose token was revoked looked like it had no way out at all.
        linkRow.visibility = if (state.token == null) View.VISIBLE else View.GONE
        counters.text = formatUptime(NodeService.uptime())
        renderDetails()
        watchdog(state)
    }

    /**
     * The watchman of the background service — asked every second while the screen is open.
     *
     * Two different failures need two different answers, and the rule that tells them apart
     * lives in `Watchdog` where it is covered by a test: a service that is not running has to be
     * started, a service that runs but has gone silent for far too long has to be restarted.
     * The second one is a guess, so it carries a cooldown — otherwise a phone without network
     * would be restarting the service every minute.
     */
    private fun watchdog (state: TokenStore) {
        val action = Watchdog.decide(
            enabled = state.enabled,
            // an address and an identity: a token, or a uuid to ask for one
            known = state.base != null && (state.token != null || state.deviceId != null),
            uptimeSeconds = NodeService.uptime(),
            connected = state.connected,
            silenceMs = if (state.heartbeat > 0) System.currentTimeMillis() - state.heartbeat else -1L,
            pingSeconds = state.pingInterval,
            stretchTimes = state.pingFactor,
            sinceRestartMs = if (state.watchdogAt > 0) System.currentTimeMillis() - state.watchdogAt else -1L,
        )
        when (action) {
            WatchAction.START -> NodeService.start(this)
            WatchAction.RESTART -> {
                state.watchdogAt = System.currentTimeMillis()
                runCatching { state.addEvent("watchdog", "служба молчит — перезапускаю") }
                NodeService.restart(this)
            }
            WatchAction.NONE -> {}
        }
    }

    private fun formatUptime (seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return String.format("%02d:%02d:%02d", h, m, s)
    }

    private fun startTicker () {
        ticker.postDelayed(object : Runnable {
            override fun run() {
                // the same words the toggle and the menu render: one state, one place it is read
                renderLive()
                ticker.postDelayed(this, 1000)
            }
        }, 1000)
    }

    /**
     * Ask whether to install the update that is already downloaded.
     *
     * The question returns on every visit to this screen until it is answered with «Установить»:
     * an update that was downloaded and then forgotten is how a phone stays on an old version.
     */
    private fun askInstallUpdate () {
        if (updateAsked) return
        val file = store.pendingUpdate(this) ?: run {
            // файл пропал (почистили данные, удалили вручную) — не обещаем то, чего нет
            if (store.pendingUpdateFile != null) {
                store.pendingUpdateVersion = null
                store.pendingUpdateFile = null
            }
            return
        }
        if (isFinishing || isDestroyed) return
        val version = store.pendingUpdateVersion ?: return
        if (!ru.uvw.dshnc.logic.Updater.newer(version, ru.uvw.dshnc.logic.Updater.currentVersion(this))) {
            // обновление уже установлено: вопрос больше не про что
            store.pendingUpdateVersion = null
            store.pendingUpdateFile = null
            return
        }
        updateAsked = true
        UpdateUi.offerInstall(
            this, version, file,
            onDecline = { status.text = "обновление $version ждёт: спрошу при следующем входе" },
            onStarted = { store.pendingUpdateVersion = null; store.pendingUpdateFile = null },
        )
    }

    /**
     * Look for a newer release by the schedule from the settings, in the background.
     *
     * Nothing is said while it runs: a check that fails (no network, GitHub down) is not news, and
     * saying it on every launch would train the person to ignore this screen. A downloaded
     * update, on the other hand, does speak.
     */
    private fun lookForUpdate () {
        if (updateCheckStarted) return
        updateCheckStarted = true
        if (!store.updateDue()) return
        if (store.pendingUpdate(this) != null) return
        store.lastUpdateCheck = System.currentTimeMillis()
        Thread {
            val outcome = ru.uvw.dshnc.logic.Updater.checkAndDownload(this)
            val version = outcome.version ?: return@Thread
            val file = outcome.file ?: return@Thread
            store.pendingUpdateVersion = version
            store.pendingUpdateFile = file.name
            runOnUiThread {
                updateAsked = false
                askInstallUpdate()
            }
        }.apply { isDaemon = true }.start()
    }

    /** Camera: the permission is requested at the moment of the press. */
    private fun startScanner () {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 7)
            return
        }
        val options = com.journeyapps.barcodescanner.ScanOptions()
            .setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
            .setPrompt(getString(R.string.menu_scan_hint))
            .setBeepEnabled(false)
            .setOrientationLocked(false)
        scanner.launch(options)
    }

    override fun onRequestPermissionsResult (requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startScanner()
            else status.text = getString(R.string.menu_scan_no_camera)
        }
    }

    /** Connecting by a link from the admin panel: an exchange of the code for a token. */
    private fun pair (raw: String) {
        val parsed = ru.uvw.dshnc.logic.LinkParser.parse(raw)
        if (parsed == null) {
            status.text = getString(R.string.status_bad_link)
            return
        }
        val base = parsed.base
        val code = parsed.code
        status.text = getString(R.string.status_connecting)
        Thread {
            try {
                val answer = NodeApi(base).pair(code, deviceId(), deviceName())
                val token = answer.optString("token")
                if (token.isBlank()) throw IllegalStateException(getString(R.string.status_no_token))
                store.base = base
                store.token = token
                // the name typed on the "Наименование" screen is the person's word about this
                // phone: pairing is not a reason to put the model name back over it
                store.name = deviceName()
                store.enabled = true
                // a fresh pairing is a person connecting this node: the old "displaced" mark
                // belongs to a previous life and would otherwise keep the new token silent
                store.replaced = false
                runOnUiThread {
                    linkRow.visibility = View.GONE
                    NodeService.start(this)
                    render()
                }
            } catch (error: Throwable) {
                runOnUiThread { status.text = error.message ?: getString(R.string.status_disconnected) }
            }
        }.start()
    }

    private fun deviceId (): String {
        store.deviceId?.let { return it }
        return UUID.randomUUID().toString().also { store.deviceId = it }
    }

    /**
     * The name this node goes by: what the person typed on the "Наименование" screen wins, the
     * phone model is only the default. The name sent at pairing or enrollment is the local one —
     * the server's copy changes only when the person presses "отправить на сервер".
     */
    private fun deviceName (): String = ru.uvw.dshnc.logic.Naming.localName(store.name, Build.MODEL)

    override fun onResume() {
        super.onResume()
        // they connected through the menu — the service has to come up without the manual
        // toggle; the watchman starts it when the loop is not running at all, and the screen
        // brings the scanner back when there is no token to knock with. `render()` does both.
        render()
        // скачанное обновление спрашивается при каждом входе: «Позже» откладывает вопрос, а не
        // отменяет его — иначе телефон quietly остаётся на старой версии месяцами
        updateAsked = false
        askInstallUpdate()
        lookForUpdate()
    }

    override fun onPause() {
        super.onPause()
        store.addEvent("app-фон")
    }

    override fun onDestroy() {
        ticker.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
