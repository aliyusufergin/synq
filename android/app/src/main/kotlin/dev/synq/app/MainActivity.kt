package dev.synq.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import dev.synq.link.Pairing
import dev.synq.protocol.PairingUri
import kotlin.concurrent.thread

/** Pairing, connection status, setup steps and settings. */
class MainActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var statusDot: View
    private lateinit var status: TextView
    private lateinit var statusDetail: TextView
    private lateinit var pairButtons: LinearLayout
    private lateinit var setupCard: LinearLayout
    private lateinit var setupNotifs: LinearLayout
    private lateinit var setupBattery: LinearLayout
    private lateinit var sendCard: LinearLayout
    private lateinit var settingsCard: LinearLayout
    private lateinit var sensitive: Switch
    private lateinit var manualDetail: TextView
    private lateinit var unpairTitle: TextView
    private val onState = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        window.statusBarColor = ui.background
        window.navigationBarColor = ui.background
        setContentView(buildScreen())
        requestPermissionsOnce()
        if (Store(this).host != null) SynqService.start(this)
        handlePairExtra(intent)
    }

    private fun buildScreen(): View {
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) }, ui.dp(44), ui.dp(44))
            addView(ui.body("synq", 28f).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(ui.dp(12), 0, 0, 0)
            })
        }

        statusDot = ui.dot(ui.secondary)
        status = ui.body(size = 20f)
        statusDetail = ui.body(color = ui.secondary)
        pairButtons = ui.column(8).apply {
            addView(ui.button("Scan pairing code", primary = true) { startActivityForResult(Intent(this@MainActivity, ScanActivity::class.java), SCAN) })
            addView(ui.button("Paste pairing link") { pasteLink() })
        }
        val statusCard = ui.card().apply {
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(statusDot, LinearLayout.LayoutParams(ui.dp(10), ui.dp(10)).apply { marginEnd = ui.dp(12) })
                addView(status)
            })
            addView(statusDetail)
            addView(pairButtons)
        }

        fun step(title: String, detail: TextView, action: String, onClick: () -> Unit) = ui.column(8).apply {
            addView(ui.body(title, 16f))
            addView(detail.apply { textSize = 14f; setTextColor(ui.secondary) })
            addView(ui.button(action, primary = true, onClick = onClick), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        setupNotifs = step(
            "Notification access",
            ui.body("Shows your phone's notifications on the Mac. If the switch is greyed out, open synq's app settings, tap ⋮ and choose \"Allow restricted settings\" first."),
            "Allow",
        ) { openNotificationAccess() }
        setupBattery = step(
            "Run in the background",
            ui.body("Keeps the connection while the screen is off."),
            "Allow",
        ) { requestBatteryExemption() }
        setupCard = ui.card().apply {
            addView(ui.heading("FINISH SETUP"))
            addView(setupNotifs)
            addView(setupBattery)
        }

        sendCard = ui.card().apply {
            addView(ui.heading("SEND TO YOUR MAC"))
            addView(ui.body("• Share → synq: send to Mac, from any app: files, links, text.\n" +
                "• Quick Settings tile \"Send clipboard\" (add it with the pencil in Quick Settings).\n" +
                "• \"Send to Mac\" in the text selection menu.\n" +
                "Text you copy on the Mac arrives here by itself.", 14f, ui.secondary))
        }

        sensitive = Switch(this).apply {
            text = "Hide Mac text from keyboard suggestions"
            textSize = 16f
            setTextColor(ui.text)
            minHeight = ui.dp(48)
            isChecked = Store(this@MainActivity).sensitiveClips
            setOnCheckedChangeListener { _, on -> Store(this@MainActivity).sensitiveClips = on }
        }
        val sensitiveNote = ui.body("Keyboards like Gboard won't suggest or keep text copied on the Mac.", 14f, ui.secondary)
        manualDetail = ui.body()
        unpairTitle = TextView(this)
        settingsCard = ui.card().apply {
            addView(ui.heading("SETTINGS"))
            if (Build.VERSION.SDK_INT >= 33) { addView(sensitive); addView(sensitiveNote) }
            addView(ui.row("Mac address over VPN", manualDetail) { editManualAddress() })
            // The phone maker's own battery manager can't be read; its steps stay reachable here.
            VENDOR_STEPS[Build.MANUFACTURER.lowercase()]?.let { steps ->
                addView(ui.row("Stay connected with the screen off", ui.body(steps)) { openAppSettings() })
            }
            addView(ui.row("Unpair", unpairTitle, ui.danger) { confirmUnpair() })
        }

        val content = ui.column(16).apply {
            setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(24))
            for (v in listOf(header, statusCard, setupCard, sendCard, settingsCard)) addView(v, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        return ScrollView(this).apply {
            setBackgroundColor(ui.background)
            addView(content)
            // Edge to edge (Android 15+): keep clear of the status and navigation bars.
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePairExtra(intent)
    }

    /**
     * `adb shell am start -n dev.synq.app/.MainActivity --es pair '<uri>'`, for testing. Still
     * asks the user, and only while no Mac is paired: another app must not be able to offer a
     * replacement pairing.
     */
    private fun handlePairExtra(intent: Intent?) {
        val text = intent?.getStringExtra("pair") ?: return
        intent.removeExtra("pair")
        if (Store(this).host == null) confirmPair(text)
    }

    override fun onStart() {
        super.onStart()
        LinkState.observe(onState)
    }

    override fun onStop() {
        LinkState.forget(onState)
        super.onStop()
    }

    private fun render() {
        val host = Store(this).host
        val connected = host != null && LinkState.connected
        status.text = if (host == null) "Not paired" else LinkState.text
        statusDot.background.setTint(when {
            connected -> ui.ok
            host != null && LinkState.text.startsWith("Connecting") -> ui.waiting
            else -> ui.secondary
        })
        statusDetail.text = if (host == null) "On your Mac, open the synq menu and choose \"Pair a Phone…\", then scan the code." else ""
        statusDetail.visibility = if (host == null) View.VISIBLE else View.GONE
        pairButtons.visibility = if (host == null) View.VISIBLE else View.GONE
        sendCard.visibility = if (host != null) View.VISIBLE else View.GONE
        settingsCard.visibility = sendCard.visibility
        manualDetail.text = Store(this).manualAddress ?: "Not set. Add the Mac's VPN IP (e.g. Tailscale) to connect away from home."
        unpairTitle.text = host?.name.orEmpty()
        renderSetup(host != null)
    }

    /** What the phone still needs, so notifications reach the Mac and the connection lasts with the screen off. */
    private fun renderSetup(paired: Boolean) {
        val exempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val notifs = NotifListener.hasAccess(this)
        setupNotifs.visibility = if (!notifs) View.VISIBLE else View.GONE
        setupBattery.visibility = if (!exempt) View.VISIBLE else View.GONE
        setupCard.visibility = if (paired && (!notifs || !exempt)) View.VISIBLE else View.GONE
    }

    private fun openNotificationAccess() {
        val me = android.content.ComponentName(this, NotifListener::class.java)
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, me.flattenToString())
        startActivity(if (Build.VERSION.SDK_INT >= 30) detail else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    @android.annotation.SuppressLint("BatteryLife")  // synq's whole job is a persistent connection
    private fun requestBatteryExemption() {
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", packageName, null)))
    }

    private fun requestPermissionsOnce() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), PERMISSIONS)
    }

    @Deprecated("Activity result API without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SCAN && resultCode == RESULT_OK) data?.getStringExtra(ScanActivity.EXTRA_TEXT)?.let { confirmPair(it) }
    }

    private fun pasteLink() {
        val text = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) toastDialog("The clipboard is empty. On the Mac, click \"Copy Pairing Link\" and send it to the phone.")
        else confirmPair(text.trim())
    }

    /** Pairing sends this phone's data to whoever the code points at, so the user confirms it. */
    private fun confirmPair(text: String) {
        val uri = try { PairingUri.parse(text) } catch (e: PairingUri.ParseException) {
            return toastDialog(if (e.kind == PairingUri.ParseException.Kind.UNSUPPORTED) "This code is from a newer synq version. Update synq on the phone." else "This is not a synq pairing code.")
        }
        AlertDialog.Builder(this)
            .setTitle("Pair with ${uri.name ?: "this Mac"}?")
            .setMessage("Address: ${uri.hosts.joinToString()}\nKey: ${uri.fingerprint}")
            .setPositiveButton("Pair") { _, _ -> pair(uri) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pair(uri: PairingUri) {
        status.text = "Pairing…"
        pairButtons.visibility = View.GONE
        val name = Store.deviceName(this)
        thread {
            val result = runCatching { Pairing.pair(uri, DeviceKey.load(), name) }
            runOnUiThread {
                result.onSuccess { host ->
                    Store(this).host = host
                    SynqService.start(this)
                    render()
                }.onFailure { e ->
                    render()
                    toastDialog("Pairing failed: ${e.message}\n\nIs the pairing window still open on the Mac, and are both on the same network?")
                }
            }
        }
    }

    private fun confirmUnpair() {
        val host = Store(this).host ?: return
        AlertDialog.Builder(this)
            .setTitle("Unpair ${host.name}?")
            .setMessage("To connect again you will need to pair with a new code.")
            .setPositiveButton("Unpair") { _, _ ->
                Store(this).updateHost { null }
                SynqService.stop(this)
                LinkState.set("Not paired", false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** For reaching the Mac away from home through the user's own VPN; discovery can't find it there. */
    private fun editManualAddress() {
        val input = android.widget.EditText(this).apply {
            hint = "100.x.y.z"
            setText(Store(this@MainActivity).manualAddress.orEmpty())
            isSingleLine = true
        }
        AlertDialog.Builder(this)
            .setTitle("Mac address over VPN")
            .setMessage("The Mac's address in your VPN, such as its Tailscale IP. synq also tries it when the Mac isn't on the same Wi-Fi.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty() && SynqService.parseAddress(text, 47474) == null) return@setPositiveButton toastDialog("Enter an IP address, such as 100.101.102.103")
                Store(this).manualAddress = text
                render()
                SynqService.start(this)
            }
            .setNeutralButton("Remove") { _, _ -> Store(this).manualAddress = null; render() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toastDialog(msg: String) {
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("OK", null).show()
    }

    companion object {
        /** Vendor battery managers that stop background apps despite the Android exemption. */
        private val VENDOR_STEPS = mapOf(
            "realme" to "In synq's app settings open \"Battery usage\" and turn on \"Allow background activity\" (and \"Allow auto launch\" if your version has it).",
            "oppo" to "In synq's app settings open \"Battery usage\" and turn on \"Allow auto launch\" and \"Allow background activity\".",
            "oneplus" to "In synq's app settings open \"Battery usage\" and turn on \"Allow auto launch\" and \"Allow background activity\".",
            "xiaomi" to "In synq's app settings turn on \"Autostart\" and set \"Battery saver\" to \"No restrictions\".",
            "samsung" to "In synq's app settings open \"Battery\" and choose \"Unrestricted\".",
        )
        private const val SCAN = 1
        private const val PERMISSIONS = 2
    }
}
