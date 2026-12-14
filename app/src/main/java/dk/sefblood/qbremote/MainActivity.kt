package dk.sefblood.qbremote

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.DateFormat
import java.util.Date

class MainActivity : Activity() {

    private enum class Tab(val label: String, val icon: String) {
        SEARCH("Search", "⌕"), DOWNLOADS("Downloads", "↓"), COMPLETED("Completed", "✓"), SETTINGS("Settings", "⚙")
    }

    private enum class DlFilter(val label: String) {
        ALL("All"), ACTIVE("Active"), PAUSED("Paused");
        fun match(t: Torrent) = !t.isComplete && when (this) {
            ALL -> true
            ACTIVE -> !t.isPaused
            PAUSED -> t.isPaused
        }
    }

    private enum class St { CONNECTING, ONLINE, OFFLINE, LOGIN }
    private enum class Probe { OK, AUTH, BAD_CREDS, FAIL }

    private sealed class PendingAdd {
        data class Magnet(val text: String) : PendingAdd()
        data class File(val uri: Uri) : PendingAdd()
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    lateinit var store: Store; private set
    @Volatile var client: QbClient? = null; private set

    private var pollJob: Job? = null
    private var connectJob: Job? = null
    private var retryJob: Job? = null
    private var all: List<Torrent> = emptyList()
    private var byHash: Map<String, Torrent> = emptyMap()
    private var tab = Tab.SEARCH
    private var dlFilter = DlFilter.ALL
    private var query = ""
    private val pending = ArrayList<PendingAdd>()
    private var failures = 0
    private var visible = false
    private var loginOpen = false
    private var helpShown = false
    private var status = St.CONNECTING

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var dlText: TextView
    private lateinit var upText: TextView
    private lateinit var countText: TextView
    private lateinit var emptyText: TextView
    private lateinit var adapter: TorrentAdapter
    private lateinit var torrentsView: View
    private lateinit var dlChips: View
    private lateinit var search: SearchPage
    private lateinit var settings: SettingsPage
    private val chipViews = LinkedHashMap<DlFilter, TextView>()
    private val navViews = LinkedHashMap<Tab, TextView>()

    private var netCallback: ConnectivityManager.NetworkCallback? = null

    // ---------------- lifecycle ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        setContentView(buildUi())
        showTab(Tab.SEARCH)
        handleIntent(intent)
        val cm = getSystemService(ConnectivityManager::class.java)
        netCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread { if (visible && (client == null || failures > 0)) connect() }
            }
        }.also { runCatching { cm.registerDefaultNetworkCallback(it) } }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        if (client != null) startPolling() else connect()
    }

    override fun onStop() {
        super.onStop()
        visible = false
        pollJob?.cancel(); retryJob?.cancel()
    }

    override fun onDestroy() {
        netCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        scope.cancel()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (tab != Tab.SEARCH) {
            showTab(Tab.SEARCH)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ---------------- connection ----------------

    private fun connect(forceScan: Boolean = false) {
        if (connectJob?.isActive == true) return
        pollJob?.cancel(); retryJob?.cancel()
        connectJob = scope.launch {
            val saved = store.baseUrl
            if (!forceScan && saved != null) {
                setStatus(St.CONNECTING, "Connecting to ${saved.substringAfter("://")}…")
                val (r, c) = tryServer(saved)
                when (r) {
                    Probe.OK -> { onConnected(c!!); return@launch }
                    Probe.AUTH, Probe.BAD_CREDS -> { askLogin(saved, if (r == Probe.BAD_CREDS) "Saved login was rejected" else null); return@launch }
                    Probe.FAIL -> Unit // PC IP may have changed -> rescan
                }
            }
            if (!Discovery.onWifi(this@MainActivity)) {
                setStatus(St.OFFLINE, "Not on Wi-Fi — connect to your home Wi-Fi")
                scheduleRetry(); return@launch
            }
            setStatus(St.CONNECTING, "Searching your Wi-Fi for qBittorrent…")
            val found = withContext(Dispatchers.IO) { Discovery.scan(this@MainActivity, store.lastHost) }
            when {
                found.isEmpty() -> {
                    setStatus(St.OFFLINE, "qBittorrent not found — retrying")
                    if (!helpShown) { helpShown = true; showSetupHelp(notFound = true) }
                    scheduleRetry()
                }
                found.size == 1 -> useFound(found[0])
                else -> {
                    val savedBase = store.baseUrl
                    val match = found.firstOrNull { it.base == savedBase }
                    if (match != null) useFound(match) else pickServer(found)
                }
            }
        }
    }

    fun rescan() { connectJob?.cancel(); pollJob?.cancel(); client = null; connect(forceScan = true) }

    private fun scheduleRetry() {
        retryJob?.cancel()
        retryJob = scope.launch { delay(10_000); if (visible) connect() }
    }

    private suspend fun tryServer(base: String): Pair<Probe, QbClient?> = withContext(Dispatchers.IO) {
        val c = QbClient(base)
        try {
            try {
                c.loadVersions()
            } catch (e: AuthException) {
                val u = store.user; val p = store.password()
                if (u == null || p == null) return@withContext Probe.AUTH to null
                if (!c.login(u, p)) return@withContext Probe.BAD_CREDS to null
                c.loadVersions()
            }
            Probe.OK to c
        } catch (e: AuthException) {
            Probe.BAD_CREDS to null
        } catch (e: IOException) {
            Probe.FAIL to null
        }
    }

    private suspend fun useFound(f: Discovery.Found) {
        setStatus(St.CONNECTING, "Found qBittorrent at ${f.host}")
        val (r, c) = tryServer(f.base)
        when (r) {
            Probe.OK -> { store.baseUrl = f.base; onConnected(c!!) }
            Probe.AUTH -> askLogin(f.base, null)
            Probe.BAD_CREDS -> askLogin(f.base, "Saved login was rejected")
            Probe.FAIL -> { setStatus(St.OFFLINE, "Couldn't reach ${f.host}"); scheduleRetry() }
        }
    }

    private fun pickServer(found: List<Discovery.Found>) {
        setStatus(St.CONNECTING, "Several qBittorrent PCs found")
        val labels = found.map { it.host + if (it.needsAuth) "  (login)" else "  ${it.version}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Choose your PC").setItems(labels) { _, i ->
            scope.launch { useFound(found[i]) }
        }.setOnCancelListener { setStatus(St.OFFLINE, "No PC chosen — tap to search again") }.show()
    }

    private fun onConnected(c: QbClient) {
        client = c
        failures = 0
        setStatus(St.ONLINE, "Connected · ${c.host} · qBittorrent ${c.appVersion}")
        if (pending.isNotEmpty()) {
            val copy = pending.toList(); pending.clear()
            copy.forEach { submitAdd(it, false) }
        }
        if (tab == Tab.SETTINGS) settings.onShow()
        startPolling()
    }

    private fun startPolling() {
        if (!visible || client == null) return
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                refresh()
                // Poll fast only when the torrent list is on screen
                val fast = failures == 0 && (tab == Tab.DOWNLOADS || tab == Tab.COMPLETED || all.any { !it.isComplete && !it.isPaused })
                delay(if (fast) 1500 else 4000)
            }
        }
    }

    fun refreshSoon() { scope.launch { delay(600); refresh() } }

    fun torrentByHash(hash: String): Torrent? = byHash[hash]

    private suspend fun refresh() {
        val c = client ?: return
        try {
            val (ts, tr) = withContext(Dispatchers.IO) { c.torrents() to c.transfer() }
            if (failures > 0 || status != St.ONLINE) setStatus(St.ONLINE, "Connected · ${c.host} · qBittorrent ${c.appVersion}")
            failures = 0
            all = ts
            byHash = ts.associateBy { it.hash.lowercase() }
            dlText.text = "↓ " + Fmt.speed(tr.dl)
            upText.text = "↑ " + Fmt.speed(tr.up)
            render()
            search.onTorrentsUpdated()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AuthException) {
            // Session expired (qBittorrent restarted / timeout): log in again silently
            val u = store.user; val p = store.password()
            val ok = u != null && p != null && runCatching { withContext(Dispatchers.IO) { c.login(u, p) } }.getOrDefault(false)
            if (!ok) { pollJob?.cancel(); client = null; askLogin(c.base, "Session expired — please log in") }
        } catch (e: Exception) {
            failures++
            if (failures >= 2) setStatus(St.OFFLINE, "Connection lost — reconnecting…")
            if (failures >= 4) { client = null; all = emptyList(); byHash = emptyMap(); render(); connect() }
        }
    }

    private fun askLogin(base: String, error: String?, lastUser: String? = null) {
        setStatus(St.LOGIN, "Login required · ${base.substringAfter("://")} — tap to log in")
        if (loginOpen) return
        loginOpen = true
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        if (error != null) box.addView(label(error, 13f, C.RED).apply { setPadding(0, 0, 0, dp(8)) })
        box.addView(label("Same username/password as qBittorrent → Options → Web UI. Stored encrypted on this phone.", 13f, C.SUB))
        // No autocorrect / auto-capitals on the username (keyboard turned "fener" into other words)
        val user = EditText(this).apply {
            hint = "Username"; setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(lastUser ?: store.user ?: "")
        }
        val hidden = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val pass = EditText(this).apply { hint = "Password"; inputType = hidden; setSingleLine() }
        val show = CheckBox(this).apply {
            text = "Show password"
            setOnCheckedChangeListener { _, on ->
                pass.inputType = if (on) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else hidden
                pass.setSelection(pass.text.length)
            }
        }
        box.addView(user); box.addView(pass); box.addView(show)
        AlertDialog.Builder(this).setTitle("Log in to qBittorrent").setView(box)
            .setPositiveButton("Connect") { _, _ ->
                loginOpen = false
                val u = user.text.toString().trim(); val p = pass.text.toString()
                scope.launch {
                    setStatus(St.CONNECTING, "Logging in…")
                    val c = QbClient(base)
                    val result = withContext(Dispatchers.IO) {
                        try { if (c.login(u, p)) { c.loadVersions(); null } else "Wrong username or password" }
                        catch (e: AuthException) { e.message } catch (e: IOException) { "Can't reach ${c.host}" }
                    }
                    if (result == null) { store.baseUrl = base; store.saveCreds(u, p); onConnected(c) }
                    else askLogin(base, result, u)
                }
            }
            .setNegativeButton("Cancel") { _, _ -> loginOpen = false }
            .setOnCancelListener { loginOpen = false }
            .show()
    }

    // ---------------- actions ----------------

    private fun act(what: String, block: QbClient.() -> Unit) {
        val c = client ?: return toast("Not connected")
        scope.launch {
            try { withContext(Dispatchers.IO) { c.block() }; refresh() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { toast("$what failed: ${e.message}") }
        }
    }

    private fun toggle(t: Torrent) = if (t.isPaused) act("Resume") { resume(t.hash) } else act("Pause") { pause(t.hash) }

    private fun handleIntent(i: Intent?) {
        i ?: return
        val add: PendingAdd? = when (i.action) {
            Intent.ACTION_VIEW -> i.data?.let { if (it.scheme == "magnet") PendingAdd.Magnet(it.toString()) else PendingAdd.File(it) }
            Intent.ACTION_SEND -> {
                val txt = i.getStringExtra(Intent.EXTRA_TEXT)
                @Suppress("DEPRECATION")
                val stream = i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                when {
                    txt != null && txt.contains("magnet:?") -> PendingAdd.Magnet(extractMagnets(txt))
                    stream != null -> PendingAdd.File(stream)
                    else -> null
                }
            }
            else -> null
        }
        if (add != null) {
            i.action = null
            if (client != null) submitAdd(add, false) else { pending += add; toast("Will add when connected") }
        }
    }

    private fun extractMagnets(text: String) =
        Regex("magnet:\\?[^\\s\"'<>]+").findAll(text).joinToString("\n") { it.value }

    private fun submitAdd(p: PendingAdd, paused: Boolean) {
        val c = client ?: run { pending += p; toast("Will add when connected"); return }
        if (p is PendingAdd.Magnet) {
            val hashes = p.text.lines().mapNotNull { Magnet.btih(it) }
            if (hashes.isNotEmpty() && hashes.all { byHash.containsKey(it) }) { toast("Already in qBittorrent"); return }
        }
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    when (p) {
                        is PendingAdd.Magnet -> c.add(urls = p.text, paused = paused, savePath = store.savePath)
                        is PendingAdd.File -> {
                            val bytes = contentResolver.openInputStream(p.uri)?.use { it.readBytes() }
                                ?: throw IOException("Can't read file")
                            if (bytes.size > 20 * 1024 * 1024) throw IOException("File too large")
                            c.add(file = bytes, fileName = fileName(p.uri), paused = paused, savePath = store.savePath)
                        }
                    }
                }
                toast(if (ok) "Torrent added" else "qBittorrent rejected it (invalid or duplicate)")
                refresh()
            } catch (e: CancellationException) { throw e } catch (e: Exception) { toast("Add failed: ${e.message}") }
        }
    }

    private fun fileName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: "file.torrent"

    @Deprecated("Activity result API without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE && resultCode == RESULT_OK) {
            data?.data?.let { submitAdd(PendingAdd.File(it), pickPaused) }
        }
    }

    private var pickPaused = false

    private fun showAddDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        val input = EditText(this).apply {
            hint = "Paste magnet link(s)"; minLines = 2; maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val clip = runCatching {
            getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull()
        if (clip != null && clip.contains("magnet:?")) input.setText(extractMagnets(clip))
        val paused = CheckBox(this).apply { text = "Add paused" }
        box.addView(input); box.addView(paused)
        AlertDialog.Builder(this).setTitle("Add torrent").setView(box)
            .setPositiveButton("Add") { _, _ ->
                val m = extractMagnets(input.text.toString())
                if (m.isBlank()) toast("No magnet link found") else submitAdd(PendingAdd.Magnet(m), paused.isChecked)
            }
            .setNeutralButton(".torrent file") { _, _ ->
                pickPaused = paused.isChecked
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-bittorrent", "application/octet-stream"))
                @Suppress("DEPRECATION")
                startActivityForResult(pick, REQ_FILE)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDetails(t: Torrent) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(6), dp(22), dp(6)) }
        fun row(k: String, v: String) = box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(3), 0, dp(3))
            addView(label(k, 13f, C.SUB), LinearLayout.LayoutParams(dp(92), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(label(v, 13f, C.TEXT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        row("Status", Fmt.state(t.state))
        row("Progress", "${Fmt.pct(t.progress)} of ${Fmt.size(t.size)}")
        row("Speed", "↓ ${Fmt.speed(t.dlspeed)}  ↑ ${Fmt.speed(t.upspeed)}")
        if (!t.isComplete) row("Remaining", Fmt.eta(t.eta))
        row("Uploaded", "${Fmt.size(t.uploaded)} · ratio ${"%.2f".format(t.ratio)}")
        row("Peers", "${t.seeds} seeds · ${t.peers} peers")
        row("Added", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(t.addedOn * 1000)))
        row("Saved to", t.savePath)

        val dlg = AlertDialog.Builder(this).setTitle(t.name).setView(ScrollView(this).apply { addView(box) }).create()
        fun action(text: String, color: Int, run: () -> Unit) = box.addView(label(text, 15f, color, bold = true).apply {
            gravity = Gravity.CENTER; background = rounded(C.CARD2, dp(12).toFloat())
            setPadding(0, dp(13), 0, dp(13))
            setOnClickListener { dlg.dismiss(); run() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        box.addView(View(this), LinearLayout.LayoutParams(1, dp(8)))
        action(if (t.isPaused) "▶  Resume" else "❚❚  Pause", C.TEXT) { toggle(t) }
        action("Force start", C.TEXT) { act("Force start") { forceStart(t.hash) } }
        action("Recheck", C.TEXT) { act("Recheck") { recheck(t.hash) } }
        if (t.magnet.isNotEmpty()) action("Copy magnet link", C.TEXT) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("magnet", t.magnet))
            toast("Magnet link copied")
        }
        action("Delete torrent (keep files)", C.AMBER) { confirmDelete(t, false) }
        action("Delete torrent + downloaded files", C.RED) { confirmDelete(t, true) }
        dlg.show()
    }

    private fun confirmDelete(t: Torrent, files: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (files) "Delete torrent AND its files?" else "Remove torrent?")
            .setMessage(if (files) "“${t.name}”\n\nThe downloaded files will be permanently deleted from your PC."
                        else "“${t.name}”\n\nThe downloaded files stay on your PC.")
            .setPositiveButton(if (files) "Delete files" else "Remove") { _, _ -> act("Delete") { delete(t.hash, files) } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showMenu() {
        val items = arrayOf("Add magnet / .torrent", "Pause all", "Resume all")
        AlertDialog.Builder(this).setItems(items) { _, i ->
            when (i) {
                0 -> showAddDialog()
                1 -> act("Pause all") { pause("all") }
                2 -> act("Resume all") { resume("all") }
            }
        }.show()
    }

    fun confirmForget() {
        AlertDialog.Builder(this).setMessage("Forget the paired PC and saved login?")
            .setPositiveButton("Forget") { _, _ ->
                pollJob?.cancel(); client = null; all = emptyList(); byHash = emptyMap(); store.forget(); render()
                rescan()
            }.setNegativeButton("Cancel", null).show()
    }

    fun manualAddress() {
        val input = EditText(this).apply { hint = "192.168.1.20:8080"; setSingleLine(); setText(store.baseUrl?.substringAfter("://") ?: "") }
        val box = FrameLayout(this).apply { setPadding(dp(22), dp(8), dp(22), 0); addView(input) }
        AlertDialog.Builder(this).setTitle("PC address").setView(box)
            .setPositiveButton("Connect") { _, _ ->
                var s = input.text.toString().trim().trimEnd('/')
                if (s.isEmpty()) return@setPositiveButton
                if (!s.contains("://")) s = "http://$s"
                if (!s.substringAfter("://").contains(':')) s += ":8080"
                connectJob?.cancel(); pollJob?.cancel(); client = null
                scope.launch { useFound(Discovery.Found(s, true, "")) }
            }.setNegativeButton("Cancel", null).show()
    }

    fun showSetupHelp(notFound: Boolean) {
        val msg = (if (notFound) "Couldn't find qBittorrent on this Wi-Fi.\n\n" else "") +
            "One-time setup on your PC:\n" +
            "1. qBittorrent → Tools → Options → Web UI\n" +
            "2. Tick “Web User Interface (Remote control)”, port 8080\n" +
            "3. Set a username and a strong password → OK\n" +
            "4. When Windows Firewall asks, allow qBittorrent on Private networks (your Wi-Fi must be set to Private)\n\n" +
            "For the Search tab: install Python on the PC, then in qBittorrent enable View → Search Engine and add search plugins.\n\n" +
            "Safety: never port-forward 8080 on your router — this remote is for your home network only."
        AlertDialog.Builder(this).setTitle("Connect to your PC").setMessage(msg)
            .setPositiveButton("Search again") { _, _ -> rescan() }
            .setNeutralButton("Enter address") { _, _ -> manualAddress() }
            .setNegativeButton("Close", null).show()
    }

    // ---------------- UI ----------------

    private fun setStatus(s: St, text: String) {
        status = s
        statusText.text = text
        statusDot.background = circle(when (s) { St.ONLINE -> C.GREEN; St.CONNECTING -> C.AMBER; St.LOGIN -> C.ACCENT; St.OFFLINE -> C.RED })
        if (s != St.ONLINE) { dlText.text = "↓ –"; upText.text = "↑ –" }
        render()
    }

    private fun showTab(t: Tab) {
        tab = t
        search.view.visibility = if (t == Tab.SEARCH) View.VISIBLE else View.GONE
        torrentsView.visibility = if (t == Tab.DOWNLOADS || t == Tab.COMPLETED) View.VISIBLE else View.GONE
        settings.view.visibility = if (t == Tab.SETTINGS) View.VISIBLE else View.GONE
        dlChips.visibility = if (t == Tab.DOWNLOADS) View.VISIBLE else View.GONE
        for ((k, v) in navViews) v.setTextColor(if (k == t) C.TEXT else C.SUB)
        if (t == Tab.SETTINGS) settings.onShow()
        render()
        if (t == Tab.DOWNLOADS || t == Tab.COMPLETED) startPolling()
    }

    private fun render() {
        if (!::adapter.isInitialized) return
        val q = query.trim().lowercase()
        for ((f, tv) in chipViews) {
            tv.text = "${f.label}  ${all.count(f::match)}"
            val sel = f == dlFilter
            tv.setTextColor(if (sel) C.BG else C.TEXT)
            tv.background = rounded(if (sel) C.TEXT else C.CARD, dp(18).toFloat())
        }
        navViews[Tab.DOWNLOADS]?.text = "${Tab.DOWNLOADS.icon}\n${Tab.DOWNLOADS.label}" +
            all.count { !it.isComplete }.let { if (it > 0) " $it" else "" }
        val base = if (tab == Tab.COMPLETED) all.filter { it.isComplete } else all.filter(dlFilter::match)
        val items = base.filter { q.isEmpty() || it.name.lowercase().contains(q) }
        adapter.submit(items)
        val active = all.count { DlFilter.ACTIVE.match(it) }
        countText.text = if (client == null) "" else "${all.size} torrents · $active downloading · ${all.count { it.isComplete }} completed"
        emptyText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        emptyText.text = when {
            client == null -> statusText.text
            tab == Tab.COMPLETED && q.isEmpty() -> "No completed downloads yet."
            all.isEmpty() -> "No torrents yet.\nUse the Search tab, or ⋯ to add a magnet link."
            else -> "Nothing here."
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.BG)
        }
        // Draw edge-to-edge on every Android version and pad for system bars + keyboard ourselves.
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val (top, bottom) = if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                b.top to b.bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            }
            v.setPadding(0, top + dp(12), 0, bottom)
            insets
        }
        val pad = dp(16)
        fun LinearLayout.addPadded(v: View, lp: LinearLayout.LayoutParams) { lp.marginStart = pad; lp.marginEnd = pad; addView(v, lp) }
        fun wrap(top: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

        // Header
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(label("qBit Remote", 24f, C.TEXT, bold = true))
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4))
        }
        statusDot = View(this).apply { background = circle(C.AMBER) }
        statusRow.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(7) })
        statusText = label("Starting…", 12.5f, C.SUB).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        statusRow.addView(statusText)
        statusRow.setOnClickListener {
            when (status) {
                St.LOGIN -> store.baseUrl?.let { askLogin(it, null) }
                St.OFFLINE -> connect()
                else -> Unit
            }
        }
        titleCol.addView(statusRow)
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(label("⋯", 24f, C.TEXT).apply {
            gravity = Gravity.CENTER; background = circle(C.CARD); setOnClickListener { showMenu() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addPadded(header, wrap())

        // Pages
        val pages = FrameLayout(this)
        val full = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        // --- Downloads / Completed page
        val tv = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val speed = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(C.CARD, dp(18).toFloat())
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        fun speedCol(caption: String, color: Int): TextView {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(label(caption, 12f, C.SUB))
            val v = label("–", 22f, color, bold = true)
            col.addView(v)
            speed.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return v
        }
        dlText = speedCol("DOWNLOAD", C.ACCENT)
        upText = speedCol("UPLOAD", C.GREEN)
        tv.addView(speed, wrap())
        countText = label("", 12f, C.SUB).apply { setPadding(dp(4), dp(6), 0, 0) }
        tv.addView(countText)
        val filterBox = EditText(this).apply {
            hint = "Filter torrents"; setHintTextColor(C.SUB); setTextColor(C.TEXT); textSize = 15f
            setSingleLine(); background = rounded(C.CARD, dp(14).toFloat())
            setPadding(dp(16), dp(11), dp(16), dp(11))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s?.toString() ?: ""; render() }
            })
        }
        tv.addView(filterBox, wrap(10))
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (f in DlFilter.values()) {
            val c = label(f.label, 13f, C.TEXT, bold = true).apply {
                gravity = Gravity.CENTER; setPadding(dp(4), dp(9), dp(4), dp(9)); maxLines = 1
                setOnClickListener { dlFilter = f; render() }
            }
            chipViews[f] = c
            chips.addView(c, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (f != DlFilter.ALL) marginStart = dp(6)
            })
        }
        dlChips = chips
        tv.addView(chips, wrap(10))
        adapter = TorrentAdapter(this) { toggle(it) }
        val list = ListView(this).apply {
            divider = null; dividerHeight = 0; selector = rounded(0, 0f)
            clipToPadding = false; setPadding(0, dp(10), 0, dp(16)); isVerticalScrollBarEnabled = false
            this.adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> showDetails(this@MainActivity.adapter.getItem(pos)) }
        }
        emptyText = label("", 15f, C.SUB).apply { gravity = Gravity.CENTER; setPadding(dp(24), 0, dp(24), dp(60)) }
        val listFrame = FrameLayout(this)
        listFrame.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        listFrame.addView(emptyText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        tv.addView(listFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        torrentsView = tv

        search = SearchPage(this)
        settings = SettingsPage(this)
        pages.addView(search.view, full)
        pages.addView(torrentsView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pages.addView(settings.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addPadded(pages, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })

        // Bottom navigation
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setBackgroundColor(C.CARD); setPadding(0, dp(6), 0, dp(6))
        }
        for (t in Tab.values()) {
            val b = label("${t.icon}\n${t.label}", 11.5f, C.SUB, bold = true).apply {
                gravity = Gravity.CENTER; setLineSpacing(0f, 1.1f); setPadding(0, dp(6), 0, dp(6))
                setOnClickListener { showTab(t) }
            }
            navViews[t] = b
            nav.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(nav, wrap())
        return root
    }

    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private companion object { const val REQ_FILE = 41 }
}
