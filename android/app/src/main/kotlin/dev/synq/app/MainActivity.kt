package dev.synq.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.synq.link.Pairing
import dev.synq.protocol.PairingUri
import kotlin.concurrent.thread

/**
 * synq's one screen: the link to the Mac, the two permissions it needs, what it does and its
 * settings; pairing while no Mac is paired.
 */
class MainActivity : Activity() {
    private lateinit var ui: Ui
    private val main = Handler(Looper.getMainLooper())
    private val rerender = Runnable { render() }
    private val onState = { render() }

    /** Under the title: how the session runs ("On your local network · Encrypted") or "Retrying…". */
    private lateinit var routeLine: View
    private lateinit var routeIcon: android.widget.ImageView
    private lateinit var routeText: TextView
    private lateinit var lockPart: View
    private lateinit var dots: DotMatrix
    private lateinit var heroTitle: TextView
    private lateinit var pairSection: View
    private lateinit var reachCard: View
    private lateinit var setupCard: View
    private lateinit var setupCount: TextView
    private lateinit var setupHide: View
    private lateinit var setupBars: List<View>
    private lateinit var notifPerm: Perm
    private lateinit var bgPerm: Perm
    private lateinit var alertsPerm: Perm
    private lateinit var vendorPerm: Perm
    private lateinit var vendorUndo: View
    private lateinit var vendorDone: View
    private lateinit var pauseButton: View
    private lateinit var resumeButton: View
    private lateinit var allSetDetail: TextView
    private lateinit var allSetRow: View
    private lateinit var tabBar: View
    private lateinit var tabViews: List<TextView>
    private lateinit var featuresCard: View
    private lateinit var settingsCard: View
    private lateinit var manualValue: TextView
    private lateinit var unpairLabel: TextView

    /** The Mac being paired with, while pairing runs. */
    private var pairingWith: String? = null
    /** Whether the user opened the setup list again after everything was allowed. */
    private var setupOpen = false
    /** 0 = what synq does, 1 = settings; null until the user picks one. */
    private var tab: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        window.statusBarColor = ui.background
        window.navigationBarColor = ui.background
        actionBar?.hide()  // the screen has its own header
        setContentView(buildScreen())
        if (Build.VERSION.SDK_INT >= 30) {  // after setContentView: the controller needs the decor view
            val both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (ui.night) 0 else both, both)
        }
        requestPermissionsOnce()
        if (Store(this).host != null) SynqService.start(this)
        handlePairExtra(intent)
    }

    // Building the screen

    private fun buildScreen(): View {
        val header = ui.label("synq", 24f, weight = 600).apply {
            letterSpacing = -0.03f
            setPadding(ui.dp(6), 0, ui.dp(6), 0)
        }
        val content = ui.column(14).apply {
            setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(28))
            for (v in listOf(header, buildHero(), buildPairSection(), buildReachCard(), buildSetupCard(), buildAllSetRow(), buildTabs(), buildFeatures(), buildSettings()))
                addView(v, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        return ScrollView(this).apply {
            setBackgroundColor(ui.background)
            isVerticalScrollBarEnabled = false
            addView(content)
            // Edge to edge (Android 15+): keep clear of the status and navigation bars.
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    private fun buildHero(): View {
        routeIcon = ui.icon(R.drawable.ic_route_lan, ui.secondary, 14)
        routeText = ui.label(size = 13f, color = ui.secondary)
        lockPart = ui.row(5).apply {
            addView(View(context).apply { background = ui.oval(ui.faint) }, LinearLayout.LayoutParams(ui.dp(3), ui.dp(3)).apply { marginStart = ui.dp(4); marginEnd = ui.dp(4) })
            addView(ui.icon(R.drawable.ic_lock, ui.secondary, 13))
            addView(ui.label("Encrypted", 13f, ui.secondary))
        }
        routeLine = ui.row(5).apply {
            gravity = Gravity.CENTER
            addView(routeIcon)
            addView(routeText)
            addView(lockPart)
        }
        dots = DotMatrix(this, ui)
        heroTitle = ui.label(size = 28f, weight = 600).apply {
            gravity = Gravity.CENTER
            letterSpacing = -0.03f
            setLineSpacing(0f, 1.0f)
        }
        return ui.card(ui.hero, 28).apply {
            setPadding(ui.dp(18), ui.dp(22), ui.dp(18), ui.dp(18))
            addView(dots, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = ui.dp(12)
            })
            addView(heroTitle, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(routeLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = ui.dp(10)
            })
            pauseButton = ui.pill("Pause", Ui.Kind.SOFT, small = true) { SynqService.setPaused(this@MainActivity, true); render() }
            resumeButton = ui.pill("Resume", Ui.Kind.ACCENT, small = true) { SynqService.setPaused(this@MainActivity, false); render() }
            for (b in listOf(pauseButton, resumeButton)) addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = ui.dp(12)
            })
        }
    }

    /** A step with the setting names it quotes ("Battery usage") set in bold, without the quotes. */
    private fun settingNames(step: String): CharSequence {
        val out = SpannableStringBuilder()
        step.split('"').forEachIndexed { i, part ->
            if (i % 2 == 1) out.append(part, android.text.style.TypefaceSpan(ui.font(600)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) else out.append(part)
        }
        return out
    }

    private fun numbered(n: String, text: CharSequence) = ui.row(12).apply {
        gravity = Gravity.TOP
        addView(ui.label(n, 12f, weight = 600).apply {
            gravity = Gravity.CENTER
            background = ui.oval(0, 1, ui.text)
        }, ui.dp(26), ui.dp(26))
        addView(ui.label(text, 14f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun buildPairSection(): View {
        val scan = ui.row().apply {
            background = ui.pressable(ui.rounded(ui.text, 999), 999)
            minimumHeight = ui.dp(60)
            setPadding(ui.dp(22), ui.dp(7), ui.dp(7), ui.dp(7))
            isClickable = true
            contentDescription = "Scan pairing code"
            addView(ui.label("Scan pairing code", 15f, ui.background, 500), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ui.badge(R.drawable.ic_scan, ui.accentFill, Color.WHITE, 46, 20))
            setOnClickListener { startActivityForResult(Intent(this@MainActivity, ScanActivity::class.java), SCAN) }
        }
        val card = ui.card().apply {
            setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(18))
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(0, ui.dp(14)) }
            addView(ui.label("Pair with your Mac", 16f, weight = 600))
            addView(numbered("1", SpannableStringBuilder("On your Mac, click synq in the menu bar and choose ").append("Pair a Phone…", android.text.style.TypefaceSpan(ui.font(600)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)))
            addView(numbered("2", "Scan the code it shows."))
            addView(scan)
            addView(ui.pill("Paste pairing link", Ui.Kind.OUTLINE) { pasteLink() })
        }
        pairSection = ui.column(10).apply {
            addView(card)
            addView(ui.label("Both devices need to be on the same Wi-Fi for pairing. Afterwards synq can also reach your Mac over your own VPN.", 12f, ui.secondary).apply {
                setPadding(ui.dp(8), 0, ui.dp(8), 0)
            })
        }
        return pairSection
    }

    private fun buildReachCard(): View {
        fun tip(s: String) = ui.row(10).apply {
            gravity = Gravity.TOP
            addView(View(context).apply { background = ui.oval(ui.text) }, LinearLayout.LayoutParams(ui.dp(6), ui.dp(6)).apply { topMargin = ui.dp(7) })
            addView(ui.label(s, 13f, ui.secondary), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        reachCard = ui.card().apply {
            setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16))
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(0, ui.dp(8)) }
            addView(ui.label("Can't reach your Mac?", 15f, weight = 600))
            addView(tip("Is the Mac awake, with synq running?"))
            addView(tip("At home: are both on the same Wi-Fi?"))
            addView(tip("Away: synq can use your VPN if it knows the Mac's address."))
            addView(ui.pill("Set Mac address over VPN", Ui.Kind.OUTLINE, small = true) { editManualAddress() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(4) })
        }
        return reachCard
    }

    /** One permission in the setup card: a mark, its name and state, Allow, and why on tap. */
    private inner class Perm(
        title: String, body: String, hint: String?, val optional: Boolean = false,
        action: String = "Allow", private val doneWord: String = "Allowed", extra: View? = null, allow: () -> Unit,
    ) {
        val mark = ui.label(size = 13f, weight = 600).apply { gravity = Gravity.CENTER }
        val state = ui.label(size = 12f, color = ui.secondary)
        val allowButton = ui.pill(action, Ui.Kind.ACCENT, small = true) { allow() }
        val explain = ui.column(6).apply {
            background = ui.rounded(ui.soft, 14)
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
            addView(ui.label(body, 13f, ui.secondary))
            if (hint != null) addView(ui.label(hint, 13f))
            if (extra != null) addView(extra)
            visibility = View.GONE
        }
        private var granted = false
        val view = ui.column(8).apply {
            addView(ui.row(12).apply {
                addView(mark, ui.dp(28), ui.dp(28))
                addView(ui.column().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = ui.dp(48)
                    background = ui.pressable(null, 12)
                    isClickable = true
                    addView(ui.label(title, 15f, weight = 500))
                    addView(state)
                    setOnClickListener { toggle() }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(allowButton)
            })
            addView(explain, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ui.dp(40) })
        }

        fun toggle() {
            explain.visibility = if (explain.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            show(granted)
        }

        fun show(granted: Boolean) {
            this.granted = granted
            mark.text = if (granted) "✓" else if (optional) "–" else "!"
            mark.setTextColor(if (granted) ui.background else if (optional) ui.secondary else ui.accentText)
            mark.background = if (granted) ui.oval(ui.text) else ui.oval(0, if (optional) 1 else 2, if (optional) ui.faint else ui.accent)
            val open = explain.visibility == View.VISIBLE
            state.text = SpannableStringBuilder(if (granted) "$doneWord · " else if (optional) "Optional · " else "Needed · ")
                .append(if (open) "hide" else "why?", UnderlineSpan(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            allowButton.visibility = if (granted) View.GONE else View.VISIBLE
        }
    }

    private fun buildSetupCard(): View {
        notifPerm = Perm(
            "Notification access",
            "Lets synq read this phone's notifications so they appear on your Mac. They aren't stored or sent anywhere else.",
            "If the switch is greyed out: open synq's app settings, tap ⋮, choose \"Allow restricted settings\", then try again.",
        ) { openNotificationAccess() }
        bgPerm = Perm(
            "Run in the background",
            "Keeps the connection to your Mac while the screen is off.",
            null,
        ) { requestBatteryExemption() }
        alertsPerm = Perm(
            "synq's own notifications",
            "Tell you when a link or file arrives from your Mac. Without them those still arrive, silently.",
            null,
            optional = true,
        ) { openAppNotificationSettings() }
        val brand = Build.MANUFACTURER.lowercase()
        val brandName = BRAND_NAMES[brand] ?: Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val guide = VENDOR_STEPS[brand]
        val steps = guide?.steps
        val openGuide = {
            // Don't Kill My App keeps current steps per brand; unknown brands get its overview.
            val page = guide?.page ?: ""
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://dontkillmyapp.com/$page"))) } catch (_: Exception) {}
        }
        vendorUndo = ui.pill("Mark as not done", Ui.Kind.OUTLINE, small = true) { Store(this).vendorStepDone = false; render() }
        vendorDone = ui.pill("Done", Ui.Kind.ACCENT, small = true) { Store(this).vendorStepDone = true; vendorPerm.toggle(); render() }
        val wrap = { v: View -> LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { v.layoutParams = it } }
        vendorPerm = Perm(
            "Stop $brandName from closing synq",
            if (steps != null) "$brandName can close apps in the background even when Android lets them run. synq can't check this setting, so set it once and tap Done."
            else "Some phone makers close background apps on their own. If synq disconnects while the screen is off, follow the guide for your phone.",
            null,
            optional = steps == null,
            action = "Show how",
            doneWord = "Done",
            extra = ui.column(12).apply {
                if (guide != null) {
                    val first = if (guide.fromAppSettings) 2 else 1
                    if (guide.fromAppSettings) {
                        addView(numbered("1", "Open synq's app settings."))
                        addView(ui.pill("Open app settings", Ui.Kind.OUTLINE, small = true) { openAppSettings() }.also {
                            it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = ui.dp(38) }
                        })
                    }
                    guide.steps.forEachIndexed { i, step -> addView(numbered("${i + first}", settingNames(step))) }
                } else {
                    addView(ui.pill("Open app settings", Ui.Kind.OUTLINE, small = true) { openAppSettings() }.also { wrap(it) })
                }
                addView(ui.row(12).apply {
                    addView(vendorDone)
                    addView(vendorUndo)
                    addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                    addView(ui.label(SpannableStringBuilder().append(if (steps != null) "More help ↗" else "Guide for your phone ↗", UnderlineSpan(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE), 13f, ui.secondary).apply {
                        minHeight = ui.dp(40)
                        gravity = Gravity.CENTER_VERTICAL
                        setOnClickListener { openGuide() }
                    })
                })
            },
        ) { vendorPerm.toggle() }
        setupCount = ui.label(size = 13f, color = ui.secondary)
        setupHide = ui.pill("Hide", Ui.Kind.SOFT, small = true) { setupOpen = false; render() }
        setupBars = List(3) { View(this) }
        setupCard = ui.card().apply {
            setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16))
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(0, ui.dp(12)) }
            addView(ui.row(10).apply {
                addView(ui.label("Setup", 16f, weight = 600), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(setupCount)
                addView(setupHide)
            })
            addView(ui.row(6).apply { setupBars.forEach { addView(it, LinearLayout.LayoutParams(0, ui.dp(6), 1f)) } })
            addView(notifPerm.view)
            addView(bgPerm.view)
            addView(vendorPerm.view)
            addView(alertsPerm.view)
        }
        return setupCard
    }

    private fun buildAllSetRow(): View {
        allSetRow = ui.row(12).apply {
            background = ui.pressable(ui.rounded(ui.card, 24), 24)
            minimumHeight = ui.dp(64)
            setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10))
            isClickable = true
            addView(ui.label("✓", 13f, ui.background).apply { gravity = Gravity.CENTER; background = ui.oval(ui.text) }, ui.dp(28), ui.dp(28))
            addView(ui.column().apply {
                addView(ui.label("All set", 15f, weight = 600))
                allSetDetail = ui.label(size = 12f, color = ui.secondary)
                addView(allSetDetail)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ui.label("›", 18f, ui.secondary))
            setOnClickListener { setupOpen = true; render() }
        }
        return allSetRow
    }

    private fun buildTabs(): View {
        tabViews = listOf("What synq does", "Settings").mapIndexed { i, name ->
            ui.label(name, 14f, weight = 500).apply {
                gravity = Gravity.CENTER
                minHeight = ui.dp(44)
                isClickable = true
                setOnClickListener { tab = i; render() }
            }
        }
        tabBar = ui.row(4).apply {
            background = ui.rounded(ui.card, 999)
            setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4))
            tabViews.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        }
        return tabBar
    }

    private fun buildFeatures(): View {
        val features = listOf(
            Triple(R.drawable.ic_feat_notif, "Notifications on your Mac", "New notifications from this phone appear on your Mac. Pick which apps in the synq menu on the Mac."),
            Triple(R.drawable.ic_feat_share, "Send files, links and text", "In any app, tap Share and pick synq. Selected text also has \"Send to Mac\" in its menu."),
            Triple(R.drawable.ic_feat_clip, "Clipboard", "Copy something, then tap the synq tile in Quick Settings (add it with the pencil there). Text you copy on the Mac arrives here by itself."),
            Triple(R.drawable.ic_feat_battery, "Battery and ring", "Your Mac shows this phone's battery and can make it ring when you can't find it."),
        )
        featuresCard = ui.card().apply {
            setPadding(ui.dp(16), ui.dp(2), ui.dp(16), ui.dp(2))
            features.forEachIndexed { i, (icon, title, body) ->
                if (i > 0) addView(ui.divider(), ViewGroup.LayoutParams.MATCH_PARENT, 1)
                val text = ui.label(body, 13f, ui.secondary).apply {
                    setPadding(ui.dp(44), 0, 0, ui.dp(14))
                    visibility = View.GONE
                }
                val chevron = ui.icon(R.drawable.ic_chevron, ui.secondary, 16)
                addView(ui.row(12).apply {
                    minimumHeight = ui.dp(54)
                    background = ui.pressable(null, 12)
                    isClickable = true
                    addView(ui.badge(icon, ui.soft, ui.text))
                    addView(ui.label(title, 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(chevron)
                    setOnClickListener {
                        val open = text.visibility != View.VISIBLE
                        text.visibility = if (open) View.VISIBLE else View.GONE
                        chevron.rotation = if (open) 180f else 0f
                    }
                })
                addView(text)
            }
        }
        return featuresCard
    }

    private fun settingRow(title: String, detail: String?, end: TextView?, titleColor: Int = ui.text, onClick: () -> Unit) = ui.row(12).apply {
        minimumHeight = ui.dp(52)
        setPadding(0, ui.dp(10), 0, ui.dp(10))
        background = ui.pressable(null, 12)
        isClickable = true
        addView(ui.column(2).apply {
            addView(ui.label(title, 15f, titleColor))
            if (detail != null) addView(ui.label(detail, 12f, ui.secondary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (end != null) addView(end)
        setOnClickListener { onClick() }
    }

    private fun buildSettings(): View {
        manualValue = ui.label(size = 13f, color = ui.secondary)
        unpairLabel = ui.label(size = 15f, color = ui.danger)
        settingsCard = ui.card().apply {
            setPadding(ui.dp(16), 0, ui.dp(16), 0)
            val rows = mutableListOf<View>()
            if (Build.VERSION.SDK_INT >= 33) {
                val sw = ui.switch(Store(this@MainActivity).sensitiveClips) { Store(this@MainActivity).sensitiveClips = it }
                rows += ui.row(12).apply {
                    minimumHeight = ui.dp(52)
                    setPadding(0, ui.dp(10), 0, ui.dp(10))
                    addView(ui.column(2).apply {
                        addView(ui.label("Keep Mac text out of keyboard history", 15f))
                        addView(ui.label("Text copied on your Mac is marked as private, so keyboards like Gboard don't suggest it or save it in their clipboard history. Pasting works as usual.", 12f, ui.secondary))
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(sw)
                    setOnClickListener { sw.toggle() }
                }
            }
            rows += settingRow("Mac address over VPN", null, manualValue) { editManualAddress() }
            rows += ui.row().apply {
                minimumHeight = ui.dp(52)
                background = ui.pressable(null, 12)
                isClickable = true
                addView(unpairLabel)
                setOnClickListener { confirmUnpair() }
            }
            rows.forEachIndexed { i, v ->
                if (i > 0) addView(ui.divider(), ViewGroup.LayoutParams.MATCH_PARENT, 1)
                addView(v, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        return settingsCard
    }

    // State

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
        LinkState.observe(onState)  // renders now too, so returning from Settings shows granted permissions
    }

    override fun onStop() {
        LinkState.forget(onState)
        main.removeCallbacks(rerender)
        super.onStop()
    }

    private enum class Route { LAN, VPN, RETRYING }

    private fun hero(picture: DotMatrix.Picture, title: String, sub: String, route: Route? = null) {
        routeLine.visibility = if (route == null) View.GONE else View.VISIBLE
        routeIcon.visibility = if (route == Route.RETRYING) View.GONE else View.VISIBLE
        lockPart.visibility = routeIcon.visibility
        if (route == Route.VPN) routeIcon.setImageResource(R.drawable.ic_route_vpn) else routeIcon.setImageResource(R.drawable.ic_route_lan)
        routeText.text = when (route) { Route.LAN -> "On your local network"; Route.VPN -> "Via your VPN"; else -> "Retrying…" }
        routeText.setTextColor(if (route == Route.RETRYING) ui.faint else ui.secondary)
        dots.show(picture)
        heroTitle.text = SpannableStringBuilder(title).append("\n")
            .append(sub, ForegroundColorSpan(ui.faint), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun render() {
        main.removeCallbacks(rerender)
        val store = Store(this)
        val host = store.host
        val connected = host != null && LinkState.connected
        val text = LinkState.text
        val paused = host != null && store.paused
        when {
            paused -> hero(DotMatrix.Picture.OFF, "Paused", "Not connecting to ${host!!.name}")
            host == null && pairingWith != null -> hero(DotMatrix.Picture.APART, "Pairing…", "with $pairingWith")
            host == null -> hero(DotMatrix.Picture.APART, "Not paired", "Pair with your Mac")
            connected -> hero(DotMatrix.Picture.ON, "Connected", "to ${host.name}",
                if (LinkState.address?.let { routedThroughVpn(this, it) } == true) Route.VPN else Route.LAN)
            text.startsWith("Connecting") || text == "Not paired" -> hero(DotMatrix.Picture.OFF, "Connecting…", "to ${host.name}", Route.RETRYING)
            else -> hero(DotMatrix.Picture.OFF, "Not connected", text)
        }
        val paired = host != null
        pairSection.visibility = if (!paired && pairingWith == null) View.VISIBLE else View.GONE

        // Tips only once the Mac has been out of reach for a while, not during a quick reconnect.
        val waited = SystemClock.elapsedRealtime() - LinkState.since
        pauseButton.visibility = if (paired && !paused) View.VISIBLE else View.GONE
        resumeButton.visibility = if (paused) View.VISIBLE else View.GONE
        reachCard.visibility = if (paired && !paused && !connected && waited >= REACH_TIPS_AFTER_MS) View.VISIBLE else View.GONE
        if (paired && !paused && !connected && waited < REACH_TIPS_AFTER_MS) main.postDelayed(rerender, REACH_TIPS_AFTER_MS - waited)

        val notifs = NotifListener.hasAccess(this)
        val exempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val vendor = store.vendorStepDone
        val steps = if (vendorPerm.optional) listOf(notifs, exempt) else listOf(notifs, exempt, vendor)
        val allowed = steps.count { it }
        val alerts = getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
        notifPerm.show(notifs)
        bgPerm.show(exempt)
        vendorPerm.show(vendor)
        vendorUndo.visibility = if (vendor) View.VISIBLE else View.GONE
        vendorDone.visibility = if (vendor) View.GONE else View.VISIBLE
        // Optional items are listed only while not done.
        vendorPerm.view.visibility = if (vendorPerm.optional && vendor) View.GONE else View.VISIBLE
        alertsPerm.show(alerts)
        alertsPerm.view.visibility = if (alerts) View.GONE else View.VISIBLE
        allSetDetail.text = if (alerts) "Everything synq needs is on" else "Alerts from the Mac are off"
        setupCount.text = "$allowed of ${steps.size} done"
        setupBars.forEachIndexed { i, v ->
            v.visibility = if (i < steps.size) View.VISIBLE else View.GONE
            v.background = ui.rounded(if (i < allowed) ui.text else ui.track, 3)
        }
        val allSet = allowed == steps.size
        setupCard.visibility = if (paired && (!allSet || setupOpen)) View.VISIBLE else View.GONE
        setupHide.visibility = if (allSet) View.VISIBLE else View.GONE
        allSetRow.visibility = if (paired && allSet && !setupOpen) View.VISIBLE else View.GONE

        // Until setup is done the features are what's new; afterwards the settings are what people come for.
        val shown = tab ?: if (allSet) 1 else 0
        tabBar.visibility = if (paired) View.VISIBLE else View.GONE
        tabViews.forEachIndexed { i, v ->
            v.setTextColor(if (i == shown) ui.background else ui.text)
            v.background = if (i == shown) ui.rounded(ui.text, 999) else ui.pressable(null, 999)
        }
        featuresCard.visibility = if (paired && shown == 0) View.VISIBLE else View.GONE
        settingsCard.visibility = if (paired && shown == 1) View.VISIBLE else View.GONE
        manualValue.text = store.manualAddress ?: "Not set"
        unpairLabel.text = "Unpair ${host?.name.orEmpty()}"
    }

    // Actions

    private fun openNotificationAccess() {
        val me = android.content.ComponentName(this, NotifListener::class.java)
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, me.flattenToString())
        startActivity(if (Build.VERSION.SDK_INT >= 30) detail else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun openAppNotificationSettings() {
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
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
        showPairSheet(uri)
    }

    /** The confirmation as a sheet from the bottom: the Mac's name, address and key. */
    private fun showPairSheet(uri: PairingUri) {
        val name = uri.name ?: "this Mac"
        val dialog = Dialog(this)
        fun info(label: String, value: String) = ui.row(16).apply {
            gravity = Gravity.TOP
            minimumHeight = ui.dp(40)
            setPadding(0, ui.dp(11), 0, ui.dp(11))
            addView(ui.label(label, 13f, ui.secondary))
            addView(ui.label(value, 13f).apply {
                typeface = ui.font(500, mono = true)
                gravity = Gravity.END
                setTextIsSelectable(true)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val sheet = ui.column(14).apply {
            background = GradientDrawable().apply {
                setColor(ui.sheet)
                val r = ui.dpf(30f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(24))
            addView(View(context).apply { background = ui.rounded(ui.outline, 2) }, LinearLayout.LayoutParams(ui.dp(40), ui.dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(ui.label("Pair with $name?", 22f, weight = 600).apply { letterSpacing = -0.03f })
            addView(ui.label("This Mac will get this phone's notifications, the files and text you send, and its battery level. Pair only with your own Mac.", 14f, ui.secondary))
            addView(ui.card(ui.card, 18).apply {
                setPadding(ui.dp(14), ui.dp(2), ui.dp(14), ui.dp(2))
                addView(info("Address", uri.hosts.joinToString("\n")))
                addView(ui.divider(), ViewGroup.LayoutParams.MATCH_PARENT, 1)
                addView(info("Key", uri.fingerprint.chunked(4).joinToString(" ")))
            })
            addView(ui.row(10).apply {
                addView(ui.pill("Cancel", Ui.Kind.OUTLINE) { dialog.dismiss() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(ui.pill("Pair", Ui.Kind.ACCENT) { dialog.dismiss(); pair(uri) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
        }
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            navigationBarColor = ui.sheet
        }
        dialog.show()
    }

    private fun pair(uri: PairingUri) {
        pairingWith = uri.name ?: "your Mac"
        render()
        val name = Store.deviceName(this)
        thread {
            val result = runCatching { Pairing.pair(uri, DeviceKey.load(), name) }
            runOnUiThread {
                pairingWith = null
                result.onSuccess { host ->
                    Store(this).host = host
                    Store(this).paused = false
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
            .setMessage(
                if (LinkState.connected) "${host.name} will forget this phone too. To connect again you will need to pair with a new code."
                else "${host.name} can't be told ${if (Store(this).paused) "while synq is paused" else "right now"}, so it will keep this phone in its list. Remove it there too: synq menu → Paired Phones → Unpair this phone.\n\nTo connect again you will need to pair with a new code.",
            )
            .setPositiveButton("Unpair") { _, _ ->
                Store(this).updateHost { null }
                Store(this).paused = false  // a new pairing starts connected
                SynqService.unpair(this)
                tab = null
                setupOpen = false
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
        /**
         * Phone makers whose battery managers stop background apps despite the Android exemption, keyed
         * by Build.MANUFACTURER in lower case: the steps (setting names in quotes are shown in bold),
         * whether they start in synq's app settings, and the brand's page on dontkillmyapp.com.
         */
        private class VendorGuide(val steps: List<String>, val fromAppSettings: Boolean = true, val page: String)

        private val VENDOR_STEPS = mapOf(
            "realme" to VendorGuide(listOf("Open \"Battery usage\".", "Turn on \"Allow background activity\".", "Turn on \"Allow auto launch\", if you see it."), page = "realme"),
            "oppo" to VendorGuide(listOf("Open \"Battery usage\".", "Turn on \"Allow auto launch\".", "Turn on \"Allow background activity\"."), page = "oppo"),
            "oneplus" to VendorGuide(listOf("Open \"Battery usage\".", "Turn on \"Allow auto launch\".", "Turn on \"Allow background activity\"."), page = "oneplus"),
            "xiaomi" to VendorGuide(listOf("Turn on \"Autostart\".", "Open \"Battery saver\" and choose \"No restrictions\"."), page = "xiaomi"),
            "samsung" to VendorGuide(listOf("Open \"Battery\" and choose \"Unrestricted\".", "In Settings, open \"Battery\" → \"Background usage limits\" and add synq to \"Never sleeping apps\"."), page = "samsung"),
            "vivo" to VendorGuide(listOf("Open \"Battery\" and allow \"High background power consumption\" (or choose \"Unrestricted\").", "In Settings, find \"Autostart\" and turn it on for synq."), page = "vivo"),
            "huawei" to VendorGuide(listOf("In Settings, open \"Battery\" → \"App launch\".", "Find synq and turn off \"Manage automatically\".", "Turn on \"Auto-launch\", \"Secondary launch\" and \"Run in background\"."), fromAppSettings = false, page = "huawei"),
            "honor" to VendorGuide(listOf("In Settings, open \"Battery\" → \"App launch\".", "Find synq and turn off \"Manage automatically\".", "Turn on \"Auto-launch\", \"Secondary launch\" and \"Run in background\"."), fromAppSettings = false, page = "huawei"),
        )
        private val BRAND_NAMES = mapOf("realme" to "realme", "oppo" to "OPPO", "oneplus" to "OnePlus", "xiaomi" to "Xiaomi", "samsung" to "Samsung", "vivo" to "vivo", "huawei" to "Huawei", "honor" to "HONOR")
        private const val SCAN = 1
        private const val PERMISSIONS = 2
        private const val REACH_TIPS_AFTER_MS = 10_000L
    }
}
