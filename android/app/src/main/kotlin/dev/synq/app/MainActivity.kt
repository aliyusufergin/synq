package dev.synq.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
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
    private val onState = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { textSize = 20f; setPadding(0, 0, 0, 32) }
        scan = Button(this).apply { text = "Scan pairing code"; setOnClickListener { startActivityForResult(Intent(this@MainActivity, ScanActivity::class.java), SCAN) } }
        paste = Button(this).apply { text = "Paste pairing link"; setOnClickListener { pasteLink() } }
        unpair = Button(this).apply { text = "Unpair"; setOnClickListener { confirmUnpair() } }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
            addView(TextView(context).apply { text = "synq"; textSize = 32f; setPadding(0, 0, 0, 24) })
            for (v in listOf(status, scan, paste, unpair)) addView(v, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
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
                Store(this).host = null
                SynqService.stop(this)
                LinkState.set("Not paired", false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toastDialog(msg: String) {
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton("OK", null).show()
    }

    companion object {
        private const val SCAN = 1
        private const val PERMISSIONS = 2
    }
}
