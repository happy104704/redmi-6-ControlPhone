package com.techbao.controlphone

/*
 * LanBridge —— 一台手环控制多台手机（局域网接力）
 *
 * 背景：手环只与"绑定手机"（记作 A）通过小米穿戴通道相连，链路无法同时连第二台手机。
 * 因此在 A 上做一层局域网接力：手环发出的帧到达 A 后，A 按当前"控制目标"决定
 *   ① 目标=本机  → 与原来完全一致，本机无障碍服务执行；
 *   ② 目标=局域网内另一台手机（记作 B）→ 直接把原始帧原样转发给 B，
 *      B 用自己的无障碍服务执行，执行回执/电量/手势配置等下行帧再由 B 写回 A，
 *      A 原封不动送给手环。手环侧协议零改动，它不知道自己在控制哪台手机。
 *
 * 传输：UDP 8767 广播做发现（3s 一次），TCP 8768 做控制通道（换行分帧 JSON）。
 * 配对：被控端生成 6 位配对码显示在界面上，控制端输入后建立连接；
 *      被控端可整体关闭"允许被控"。
 *
 * 报文（TCP，每行一个 JSON）：
 *   A->B  {"op":"hello","name":"<A机型>","pin":"<B的配对码>","v":1}
 *   B->A  {"op":"welcome","name":"<B机型>","battery":78}
 *   B->A  {"op":"denied","reason":"..."}
 *   A->B  {"op":"frame","path":"controlphone","payload":"<手环原始帧>"}
 *   B->A  {"op":"frame","path":"controlphone","payload":"<下行原始帧>"}
 */

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.random.Random

/** 局域网里发现的一台对端手机 */
data class PeerDevice(
    val ip: String,
    val name: String,
    val port: Int,
    val allowRemote: Boolean,
    val battery: Int = -1,
    val lastSeen: Long = System.currentTimeMillis(),
    val connected: Boolean = false
) {
    val id: String get() = ip
    val title: String get() = if (battery >= 0) "$name  ·  $battery%" else name
}

/** 已建立的控制连接（A 视角） */
data class PeerConnection(
    val name: String,
    val ip: String,
    val battery: Int,
    val since: Long = System.currentTimeMillis()
)

class LanBridge(
    private val context: Context,
    private val scope: CoroutineScope,
    private val bridge: WearableBridge
) {

    companion object {
        private const val LOG_TAG = "ControlService"

        const val DISCOVERY_PORT = 8767
        const val TCP_PORT = 8768

        private const val PREF = "multi_device"
        private const val KEY_TARGET = "target_ip"
        /** 目标机的名字：IP 会变（DHCP/随机 MAC 换 MAC 后重发地址），名字是稳定的锚点 */
        private const val KEY_TARGET_NAME = "target_name"
        private const val KEY_PIN = "my_pin"
        private const val KEY_ALLOW = "allow_remote"
        private const val KEY_PEER_PIN_PREFIX = "pin_"
        private const val MAGIC = "CPD1"
    }

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 手环帧从对端手机进来时回调（本机做被控端时） */
    var onInboundFrame: ((path: String, raw: String) -> Unit)? = null

    private val _peers = MutableStateFlow<List<PeerDevice>>(emptyList())
    val peers: StateFlow<List<PeerDevice>> = _peers

    private val _connection = MutableStateFlow<PeerConnection?>(null)
    val connection: StateFlow<PeerConnection?> = _connection

    /** 当前控制目标 IP；null / "" 表示控制本机 */
    private val _target = MutableStateFlow<String?>(prefs.getString(KEY_TARGET, null)?.takeIf { it.isNotBlank() })
    val target: StateFlow<String?> = _target

    /** 正在控制本机的对端名字（本机做被控端时显示） */
    private val _controller = MutableStateFlow<String?>(null)
    val controller: StateFlow<String?> = _controller

    /** 连接失败原因（界面上给个提示） */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    private var peerConn: Conn? = null          // A 角色：连出去的那条
    private var controllerConn: Conn? = null    // B 角色：连进来的那条
    private val ioLock = Any()
    private var started = false

    val myName: String get() = "${Build.MANUFACTURER.ifBlank { "手机" }} ${Build.MODEL}".trim()

    // ==================== 生命周期 ====================

    fun start() {
        if (started) return
        started = true
        discoveryBroadcastLoop()
        discoveryReceiveLoop()
        serverLoop()
        clientLoop()
        refreshOutboundTap()
        watchTargetMove()
    }

    /**
     * 目标机的 IP 变了（重启 / 路由器重新分配 / 随机 MAC 换地址）时自动跟随。
     * 之前只把「目标」记成 IP，IP 一变就永远连不上，表现就是"局域网里找不到那台手机"。
     * 这里以设备名为锚：发现列表里出现同名、且允许被控的对端，就把目标搬过去。
     */
    private fun watchTargetMove() {
        scope.launch {
            _peers.collect { list ->
                val cur = _target.value ?: return@collect
                if (list.any { it.ip == cur }) return@collect
                val wanted = prefs.getString(KEY_TARGET_NAME, "")?.trim().orEmpty()
                if (wanted.isEmpty()) return@collect
                val moved = list.firstOrNull { it.name.equals(wanted, ignoreCase = true) && it.allowRemote }
                    ?: return@collect
                Log.i(LOG_TAG, "TARGET moved $cur -> ${moved.ip} ($wanted)")
                val pin = peerPin(cur)
                if (pin.isNotEmpty()) {
                    rememberPeerPin(moved.ip, pin)
                    forgetPeerPin(cur)
                }
                setTarget(moved.ip)
            }
        }
    }

    fun stop() {
        started = false
        runCatching { peerConn?.close() }
        runCatching { controllerConn?.close() }
        peerConn = null
        controllerConn = null
        bridge.outboundTap = null
    }

    // ==================== 配置 ====================

    /** 本机配对码：首次访问生成 6 位数字 */
    fun myPin(): String {
        val saved = prefs.getString(KEY_PIN, null)
        if (saved != null && saved.length == 6) return saved
        val pin = "%06d".format(Random.nextInt(0, 1_000_000))
        prefs.edit().putString(KEY_PIN, pin).apply()
        return pin
    }

    fun rotatePin(): String {
        val pin = "%06d".format(Random.nextInt(0, 1_000_000))
        prefs.edit().putString(KEY_PIN, pin).apply()
        return pin
    }

    fun allowRemote(): Boolean = prefs.getBoolean(KEY_ALLOW, true)

    fun setAllowRemote(allow: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW, allow).apply()
        if (!allow) {
            // 关掉被控就立即断开正在控制本机的那台
            runCatching { controllerConn?.send(buildJsonObject {
                put("op", "denied"); put("reason", "对端已关闭被控")
            }.toString()) }
            runCatching { controllerConn?.close() }
            controllerConn = null
            _controller.value = null
            refreshOutboundTap()
        }
    }

    /** 选择控制目标：null = 本机；ip = 那台手机 */
    fun setTarget(ip: String?) {
        val clean = ip?.takeIf { it.isNotBlank() }
        val name = clean?.let { target -> _peers.value.firstOrNull { it.ip == target }?.name }
            ?: clean?.let { target -> _connection.value?.takeIf { it.ip == target }?.name }
        prefs.edit()
            .putString(KEY_TARGET, clean ?: "")
            .putString(KEY_TARGET_NAME, name ?: "")
            .apply()
        _target.value = clean
        _lastError.value = null
        runCatching { peerConn?.close() }
        peerConn = null
        _connection.value = null
        refreshOutboundTap()
        Log.i(LOG_TAG, "TARGET set to ${clean ?: "本机"}")
    }

    /** 记住对端配对码（下次自动连） */
    fun rememberPeerPin(ip: String, pin: String) {
        prefs.edit().putString(KEY_PEER_PIN_PREFIX + ip, pin).apply()
    }

    /** 这台设备之前配过、且配对码还在：UI 直接给「控制」，不用再输入 */
    fun hasPeerPin(ip: String): Boolean = peerPin(ip).isNotEmpty()

    /** 忘记对端配对码（对端换了码/拒绝时用） */
    fun forgetPeerPin(ip: String) {
        prefs.edit().remove(KEY_PEER_PIN_PREFIX + ip).apply()
    }

    private fun peerPin(ip: String): String =
        prefs.getString(KEY_PEER_PIN_PREFIX + ip, "") ?: ""

    // ==================== 帧转发 ====================

    /** A 角色：把一帧交给目标手机。已连接返回 true（调用方就不再本地执行） */
    fun sendToPeer(path: String, raw: String): Boolean {
        val conn = peerConn ?: return false
        return runCatching {
            conn.send(buildJsonObject {
                put("op", "frame"); put("path", path); put("payload", raw)
            }.toString())
            true
        }.getOrElse {
            Log.w(LOG_TAG, "FORWARD failed: ${it.message}")
            false
        }
    }

    /** 是否正在把控制权交给别的手机 */
    fun isRemoteTarget(): Boolean = _target.value != null

    /**
     * B 角色：把本机所有下行帧改道写回控制方，而不是走穿戴通道。
     * 只有"本机没有被设置成去控制别人"时才生效，避免双角色互抢。
     */
    private fun refreshOutboundTap() {
        val conn = controllerConn
        bridge.outboundTap = if (conn != null && _target.value == null) { path, payload ->
            runCatching {
                conn.send(buildJsonObject {
                    put("op", "frame"); put("path", path); put("payload", payload)
                }.toString())
                true
            }.getOrDefault(false)
        } else null
    }

    /** 当前目标手机的信息（用于界面/日志） */
    fun targetLabel(): String {
        val ip = _target.value ?: return "本机"
        val name = _peers.value.firstOrNull { it.ip == ip }?.name
            ?: _connection.value?.takeIf { it.ip == ip }?.name
        return name ?: ip
    }

    /** 循环切换：本机 → 各在线设备 → 本机（手环手势 switch_device 用） */
    fun cycleTarget(): String {
        val list = _peers.value.map { it.ip }
        val cur = _target.value
        val next = when {
            cur == null -> list.firstOrNull()
            else -> {
                val i = list.indexOf(cur)
                if (i >= 0 && i + 1 < list.size) list[i + 1] else null
            }
        }
        setTarget(next)
        return if (next == null) "本机" else targetLabel()
    }

    // ==================== UDP 发现 ====================

    private fun discoveryBroadcastLoop() {
        scope.launch(Dispatchers.IO) {
            val sock = runCatching {
                DatagramSocket(null).apply { reuseAddress = true; broadcast = true }
            }.getOrNull() ?: run {
                _lastError.value = "无法创建广播套接字"
                return@launch
            }
            while (isActive) {
                val body = "$MAGIC|$myName|$TCP_PORT|${if (allowRemote()) 1 else 0}"
                runCatching {
                    val data = body.toByteArray(Charsets.UTF_8)
                    sock.send(DatagramPacket(data, data.size, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT))
                }
                delay(3000)
            }
        }
    }

    private fun discoveryReceiveLoop() {
        scope.launch(Dispatchers.IO) {
            val sock = runCatching {
                DatagramSocket(null as java.net.SocketAddress?).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
            }.getOrNull() ?: run {
                _lastError.value = "8767 端口被占用，设备发现不可用"
                return@launch
            }
            val buf = ByteArray(256)
            while (isActive) {
                val packet = DatagramPacket(buf, buf.size)
                val ok = runCatching { sock.receive(packet) }.isSuccess
                if (!ok) { delay(200); continue }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val parts = text.split('|')
                if (parts.size < 4 || parts[0] != MAGIC) continue
                val ip = packet.address?.hostAddress ?: continue
                if (ip in localIps()) continue     // 自己发的广播
                val name = parts[1]
                val port = parts[2].toIntOrNull() ?: TCP_PORT
                val allow = parts[3] == "1"
                val now = System.currentTimeMillis()
                _peers.update { old ->
                    val kept = old.filter { now - it.lastSeen < 12_000 && it.ip != ip }
                    val prev = old.firstOrNull { it.ip == ip }
                    kept + PeerDevice(
                        ip = ip, name = name, port = port, allowRemote = allow,
                        battery = prev?.battery ?: -1,
                        lastSeen = now,
                        connected = _connection.value?.ip == ip
                    )
                }
            }
        }
    }

    private fun localIps(): Set<String> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .flatMap { Collections.list(it.inetAddresses) }
            .mapNotNull { it.hostAddress }
            .toSet()
    }.getOrDefault(emptySet())

    /**
     * 本机局域网 IPv4（给手环显示"正在控哪台"用）。
     * 优先取内网地址（192.168./10./172.x），没有就退回第一个非回环 IPv4。
     */
    fun localIp(): String? {
        val ipv4 = localIps().filter { it.contains('.') && !it.startsWith("127.") }
        val siteLocal = ipv4.firstOrNull {
            it.startsWith("192.168.") || it.startsWith("10.") ||
                (it.startsWith("172.") && runCatching { it.split('.')[1].toInt() in 16..29 }.getOrDefault(false))
        }
        return siteLocal ?: ipv4.firstOrNull()
    }

    // ==================== TCP 服务端（B 角色） ====================

    private fun serverLoop() {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                val ss = runCatching {
                    ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(TCP_PORT)) }
                }.getOrNull()
                if (ss == null) { delay(2000); continue }
                while (isActive) {
                    val socket = runCatching { ss.accept() }.getOrNull() ?: break
                    scope.launch(Dispatchers.IO) { serve(socket) }
                }
                runCatching { ss.close() }
                delay(1000)
            }
        }
    }

    private suspend fun serve(socket: Socket) {
        val conn = Conn(socket)
        val hello = runCatching { conn.reader.readLine() }.getOrNull()
        if (hello == null) { conn.close(); return }
        val obj = runCatching { json.parseToJsonElement(hello).jsonObject }.getOrNull()
        if (obj == null || obj["op"]?.jsonPrimitive?.content != "hello") { conn.close(); return }

        val name = obj["name"]?.jsonPrimitive?.content ?: "手机"
        val pin = obj["pin"]?.jsonPrimitive?.content ?: ""

        if (!allowRemote()) {
            runCatching { conn.send("""{"op":"denied","reason":"本机未开启被控"}""") }
            conn.close(); return
        }
        if (pin != myPin()) {
            runCatching { conn.send("""{"op":"denied","reason":"配对码不一致"}""") }
            conn.close(); return
        }

        conn.name = name
        synchronized(ioLock) { controllerConn = conn }
        _controller.value = name
        _lastError.value = null
        refreshOutboundTap()

        runCatching {
            conn.send(buildJsonObject {
                put("op", "welcome"); put("name", myName); put("battery", batteryLevel())
            }.toString())
        }
        Log.i(LOG_TAG, "LAN controller attached: $name @ ${socket.inetAddress?.hostAddress}")

        try {
            while (true) {
                val line = runCatching { conn.reader.readLine() }.getOrNull() ?: break
                handleControllerLine(line)
            }
        } finally {
            synchronized(ioLock) { if (controllerConn === conn) controllerConn = null }
            if (controllerConn == null) _controller.value = null
            refreshOutboundTap()
            conn.close()
            Log.i(LOG_TAG, "LAN controller detached: $name")
        }
    }

    private fun handleControllerLine(line: String) {
        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return
        when (obj["op"]?.jsonPrimitive?.content) {
            "frame" -> {
                val path = obj["path"]?.jsonPrimitive?.content ?: WearableBridge.PATH_CONTROL
                val payload = obj["payload"]?.jsonPrimitive?.content ?: return
                onInboundFrame?.invoke(path, payload)
            }
            "ping" -> runCatching { controllerConn?.send("""{"op":"pong"}""") }
            "bye" -> runCatching { controllerConn?.close() }
        }
    }

    // ==================== TCP 客户端（A 角色） ====================

    private fun clientLoop() {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                val ip = _target.value
                if (ip == null) { delay(1500); continue }
                val socket = runCatching {
                    Socket().apply { connect(InetSocketAddress(ip, TCP_PORT), 3000) }
                }.getOrNull()
                if (socket == null) {
                    _lastError.value = "连不上 $ip（检查是否同 Wi-Fi、对端是否开了被控）"
                    _connection.value = null
                    delay(3000)
                    continue
                }
                val conn = Conn(socket)
                synchronized(ioLock) { peerConn = conn }
                val welcomed = runCatching {
                    conn.send(buildJsonObject {
                        put("op", "hello"); put("name", myName); put("pin", peerPin(ip)); put("v", 1)
                    }.toString())
                    val line = conn.reader.readLine() ?: return@runCatching null
                    json.parseToJsonElement(line).jsonObject
                }.getOrNull()

                if (welcomed == null || welcomed["op"]?.jsonPrimitive?.content != "welcome") {
                    val reason = welcomed?.get("reason")?.jsonPrimitive?.content ?: "握手失败"
                    // 对端换了配对码或明确拒绝时，清掉记住的旧码，否则会一直拿错码重连；
                    // 清掉之后 UI 会退回「配对」按钮，让用户重新输一次
                    if (reason.contains("配对") || reason.contains("pin", ignoreCase = true)) {
                        forgetPeerPin(ip)
                    }
                    _lastError.value = reason
                    _connection.value = null
                    runCatching { conn.close() }
                    synchronized(ioLock) { peerConn = null }
                    delay(4000)
                    continue
                }

                val name = welcomed["name"]?.jsonPrimitive?.content ?: ip
                val battery = welcomed["battery"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
                _connection.value = PeerConnection(name = name, ip = ip, battery = battery)
                _lastError.value = null
                _peers.update { old -> old.map { if (it.ip == ip) it.copy(battery = battery, connected = true) else it } }
                Log.i(LOG_TAG, "LAN peer connected: $name @ $ip battery=$battery")

                try {
                    while (isActive) {
                        val line = runCatching { conn.reader.readLine() }.getOrNull() ?: break
                        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                        when (obj["op"]?.jsonPrimitive?.content) {
                            "frame" -> {
                                val path = obj["path"]?.jsonPrimitive?.content ?: WearableBridge.PATH_CONTROL
                                val payload = obj["payload"]?.jsonPrimitive?.content ?: continue
                                bridge.sendRaw(path, payload)
                            }
                            "pong" -> Unit
                            "denied" -> _lastError.value = obj["reason"]?.jsonPrimitive?.content
                        }
                    }
                } finally {
                    runCatching { conn.close() }
                    synchronized(ioLock) { if (peerConn === conn) peerConn = null }
                    _connection.value = null
                    _peers.update { old -> old.map { it.copy(connected = false) } }
                    Log.i(LOG_TAG, "LAN peer disconnected: $ip")
                }
                delay(2000)
            }
        }
    }

    // ==================== 工具 ====================

    fun batteryLevel(): Int = runCatching {
        (context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)

    private class Conn(socket: Socket) {
        val socket: Socket = socket
        var name: String = "手机"
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        private val lock = Any()

        fun send(line: String) {
            synchronized(lock) {
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
        }

        fun close() {
            runCatching { socket.close() }
        }
    }
}
