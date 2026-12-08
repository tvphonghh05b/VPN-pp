package com.vnjp.bypassvpn

import android.util.Base64
import libv2ray.Libv2ray
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class VpnNode(
    val uri: String,
    val scheme: String, // vless, trojan, vmess, ss
    val user: String,
    val host: String,
    val port: Int,
    val network: String = "tcp", // tcp, ws, grpc, httpupgrade, xhttp
    val security: String = "none", // reality, tls, none
    val sni: String = "",
    val fp: String = "chrome",
    val pbk: String = "",
    val sid: String = "",
    val spx: String = "/",
    val flow: String = "",
    val path: String = "/",
    val wsHost: String = "",
    val serviceName: String = "",
    val xhttpMode: String = "auto",
    val ssMethod: String = "",
    val vmessAlterId: Int = 0,
    val vmessSecurity: String = "auto",
    val remark: String = "",
    val bypassScore: Int = 1,
    var ip: String = "",
    var country: String = "??",
    var tcpLatencyMs: Int = 9999,
    var realDelayMs: Int = -1
) {
    fun effectivePing(): Int = if (realDelayMs > 0) realDelayMs else tcpLatencyMs

    fun displayLine(): String {
        val statusMark = when {
            realDelayMs > 0 -> "✓ ${realDelayMs}ms (Xray)"
            tcpLatencyMs == 0 -> "★ Tự thêm"
            else -> "~ ${tcpLatencyMs}ms (TCP)"
        }
        val netTag = if (network == "xhttp") "XHTTP" else network.uppercase()
        val cleanRemark = remark.ifBlank { "$host:$port" }.take(28)
        return "[$country] ${scheme.uppercase()}/$netTag/${security.uppercase()} • $statusMark
$host:$port • $cleanRemark"
    }
}

data class BypassOptions(
    val enableFragment: Boolean = true,
    val aggressiveFragment: Boolean = false,
    val customSni: String = "",
    val runRealDelayTest: Boolean = true
)

object NodeEngine {

    const val SOCKS_PORT = 10808
    const val HTTP_PORT = 10809
    private const val TEST_URL = "http://www.gstatic.com/generate_204"

    private val DEFAULT_FEEDS = listOf(
        "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/vless.txt",
        "https://raw.githubusercontent.com/MatinGhanbari/v2ray-configs/main/subscriptions/filtered/subs/trojan.txt",
        "https://raw.githubusercontent.com/Alirewa/V2ray-Configs/main/sub1.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub1.txt"
    )

    fun fetchText(urlStr: String, timeoutMs: Int = 12000): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "v2rayNG/1.10.0")
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun safeBase64Decode(input: String): String {
        val cleaned = input.trim().replace("-", "+").replace("_", "/")
        val pad = (4 - cleaned.length % 4) % 4
        val padded = cleaned + "=".repeat(pad)
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    fun decodeSubscriptionLines(raw: String): List<String> {
        var text = raw.trim()
        val hasDirectScheme = text.contains("vless://") ||
            text.contains("trojan://") ||
            text.contains("vmess://") ||
            text.contains("ss://")
        if (!hasDirectScheme) {
            runCatching { text = safeBase64Decode(text) }
        }
        return text.lines()
            .map { it.trim() }
            .filter {
                it.startsWith("vless://") ||
                    it.startsWith("trojan://") ||
                    it.startsWith("vmess://") ||
                    it.startsWith("ss://")
            }
    }

    fun parseNodeUri(rawUri: String): VpnNode? {
        val trimmed = rawUri.trim()
        return when {
            trimmed.startsWith("vless://") || trimmed.startsWith("trojan://") -> parseVlessOrTrojan(trimmed)
            trimmed.startsWith("vmess://") -> parseVmess(trimmed)
            trimmed.startsWith("ss://") -> parseShadowsocks(trimmed)
            else -> null
        }
    }

    private fun parseVlessOrTrojan(rawUri: String): VpnNode? = runCatching {
        val hashIdx = rawUri.indexOf('#')
        val basePart = if (hashIdx >= 0) rawUri.substring(0, hashIdx) else rawUri
        val rawFrag = if (hashIdx >= 0) rawUri.substring(hashIdx + 1) else ""

        val uri = URI(basePart.replace(" ", ""))
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host ?: return null
        val port = uri.port
        if (port <= 0) return null

        val user = URLDecoder.decode(uri.rawUserInfo ?: "", "UTF-8")
        if (user.isBlank()) return null

        val queryMap = mutableMapOf<String, String>()
        (uri.rawQuery ?: "").split("&").forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8").lowercase()
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                queryMap[k] = v
            }
        }

        val rawNet = queryMap["type"]?.lowercase()?.ifBlank { "tcp" } ?: "tcp"
        val net = when (rawNet) {
            "raw" -> "tcp"
            "splithttp" -> "xhttp"
            else -> rawNet
        }
        if (net !in listOf("tcp", "ws", "grpc", "httpupgrade", "xhttp")) return null

        val defaultSec = if (scheme == "trojan") "tls" else "none"
        val security = queryMap["security"]?.lowercase()?.ifBlank { defaultSec } ?: defaultSec
        if (security !in listOf("reality", "tls", "none")) return null
        if (security == "reality" && queryMap["pbk"].isNullOrBlank()) return null

        val remark = runCatching { URLDecoder.decode(rawFrag, "UTF-8") }
            .getOrDefault(rawFrag)
            .ifBlank { "$host:$port" }

        val score = when {
            security == "reality" && net == "xhttp" -> 5
            security == "reality" -> 4
            security == "tls" && net in listOf("xhttp", "ws", "grpc", "httpupgrade") -> 3
            security == "tls" -> 2
            else -> 1
        }

        VpnNode(
            uri = rawUri,
            scheme = scheme,
            user = user,
            host = host,
            port = port,
            network = net,
            security = security,
            sni = queryMap["sni"] ?: queryMap["host"] ?: host,
            fp = queryMap["fp"]?.ifBlank { "chrome" } ?: "chrome",
            pbk = queryMap["pbk"] ?: "",
            sid = queryMap["sid"] ?: "",
            spx = queryMap["spx"] ?: "/",
            flow = queryMap["flow"] ?: "",
            path = queryMap["path"] ?: "/",
            wsHost = queryMap["host"] ?: "",
            serviceName = queryMap["servicename"] ?: "",
            xhttpMode = queryMap["mode"]?.ifBlank { "auto" } ?: "auto",
            remark = remark,
            bypassScore = score
        )
    }.getOrNull()

    private fun parseVmess(rawUri: String): VpnNode? = runCatching {
        val b64 = rawUri.removePrefix("vmess://").trim()
        val json = JSONObject(safeBase64Decode(b64))
        val host = json.optString("add").trim()
        val port = json.optInt("port", json.optString("port").toIntOrNull() ?: 0)
        val user = json.optString("id").trim()
        if (host.isBlank() || port <= 0 || user.isBlank()) return null

        val rawNet = json.optString("net", "tcp").lowercase()
        val net = when (rawNet) {
            "splithttp" -> "xhttp"
            "tcp", "ws", "grpc", "httpupgrade", "xhttp" -> rawNet
            else -> return null
        }
        val tlsVal = json.optString("tls", "").lowercase()
        val security = if (tlsVal == "tls") "tls" else "none"
        val sni = json.optString("sni").ifBlank { json.optString("host").ifBlank { host } }
        val remark = json.optString("ps").ifBlank { "$host:$port" }

        val score = if (security == "tls") 2 else 1

        VpnNode(
            uri = rawUri,
            scheme = "vmess",
            user = user,
            host = host,
            port = port,
            network = net,
            security = security,
            sni = sni,
            fp = json.optString("fp").ifBlank { "chrome" },
            path = json.optString("path").ifBlank { "/" },
            wsHost = json.optString("host"),
            serviceName = json.optString("path"),
            vmessAlterId = json.optInt("aid", 0),
            vmessSecurity = json.optString("scy").ifBlank { "auto" },
            remark = remark,
            bypassScore = score
        )
    }.getOrNull()

    private fun parseShadowsocks(rawUri: String): VpnNode? = runCatching {
        val body = rawUri.removePrefix("ss://")
        val hashIdx = body.indexOf('#')
        val mainPart = if (hashIdx >= 0) body.substring(0, hashIdx) else body
        val rawFrag = if (hashIdx >= 0) body.substring(hashIdx + 1) else ""
        val remark = runCatching { URLDecoder.decode(rawFrag, "UTF-8") }.getOrDefault(rawFrag)

        val cleanMain = mainPart.substringBefore('?')
        val method: String
        val password: String
        val host: String
        val port: Int

        if (cleanMain.contains("@")) {
            val userInfoRaw = cleanMain.substringBefore("@")
            val hostPort = cleanMain.substringAfter("@")
            val decodedUser = if (userInfoRaw.contains(":")) userInfoRaw else safeBase64Decode(userInfoRaw)
            method = decodedUser.substringBefore(":")
            password = decodedUser.substringAfter(":")
            host = hostPort.substringBeforeLast(":").trim('[', ']')
            port = hostPort.substringAfterLast(":").toInt()
        } else {
            val decoded = safeBase64Decode(cleanMain)
            val userInfo = decoded.substringBefore("@")
            val hostPort = decoded.substringAfter("@")
            method = userInfo.substringBefore(":")
            password = userInfo.substringAfter(":")
            host = hostPort.substringBeforeLast(":").trim('[', ']')
            port = hostPort.substringAfterLast(":").toInt()
        }

        if (method.isBlank() || password.isBlank() || host.isBlank() || port <= 0) return null

        VpnNode(
            uri = rawUri,
            scheme = "ss",
            user = password,
            host = host,
            port = port,
            network = "tcp",
            security = "none",
            ssMethod = method,
            remark = remark.ifBlank { "$host:$port" },
            bypassScore = 1
        )
    }.getOrNull()

    private fun hasTargetHint(node: VpnNode): Boolean {
        val up = node.remark.uppercase()
        return up.contains("VN") || up.contains("VIET") || node.remark.contains("🇻🇳") ||
            up.contains("JP") || up.contains("JAPAN") || up.contains("TOKYO") ||
            up.contains("OSAKA") || node.remark.contains("🇯🇵")
    }

    fun scanNodes(
        filterMode: String,
        extraFeeds: List<String>,
        options: BypassOptions,
        onLog: (String) -> Unit
    ): List<VpnNode> {
        val feeds = (extraFeeds + DEFAULT_FEEDS).distinct()
        onLog("Đang tải danh sách node từ ${feeds.size} nguồn...")
        val allUris = mutableListOf<String>()
        for (feed in feeds) {
            runCatching {
                val lines = decodeSubscriptionLines(fetchText(feed))
                allUris.addAll(lines)
            }.onFailure {
                onLog("Bỏ qua nguồn tạm lỗi: ${feed.take(45)}...")
            }
        }

        val seen = HashSet<String>()
        val parsed = mutableListOf<VpnNode>()
        for (u in allUris) {
            val n = parseNodeUri(u) ?: continue
            val key = "${n.scheme}:${n.host}:${n.port}:${n.user}"
            if (seen.add(key)) parsed.add(n)
        }

        val hinted = parsed.filter { hasTargetHint(it) }.sortedByDescending { it.bypassScore }
        val others = parsed.filter { !hasTargetHint(it) }.sortedByDescending { it.bypassScore }
        val candidates = (hinted + others).take(260)

        onLog("Tìm thấy ${parsed.size} node hợp lệ. Đang đo TCP ping ${candidates.size} node ưu tiên...")

        val tcpPool = Executors.newFixedThreadPool(32)
        val tcpTasks = candidates.map { node ->
            Callable<VpnNode?> {
                runCatching {
                    val ip = InetAddress.getByName(node.host).hostAddress ?: return@Callable null
                    node.ip = ip
                    val t0 = System.nanoTime()
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(ip, node.port), 1600)
                    }
                    node.tcpLatencyMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
                    node
                }.getOrNull()
            }
        }

        val alive = tcpPool.invokeAll(tcpTasks, 18, TimeUnit.SECONDS)
            .mapNotNull { fut -> runCatching { if (fut.isDone && !fut.isCancelled) fut.get() else null }.getOrNull() }
        tcpPool.shutdownNow()

        onLog("Có ${alive.size} node phản hồi TCP. Đang tra cứu quốc gia IP (VN/JP)...")
        enrichCountries(alive)

        val filtered = when (filterMode) {
            "VN" -> alive.filter { it.country == "VN" }
            "JP" -> alive.filter { it.country == "JP" }
            "VN_JP" -> alive.filter { it.country == "VN" || it.country == "JP" }
            else -> alive
        }.sortedWith(compareByDescending<VpnNode> { it.bypassScore }.thenBy { it.tcpLatencyMs })
            .take(40)

        if (filtered.isEmpty()) return emptyList()

        if (options.runRealDelayTest) {
            val toVerify = filtered.take(15)
            onLog("Đang kiểm tra kết nối Xray thực tế (Real-Ping) cho ${toVerify.size} node tốt nhất...")
            val verifyPool = Executors.newFixedThreadPool(5)
            val verifyTasks = toVerify.map { node ->
                Callable<Unit> {
                    val delay = measureRealNodeDelay(node, options)
                    node.realDelayMs = delay
                }
            }
            verifyPool.invokeAll(verifyTasks, 20, TimeUnit.SECONDS)
            verifyPool.shutdownNow()

            val verifiedCount = filtered.count { it.realDelayMs > 0 }
            onLog("Xác nhận $verifiedCount/${toVerify.size} node vượt tường lửa thông suốt!")
        }

        return filtered.sortedWith(
            compareByDescending<VpnNode> { it.realDelayMs > 0 }
                .thenByDescending { it.bypassScore }
                .thenBy { it.effectivePing() }
        )
    }

    fun measureRealNodeDelay(node: VpnNode, options: BypassOptions): Int {
        return runCatching {
            val cfg = buildXrayConfig(node, options, forDelayTest = true)
            val delay = Libv2ray.measureOutboundDelay(cfg, TEST_URL)
            if (delay > 0) delay.toInt() else -1
        }.getOrDefault(-1)
    }

    private fun enrichCountries(nodes: List<VpnNode>) {
        val uniqueIps = nodes.map { it.ip }.filter { it.isNotBlank() }.distinct()
        val ipToCc = mutableMapOf<String, String>()

        uniqueIps.chunked(90).forEach { batch ->
            runCatching {
                val payload = JSONArray(batch).toString()
                val conn = (URL("http://ip-api.com/batch?fields=query,countryCode,status")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val resp = conn.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(resp)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    if (obj.optString("status") == "success") {
                        ipToCc[obj.optString("query")] = obj.optString("countryCode", "??")
                    }
                }
            }
        }

        for (n in nodes) {
            val cc = ipToCc[n.ip]
            n.country = if (!cc.isNullOrBlank()) {
                cc
            } else {
                val up = n.remark.uppercase()
                when {
                    n.remark.contains("🇻🇳") || up.contains("VIET") || up.contains("HANOI") || up.contains("HCM") -> "VN"
                    n.remark.contains("🇯🇵") || up.contains("JAPAN") || up.contains("TOKYO") || up.contains("OSAKA") -> "JP"
                    else -> "??"
                }
            }
        }
    }

    fun buildXrayConfig(
        node: VpnNode,
        options: BypassOptions,
        forDelayTest: Boolean = false
    ): String {
        val effectiveSni = options.customSni.trim().ifBlank { node.sni.ifBlank { node.host } }

        val stream = JSONObject().apply {
            put("network", node.network)
            put("security", node.security)
        }

        if (node.security == "reality") {
            stream.put("realitySettings", JSONObject().apply {
                put("serverName", effectiveSni.ifBlank { "www.microsoft.com" })
                put("fingerprint", node.fp.ifBlank { "chrome" })
                put("publicKey", node.pbk)
                put("shortId", node.sid)
                put("spiderX", node.spx.ifBlank { "/" })
            })
        } else if (node.security == "tls") {
            stream.put("tlsSettings", JSONObject().apply {
                put("serverName", effectiveSni)
                put("fingerprint", node.fp.ifBlank { "chrome" })
                put("allowInsecure", true)
            })
        }

        when (node.network) {
            "ws" -> {
                val ws = JSONObject().put("path", node.path.ifBlank { "/" })
                val hostHdr = options.customSni.trim().ifBlank { node.wsHost }
                if (hostHdr.isNotBlank()) {
                    ws.put("headers", JSONObject().put("Host", hostHdr))
                }
                stream.put("wsSettings", ws)
            }
            "grpc" -> {
                stream.put("grpcSettings", JSONObject().apply {
                    put("serviceName", node.serviceName)
                    put("multiMode", false)
                })
            }
            "httpupgrade" -> {
                val hu = JSONObject().put("path", node.path.ifBlank { "/" })
                val hostHdr = options.customSni.trim().ifBlank { node.wsHost }
                if (hostHdr.isNotBlank()) hu.put("host", hostHdr)
                stream.put("httpupgradeSettings", hu)
            }
            "xhttp" -> {
                val xh = JSONObject().apply {
                    put("path", node.path.ifBlank { "/" })
                    put("mode", node.xhttpMode.ifBlank { "auto" })
                }
                val hostHdr = options.customSni.trim().ifBlank { node.wsHost }
                if (hostHdr.isNotBlank()) xh.put("host", hostHdr)
                stream.put("xhttpSettings", xh)
            }
        }

        val useFrag = options.enableFragment && (node.security == "tls" || node.security == "reality")
        if (useFrag) {
            stream.put("sockopt", JSONObject().put("dialerProxy", "fragment"))
        }

        val proxyOutbound = when (node.scheme) {
            "vless" -> {
                val userObj = JSONObject().apply {
                    put("id", node.user)
                    put("encryption", "none")
                    if (node.flow.isNotBlank() && node.network == "tcp") {
                        put("flow", node.flow)
                    }
                }
                JSONObject().apply {
                    put("tag", "proxy")
                    put("protocol", "vless")
                    put("settings", JSONObject().put("vnext", JSONArray().put(
                        JSONObject().apply {
                            put("address", node.host)
                            put("port", node.port)
                            put("users", JSONArray().put(userObj))
                        }
                    )))
                    put("streamSettings", stream)
                }
            }
            "trojan" -> {
                JSONObject().apply {
                    put("tag", "proxy")
                    put("protocol", "trojan")
                    put("settings", JSONObject().put("servers", JSONArray().put(
                        JSONObject().apply {
                            put("address", node.host)
                            put("port", node.port)
                            put("password", node.user)
                        }
                    )))
                    put("streamSettings", stream)
                }
            }
            "vmess" -> {
                JSONObject().apply {
                    put("tag", "proxy")
                    put("protocol", "vmess")
                    put("settings", JSONObject().put("vnext", JSONArray().put(
                        JSONObject().apply {
                            put("address", node.host)
                            put("port", node.port)
                            put("users", JSONArray().put(
                                JSONObject().apply {
                                    put("id", node.user)
                                    put("alterId", node.vmessAlterId)
                                    put("security", node.vmessSecurity.ifBlank { "auto" })
                                }
                            ))
                        }
                    )))
                    put("streamSettings", stream)
                }
            }
            else -> { // ss
                JSONObject().apply {
                    put("tag", "proxy")
                    put("protocol", "shadowsocks")
                    put("settings", JSONObject().put("servers", JSONArray().put(
                        JSONObject().apply {
                            put("address", node.host)
                            put("port", node.port)
                            put("method", node.ssMethod)
                            put("password", node.user)
                        }
                    )))
                }
            }
        }

        val outbounds = JSONArray().put(proxyOutbound)
        if (useFrag) {
            val fragLen = if (options.aggressiveFragment) "1-5" else "10-20"
            val fragInt = if (options.aggressiveFragment) "5-15" else "10-20"
            outbounds.put(JSONObject().apply {
                put("tag", "fragment")
                put("protocol", "freedom")
                put("settings", JSONObject().apply {
                    put("domainStrategy", "UseIP")
                    put("fragment", JSONObject().apply {
                        put("packets", "tlshello")
                        put("length", fragLen)
                        put("interval", fragInt)
                    })
                })
            })
        }
        outbounds.put(JSONObject().apply {
            put("tag", "direct")
            put("protocol", "freedom")
            put("settings", JSONObject().put("domainStrategy", "UseIPv4"))
        })
        outbounds.put(JSONObject().apply {
            put("tag", "block")
            put("protocol", "blackhole")
        })

        val root = JSONObject().apply {
            put("log", JSONObject().put("loglevel", "warning"))
            put("dns", JSONObject().apply {
                put("servers", JSONArray().put("1.1.1.1").put("8.8.8.8"))
                put("queryStrategy", "UseIPv4")
            })
            put("outbounds", outbounds)
        }

        if (forDelayTest) {
            root.put("inbounds", JSONArray())
        } else {
            val inbounds = JSONArray()
                .put(JSONObject().apply {
                    put("tag", "socks-in")
                    put("listen", "127.0.0.1")
                    put("port", SOCKS_PORT)
                    put("protocol", "socks")
                    put("settings", JSONObject().put("udp", true))
                    put("sniffing", JSONObject().apply {
                        put("enabled", true)
                        put("routeOnly", false)
                        put("destOverride", JSONArray(listOf("http", "tls", "quic")))
                    })
                })
                .put(JSONObject().apply {
                    put("tag", "http-in")
                    put("listen", "127.0.0.1")
                    put("port", HTTP_PORT)
                    put("protocol", "http")
                    put("sniffing", JSONObject().apply {
                        put("enabled", true)
                        put("routeOnly", false)
                        put("destOverride", JSONArray(listOf("http", "tls", "quic")))
                    })
                })
            root.put("inbounds", inbounds)
        }

        return root.toString(2)
    }
}
