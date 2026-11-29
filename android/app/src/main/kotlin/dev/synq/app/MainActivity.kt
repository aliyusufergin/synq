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
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import dev.synq.link.Pairing
import dev.synq.protocol.PairingUri
import kotlin.concurrent.thread

/** Pairing and connection status. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var scan: Button
    private lateinit var paste: Button
    private lateinit var unpair: Button
    private lateinit var setup: TextView
    private lateinit var battery: Button
    private lateinit var appSettings: Button
    private lateinit var sensitive: Switch
    private lateinit var notifAccess: Button
    private lateinit var manual: Button
    private val onState = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 20f; setPadding(0, 0, 0, 32) }
        scan = Button(this).apply { text = "Scan pairing code"; setOnClickListener { startActivityForResult(Intent(this@MainActivity, ScanActivity::class.java), SCAN) } }
        paste = Button(this).apply { text = "Paste pairing link"; setOnClickListener { pasteLink() } }
        unpair = Button(this).apply { text = "Unpair"; setOnClickListener { confirmUnpair() } }
        setup = TextView(this).apply { textSize = 16f; setPadding(0, 48, 0, 16) }
        battery = Button(this).apply { text = "Allow synq to run in the background"; setOnClickListener { requestBatteryExemption() } }
        appSettings = Button(this).apply {
            text = "Open synq's app settings"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        }
        notifAccess = Button(this).apply {
            text = "Allow notification access"
            setOnClickListener {
                val me = android.content.ComponentName(this@MainActivity, NotifListener::class.java)
                val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, me.flattenToString())
                startActivity(if (Build.VERSION.SDK_INT >= 30) detail else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
        manual = Button(this).apply { setOnClickListener { editManualAddress() } }
        sensitive = Switch(this).apply {
            text = "Hide text from the Mac from the keyboard's clipboard suggestions and history"
            isChecked = Store(this@MainActivity).sensitiveClips
            setPadding(0, 24, 0, 24)
            setOnCheckedChangeListener { _, on -> Store(this@MainActivity).sensitiveClips = on }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            addView(TextView(context).apply { text = "synq"; textSize = 32f; setPadding(0, 0, 0, 24) })
            for (v in listOf(status, scan, paste, unpair, manual, sensitive, setup, notifAccess, battery, appSettings)) addView(v, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        requestPermissionsOnce()
        if (Store(this).host != null) SynqService.start(this)
        handlePairExtra(intent)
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
        status.text = if (host == null) "Not paired.\nOn your Mac, choose \"Pair a Phone…\" in the synq menu." else LinkState.text
        scan.visibility = if (host == null) Button.VISIBLE else Button.GONE
        paste.visibility = scan.visibility
        unpair.visibility = if (host == null) Button.GONE else Button.VISIBLE
        if (host != null) unpair.text = "Unpair ${host.name}"
        manual.visibility = if (host != null) Button.VISIBLE else Button.GONE
        manual.text = Store(this).manualAddress?.let { "Mac address over VPN: $it" } ?: "Add the Mac's VPN address (e.g. Tailscale)"
        sensitive.visibility = if (host != null && Build.VERSION.SDK_INT >= 33) Switch.VISIBLE else Switch.GONE
        renderSetup(host != null)
    }

    /** What the phone needs so the connection lasts with the screen off (route item 3). */
    private fun renderSetup(paired: Boolean) {
        val exempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val vendor = VENDOR_STEPS[Build.MANUFACTURER.lowercase()]
        val notifs = NotifListener.hasAccess(this)
        setup.visibility = if (paired && (!exempt || vendor != null || !notifs)) TextView.VISIBLE else TextView.GONE
        notifAccess.visibility = if (paired && !notifs) Button.VISIBLE else Button.GONE
        battery.visibility = if (paired && !exempt) Button.VISIBLE else Button.GONE
        // Also where "Allow restricted settings" lives (⋮ menu) for notification access.
        appSettings.visibility = if (paired && (vendor != null || !notifs)) Button.VISIBLE else Button.GONE
        setup.text = buildString {
            if (!notifs) {
                append("To show your notifications on the Mac:\n")
                append("• Allow notification access. If its switch is greyed out, open synq's app settings, tap ⋮ and choose \"Allow restricted settings\" first.\n\n")
            }
            if (exempt && vendor == null) return@buildString
            append("To stay connected with the screen off:\n")
            append(if (exempt) "✓ Runs in the background\n" else "• Allow synq to run in the background (battery optimization)\n")
            if (vendor != null) append("• ").append(vendor)
        }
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
            "realme" to "realme: in synq's app settings open \"Battery usage\" and turn on \"Allow background activity\" (and \"Allow auto launch\" if your version has it).",
            "oppo" to "OPPO: in synq's app settings open \"Battery usage\" and turn on \"Allow auto launch\" and \"Allow background activity\".",
            "oneplus" to "OnePlus: in synq's app settings open \"Battery usage\" and turn on \"Allow auto launch\" and \"Allow background activity\".",
            "xiaomi" to "Xiaomi: in synq's app settings turn on \"Autostart\" and set \"Battery saver\" to \"No restrictions\".",
            "samsung" to "Samsung: in synq's app settings open \"Battery\" and choose \"Unrestricted\".",
        )
        private const val SCAN = 1
        private const val PERMISSIONS = 2
    }
}
