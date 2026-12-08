package com.vnjp.bypassvpn

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import libv2ray.Libv2ray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "vnjp_vpn_prefs"
        private const val KEY_CUSTOM_NODES = "custom_nodes"
        private const val KEY_CUSTOM_FEEDS = "custom_feeds"
        private const val KEY_CUSTOM_SNI = "custom_sni"
        private const val KEY_FRAG = "enable_frag"
        private const val KEY_AGGRESSIVE = "aggressive_frag"
        private const val KEY_FILTER_POS = "filter_pos"
    }

    private val bgExecutor = Executors.newCachedThreadPool()
    private val nodes = mutableListOf<VpnNode>()
    private val customFeeds = mutableListOf<String>()
    private var selectedIndex = -1
    private var pendingConfig: String? = null
    private var pendingLabel: String? = null

    private lateinit var filterSpinner: Spinner
    private lateinit var fragCheckbox: CheckBox
    private lateinit var aggressiveCheckbox: CheckBox
    private lateinit var sniInput: EditText
    private lateinit var customInput: EditText
    private lateinit var statusText: TextView
    private lateinit var trafficText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var listView: ListView
    private lateinit var btnScan: Button
    private lateinit var btnToggle: Button
    private lateinit var adapter: ArrayAdapter<String>

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK) {
                val cfg = pendingConfig
                val lbl = pendingLabel
                if (cfg != null && lbl != null) {
                    launchVpnService(cfg, lbl)
                }
            } else {
                appendLog("Bạn đã từ chối cấp quyền VPN cho hệ thống.")
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Khởi tạo môi trường lõi Xray sớm để chạy Real-Ping trước khi bật VPN
        runCatching { Libv2ray.initCoreEnv(filesDir.absolutePath, "") }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        buildUi()
        loadSavedSettings()

        BypassVpnService.stateListener = { running, msg ->
            runOnUiThread {
                updateConnectionUi(running)
                appendLog(msg)
            }
        }
        BypassVpnService.statsListener = { txRate, rxRate, totalTx, totalRx ->
            runOnUiThread {
                trafficText.text =
                    "↑ ${formatRate(txRate)} (${formatBytes(totalTx)})   |   ↓ ${formatRate(rxRate)} (${formatBytes(totalRx)})"
            }
        }
        updateConnectionUi(BypassVpnService.isRunning)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(hex: String, radiusDp: Int = 10): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1120"))
            setPadding(dp(12), dp(28), dp(12), dp(12))
        }

        // Header + Status Card
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#1E293B", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val title = TextView(this).apply {
            text = "VN-JP Bypass VPN v2.0 (Xray REALITY + XHTTP)"
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        }
        statusText = TextView(this).apply {
            text = "● Chưa kết nối"
            textSize = 13.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(4), 0, dp(2))
        }
        trafficText = TextView(this).apply {
            text = "↑ 0 KB/s (0 MB)   |   ↓ 0 KB/s (0 MB)"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        statusCard.addView(title)
        statusCard.addView(statusText)
        statusCard.addView(trafficText)
        root.addView(statusCard)

        // Filter & Anti-DPI Panel
        val optsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#151F32", 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val filterItems = listOf(
            "Ưu tiên Việt Nam + Nhật Bản (VN + JP)",
            "Chỉ IP Việt Nam (VN)",
            "Chỉ IP Nhật Bản (JP)",
            "Tất cả quốc gia (Sống nhanh nhất)"
        )
        val spinnerAdapter = object : ArrayAdapter<String>(
            this@MainActivity,
            android.R.layout.simple_spinner_item,
            filterItems
        ) {
            override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(Color.WHITE)
                tv.textSize = 13f
                tv.setPadding(dp(10), dp(8), dp(10), dp(8))
                return tv
            }

            override fun getDropDownView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setTextColor(Color.WHITE)
                tv.setBackgroundColor(Color.parseColor("#1E293B"))
                tv.textSize = 13f
                tv.setPadding(dp(12), dp(10), dp(12), dp(10))
                return tv
            }
        }
        filterSpinner = Spinner(this).apply {
            adapter = spinnerAdapter
            background = cardBg("#1E293B", 8)
        }
        optsCard.addView(filterSpinner)

        val checkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fragCheckbox = CheckBox(this).apply {
            text = "TLS Fragment (Anti-DPI)"
            isChecked = true
            textSize = 12.5f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnCheckedChangeListener { _, _ -> saveSettings() }
        }
        aggressiveCheckbox = CheckBox(this).apply {
            text = "Siêu gắt (1-5B)"
            isChecked = false
            textSize = 12.5f
            setTextColor(Color.parseColor("#FDE047"))
            setOnCheckedChangeListener { _, _ -> saveSettings() }
        }
        checkRow.addView(fragCheckbox)
        checkRow.addView(aggressiveCheckbox)
        optsCard.addView(checkRow)

        sniInput = EditText(this).apply {
            hint = "SNI giả mạo tùy chọn (để trống = dùng SNI gốc của node)"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 12.5f
            isSingleLine = true
        }
        optsCard.addView(sniInput)

        val customRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        customInput = EditText(this).apply {
            hint = "Dán link vless://, trojan://, vmess://, ss:// hoặc URL Sub"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 12.5f
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnAdd = Button(this).apply {
            text = "Thêm"
            textSize = 12f
            setOnClickListener { addCustomInput() }
        }
        customRow.addView(customInput)
        customRow.addView(btnAdd)
        optsCard.addView(customRow)
        root.addView(optsCard)

        // Action Buttons
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(6) }
        }
        btnScan = Button(this).apply {
            text = "1. Săn IP & Test"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
            setOnClickListener { scanNodes() }
        }
        btnToggle = Button(this).apply {
            text = "2. Kết nối VPN"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
            setOnClickListener { toggleVpn() }
        }
        val btnCheckIp = Button(this).apply {
            text = "Check IP"
            textSize = 12f
            setOnClickListener { checkExitIp() }
        }
        actionRow.addView(btnScan)
        actionRow.addView(btnToggle)
        actionRow.addView(btnCheckIp)
        root.addView(actionRow)

        // Node List
        adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_activated_1, mutableListOf()) {
            override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                v.textSize = 12.5f
                v.setPadding(dp(10), dp(8), dp(10), dp(8))
                return v
            }
        }
        listView = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            background = cardBg("#1E293B", 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1.4f
            )
            this.adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ ->
                selectedIndex = pos
                val n = nodes[pos]
                appendLog("Đã chọn: [${n.country}] ${n.host}:${n.port} (${n.scheme.uppercase()}/${n.security.uppercase()})")
            }
            setOnItemLongClickListener { _, _, pos, _ ->
                if (pos in nodes.indices) {
                    val removed = nodes.removeAt(pos)
                    selectedIndex = if (nodes.isNotEmpty()) pos.coerceAtMost(nodes.lastIndex) else -1
                    refreshList()
                    saveSettings()
                    appendLog("Đã xóa node khỏi danh sách: ${removed.host}:${removed.port}")
                }
                true
            }
        }
        root.addView(listView)

        // Log Console
        logScroll = ScrollView(this).apply {
            background = cardBg("#020617", 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                0.7f
            ).apply { topMargin = dp(8) }
        }
        logText = TextView(this).apply {
            setTextColor(Color.parseColor("#4ADE80"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            text = "Sẵn sàng (v2.0). Nhấn '1. Săn IP & Test' để tìm và kiểm tra thực tế máy chủ VN/JP.
"
        }
        logScroll.addView(logText)
        root.addView(logScroll)

        setContentView(root)
    }

    private fun currentOptions(): BypassOptions = BypassOptions(
        enableFragment = fragCheckbox.isChecked,
        aggressiveFragment = aggressiveCheckbox.isChecked,
        customSni = sniInput.text.toString().trim(),
        runRealDelayTest = true
    )

    private fun loadSavedSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        fragCheckbox.isChecked = prefs.getBoolean(KEY_FRAG, true)
        aggressiveCheckbox.isChecked = prefs.getBoolean(KEY_AGGRESSIVE, false)
        sniInput.setText(prefs.getString(KEY_CUSTOM_SNI, "") ?: "")
        filterSpinner.setSelection(prefs.getInt(KEY_FILTER_POS, 0).coerceIn(0, 3))

        val savedFeeds = prefs.getStringSet(KEY_CUSTOM_FEEDS, emptySet()) ?: emptySet()
        customFeeds.clear()
        customFeeds.addAll(savedFeeds)

        val savedNodes = prefs.getStringSet(KEY_CUSTOM_NODES, emptySet()) ?: emptySet()
        for (uri in savedNodes) {
            NodeEngine.parseNodeUri(uri)?.let { n ->
                n.country = "RIÊNG"
                n.tcpLatencyMs = 0
                nodes.add(n)
            }
        }
        if (nodes.isNotEmpty()) {
            selectedIndex = 0
            refreshList()
            appendLog("Đã khôi phục ${nodes.size} node riêng đã lưu.")
        }
    }

    private fun saveSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val customUris = nodes.filter { it.country == "RIÊNG" }.map { it.uri }.toSet()
        prefs.edit()
            .putBoolean(KEY_FRAG, fragCheckbox.isChecked)
            .putBoolean(KEY_AGGRESSIVE, aggressiveCheckbox.isChecked)
            .putString(KEY_CUSTOM_SNI, sniInput.text.toString().trim())
            .putInt(KEY_FILTER_POS, filterSpinner.selectedItemPosition)
            .putStringSet(KEY_CUSTOM_NODES, customUris)
            .putStringSet(KEY_CUSTOM_FEEDS, customFeeds.toSet())
            .apply()
    }

    private fun selectedFilterCode(): String = when (filterSpinner.selectedItemPosition) {
        0 -> "VN_JP"
        1 -> "VN"
        2 -> "JP"
        else -> "ALL"
    }

    private fun addCustomInput() {
        val raw = customInput.text.toString().trim()
        if (raw.isBlank()) return

        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            if (!customFeeds.contains(raw)) customFeeds.add(0, raw)
            saveSettings()
            customInput.setText("")
            appendLog("Đã lưu URL Subscription riêng. Nhấn '1. Săn IP & Test' để nạp node.")
            return
        }

        val lines = NodeEngine.decodeSubscriptionLines(raw)
        var added = 0
        for (line in lines) {
            val node = NodeEngine.parseNodeUri(line) ?: continue
            node.country = "RIÊNG"
            node.tcpLatencyMs = 0
            nodes.add(0, node)
            added++
        }
        if (added == 0) {
            Toast.makeText(this, "Không hợp lệ (nhập vless://, trojan://, vmess://, ss:// hoặc https://)", Toast.LENGTH_SHORT).show()
            return
        }
        selectedIndex = 0
        refreshList()
        saveSettings()
        customInput.setText("")
        appendLog("Đã thêm và lưu $added node riêng.")
    }

    private fun scanNodes() {
        saveSettings()
        btnScan.isEnabled = false
        val mode = selectedFilterCode()
        val opts = currentOptions()
        val feedsCopy = customFeeds.toList()

        bgExecutor.execute {
            val found = NodeEngine.scanNodes(mode, feedsCopy, opts) { msg ->
                runOnUiThread { appendLog(msg) }
            }
            runOnUiThread {
                btnScan.isEnabled = true
                val customOnes = nodes.filter { it.country == "RIÊNG" }
                nodes.clear()
                nodes.addAll(customOnes)
                nodes.addAll(found)
                selectedIndex = if (nodes.isNotEmpty()) 0 else -1
                refreshList()
                if (found.isEmpty()) {
                    appendLog("Chưa thấy node miễn phí khớp '$mode'. Gợi ý: chọn 'VN + JP' hoặc 'Tất cả', hoặc dán link VPS riêng.")
                } else {
                    appendLog("Hoàn tất! Nạp ${found.size} node (ưu tiên node có dấu ✓ Xray Real-Ping).")
                }
            }
        }
    }

    private fun refreshList() {
        adapter.clear()
        adapter.addAll(nodes.map { it.displayLine() })
        adapter.notifyDataSetChanged()
        if (selectedIndex in nodes.indices) {
            listView.setItemChecked(selectedIndex, true)
        }
    }

    private fun toggleVpn() {
        saveSettings()
        if (BypassVpnService.isRunning) {
            val stopIntent = Intent(this, BypassVpnService::class.java).apply {
                action = BypassVpnService.ACTION_STOP
            }
            startService(stopIntent)
            return
        }

        if (nodes.isEmpty()) {
            Toast.makeText(this, "Hãy nhấn '1. Săn IP & Test' hoặc dán link riêng trước.", Toast.LENGTH_SHORT).show()
            return
        }
        val idx = if (selectedIndex in nodes.indices) selectedIndex else 0
        val node = nodes[idx]
        val cfg = NodeEngine.buildXrayConfig(node, currentOptions(), forDelayTest = false)
        val label = "[${node.country}] ${node.host}:${node.port}"

        val prep = VpnService.prepare(this)
        if (prep != null) {
            pendingConfig = cfg
            pendingLabel = label
            vpnPermissionLauncher.launch(prep)
        } else {
            launchVpnService(cfg, label)
        }
    }

    private fun launchVpnService(configJson: String, label: String) {
        val intent = Intent(this, BypassVpnService::class.java).apply {
            action = BypassVpnService.ACTION_START
            putExtra(BypassVpnService.EXTRA_CONFIG, configJson)
            putExtra(BypassVpnService.EXTRA_LABEL, label)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun checkExitIp() {
        appendLog("Đang kiểm tra IP đầu ra thực tế qua đường hầm VPN...")
        bgExecutor.execute {
            runCatching {
                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", NodeEngine.HTTP_PORT))
                val conn = (URL("http://ip-api.com/json").openConnection(proxy) as HttpURLConnection).apply {
                    connectTimeout = 9000
                    readTimeout = 9000
                }
                val txt = conn.inputStream.bufferedReader().use { it.readText() }
                val obj = JSONObject(txt)
                val ip = obj.optString("query")
                val country = obj.optString("country")
                val cc = obj.optString("countryCode")
                val isp = obj.optString("isp")
                runOnUiThread {
                    appendLog("IP ĐẦU RA: $ip | Quốc gia: $country ($cc) | ISP: $isp")
                }
            }.onFailure {
                runOnUiThread {
                    appendLog("Kiểm tra IP thất bại (node có thể đã chậm/chặn, hãy chọn node khác có dấu ✓): ${it.message}")
                }
            }
        }
    }

    private fun updateConnectionUi(running: Boolean) {
        if (running) {
            statusText.text = "● ĐÃ KẾT NỐI: ${BypassVpnService.currentLabel}"
            statusText.setTextColor(Color.parseColor("#4ADE80"))
            btnToggle.text = "Ngắt VPN"
        } else {
            statusText.text = "● Chưa kết nối"
            statusText.setTextColor(Color.parseColor("#CBD5E1"))
            btnToggle.text = "2. Kết nối VPN"
        }
    }

    private fun formatRate(bytesPerSec: Long): String {
        return when {
            bytesPerSec >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB/s", bytesPerSec / (1024.0 * 1024.0))
            bytesPerSec >= 1024 -> String.format(Locale.US, "%.1f KB/s", bytesPerSec / 1024.0)
            else -> "$bytesPerSec B/s"
        }
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    private fun appendLog(msg: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logText.append("[$time] $msg
")
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        BypassVpnService.stateListener = null
        BypassVpnService.statsListener = null
        bgExecutor.shutdownNow()
        super.onDestroy()
    }
}
