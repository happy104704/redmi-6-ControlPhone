package com.techbao.controlphone

/*
 * WearableBridge —— 小米穿戴通道封装（还原自 APK 中的 r0/s1 + r0/f1 两个类）
 *
 * 原实现：r0/s1 持有 XMS Wearable 的 ServiceApi/NodeApi/AuthApi/MessageApi，
 *         r0/f1 在其上加"握手 / 重连 / 存活探测 / 帧编解码"。
 *
 * 通信链路（自下而上）：
 *   MessageApi.addListener(path, listener)  <-- 手环快应用 system.interconnect.send
 *   MessageApi.sendMessage(nodeId, bytes)   --> 手环快应用 onMessage
 *   节点由 NodeApi.getConnectedNodes() 枚举，只认 com.mi.health 侧的已授权节点。
 *
 * path 常量来自 APK 字符串表：控制通道 "controlphone"，光标高速通道 "controlphone_cursor"。
 */

import android.content.Context
import android.util.Log
import com.xiaomi.xms.wearable.auth.AuthApi
import com.xiaomi.xms.wearable.auth.Permission
import com.xiaomi.xms.wearable.node.Node
import com.xiaomi.xms.wearable.Wearable
import com.xiaomi.xms.wearable.message.MessageApi
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener
import com.xiaomi.xms.wearable.node.NodeApi
import com.xiaomi.xms.wearable.service.OnServiceConnectionListener
import com.xiaomi.xms.wearable.service.ServiceApi
import com.xiaomi.xms.wearable.tasks.Task
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import java.util.concurrent.atomic.AtomicLong

/** 链路状态机 */
enum class LinkState { DISCONNECTED, CONNECTING, CONNECTED, AWAITING_HANDSHAKE }

/** 手表侧（小米穿戴）对本应用的权限授权状态：原版 r0/s1 会先申请 DEVICE_MANAGER 再建链路 */
enum class AuthState { UNKNOWN, CHECKING, PENDING, GRANTED, DENIED }

class WearableBridge(
    context: Context,
    private val scope: CoroutineScope
) {

    companion object {
        private const val LOG_TAG = "Interconn"

        /** 控制通道（control / tag 业务帧） */
        const val PATH_CONTROL = "controlphone"

        /** 光标 motion 高速通道（独立 listener，避免与控制帧互相阻塞） */
        const val PATH_CURSOR = "controlphone_cursor"

        /** 手环快应用启动页，用于 launchWearApp 拉起手环端 */
        const val WATCH_ENTRY = "/pages/index"

        /** 握手重试节奏（原实现：最多 3 次 count 递进 + 12s 静默自愈） */
        private const val HANDSHAKE_TIMEOUT_MS = 8_000L
        private const val SILENT_RECOVER_MS = 12_000L
    }

    /** 当前实际可用的控制通道名：探测到换个命名形式能注册成功时会切过去 */
    @Volatile
    var activePath: String = PATH_CONTROL
        private set

    /** 通道名探测：每轮 launch 后允许重来一次，避免"第一次猜错就永远不试" */
    @Volatile
    private var altProbed = false

    /** 手环快应用是否已被拉起过：launch 之前 addListener 一定返回 app not installed */
    @Volatile
    private var launched = false

    /**
     * 失败日志节流：前 3 次全记，之后每 5 次记一条。
     * 之前是"记一次就永久闭嘴"，结果 launch 之后的失败全被吞掉，
     * 日志看起来像"没有回调"，实际是"一直在失败"。
     */
    private val listenFailCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val cursorFailCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val probeRuns = java.util.concurrent.atomic.AtomicInteger(0)

    private val appContext = context.applicationContext
    private val serviceApi: ServiceApi by lazy { Wearable.getServiceApi(appContext) }
    private val nodeApi: NodeApi by lazy { Wearable.getNodeApi(appContext) }
    private val messageApi: MessageApi by lazy { Wearable.getMessageApi(appContext) }
    private val authApi: AuthApi by lazy { Wearable.getAuthApi(appContext) }

    /** public：public inline 的 send() 需要访问 */
    val json = Json {
        ignoreUnknownKeys = true
        // 必须 true：手环是按 payload 里的 tag 字段路由到对应 listener 的，
        // encodeDefaults=false 会把 tag（有默认值）整个省掉，手环收到的帧没有 tag，
        // 等于谁都不认识——表现为"手机发了配置，但手环毫无反应"。
        encodeDefaults = true
        explicitNulls = false
    }

    private val _state = MutableStateFlow(LinkState.DISCONNECTED)
    val state: StateFlow<LinkState> = _state

    private val _auth = MutableStateFlow(AuthState.UNKNOWN)
    val authState: StateFlow<AuthState> = _auth

    private val _handshake = MutableStateFlow(0)
    val handshake: StateFlow<Int> = _handshake

    /** 收到的帧计数：>0 就证明"手环→手机"方向是通的，用来区分"完全不通"和"只差握手" */
    private val _rx = MutableStateFlow(0)
    val rxCount: StateFlow<Int> = _rx

    private var linkJob: kotlinx.coroutines.Job? = null

    private val _nodes = MutableStateFlow<List<Node>>(emptyList())
    val nodes: StateFlow<List<Node>> = _nodes

    /** 当前使用的节点 id（多设备时取第一个已连接节点） */
    @Volatile
    var currentNodeId: String? = null
        private set

    /** 手环端是否已完成三次握手（count>=1 视为已连） */
    @Volatile
    var handshakeLevel: Int = 0
        private set(value) {
            field = value
            _handshake.value = value
        }

    /** 是否收到过手环的任何一帧（用于区分"完全不通"与"只差握手协商"） */
    @Volatile
    var peerSeen: Boolean = false
        private set

    private val txSeq = AtomicLong(0)
    private var cursorListener: OnMessageReceivedListener? = null
    private var controlListener: OnMessageReceivedListener? = null

    /** 防止 refreshNodes 被反复触发时重复握手 */
    @Volatile
    private var handshaking = false

    /** 业务帧回调：(tag, 原始 JSON) */
    var onFrame: ((String) -> Unit)? = null

    /** 光标帧回调（原始 JSON） */
    var onCursorFrame: ((String) -> Unit)? = null

    /** 握手状态变化回调 */
    var onHandshakeChange: ((Int) -> Unit)? = null

    /**
     * 下行帧改道钩子：返回 true 表示该帧已被别处消费（不再发往手环）。
     * 本机作为"被控端"时，LanBridge 会把所有下行帧写回控制方手机，
     * 由控制方再原样转给手环，这样手环收到的内容完全一致。
     */
    var outboundTap: ((path: String, payload: String) -> Boolean)? = null

    // ======================= 连接 =======================

    /** 服务连接回调（XMS 1.4 只有 onServiceConnected / onServiceDisconnected 两个无参回调） */
    private val connListener = object : OnServiceConnectionListener {
        override fun onServiceConnected() {
            Log.i(LOG_TAG, "State connected; awaitingHandshake")
            serviceBound = true
            DiagLog.add("SERVICE connected")
            // 关键：listener 必须在 XMS 服务真的连上之后再挂，
            // 否则 addListener 只是排进队列、通道一断就丢了，手环发来的帧永远进不了 onMessageReceived。
            attachListeners(force = true)
            refreshNodes()
        }

        override fun onServiceDisconnected() {
            Log.i(LOG_TAG, "State disconnected")
            serviceBound = false
            DiagLog.add("SERVICE disconnected")
            _state.value = LinkState.DISCONNECTED
            handshakeLevel = 0
            handshaking = false
            listenersAttached = false
            onHandshakeChange?.invoke(0)
        }
    }

    private var started = false
    private var serviceWatchdog: Job? = null

    @Volatile
    private var serviceBound = false

    fun start() {
        // 幂等：App.onCreate 与 MainActivity 都会调用，重复注册会让
        // onServiceConnected 回调多次 → AUTH/LINK/LAUNCH 各跑 N 遍，
        // 多条会话互相 removeListener 把通道顶掉。
        if (started) {
            refreshNodes()
            return
        }
        started = true
        // 这里不再提前 attach：快应用没被拉起时 addListener 必然返回
        // "app not installed"，而且失败是否会占用 SDK 的单 listener 槽并不确定。
        // 统一改成 launch ok 之后再挂，见 startLink。
        DiagLog.add("BRIDGE start")
        refreshNodes()
        serviceApi.registerServiceConnectionListener(connListener)
        startServiceWatchdog()
    }

    /**
     * 服务看门狗：XMS 的穿戴服务没起来时，registerServiceConnectionListener 的回调可能永远不触发，
     * `connectedNodes` 的 Task 也既不成功也不失败 —— 表现就是日志里只有一串 `TX skip: no node`。
     * 这里每 8 秒检查一次：没节点就重挂一次连接监听 + 重新查节点，等系统的穿戴服务恢复后自己接上。
     */
    private fun startServiceWatchdog() {
        serviceWatchdog?.cancel()
        serviceWatchdog = scope.launch {
            var round = 0
            while (true) {
                // 节电：没节点时 8 秒一查（要尽快自愈），节点在了就退到 30 秒
                kotlinx.coroutines.delay(if (currentNodeId != null) 30_000 else 8_000)
                if (currentNodeId != null) { round = 0; continue }
                round++
                DiagLog.add("SERVICE retry #${round} bound=$serviceBound")
                if (!serviceBound) {
                    runCatching { serviceApi.unregisterServiceConnectionListener(connListener) }
                    runCatching { serviceApi.registerServiceConnectionListener(connListener) }
                }
                refreshNodes()
            }
        }
    }

    /** 用户手动"重新连接"：只刷新节点+重新走授权/建链，不重复注册连接监听 */
    fun relink() {
        DiagLog.add("RELINK")
        refreshNodes()
        currentNodeId?.let { id ->
            if (_auth.value == AuthState.GRANTED) startLink(id) else ensurePermission(id)
        }
    }

    fun stop() {
        serviceWatchdog?.cancel()
        serviceWatchdog = null
        runCatching { serviceApi.unregisterServiceConnectionListener(connListener) }
        // XMS 1.4 的 removeListener 与 addListener 一样，参数是 nodeId
        if (controlListener != null) {
            currentNodeId?.let { runCatching { messageApi.removeListener(it) } }
        }
        controlListener = null
        cursorListener = null
        listenersAttached = false
        started = false
        linkJob?.cancel()
        linkJob = null
        _state.value = LinkState.DISCONNECTED
        _auth.value = AuthState.UNKNOWN
        handshakeLevel = 0
        handshaking = false
    }

    @Volatile
    private var listenersAttached = false

    @Synchronized
    private fun attachListeners(force: Boolean = false) {
        if (listenersAttached) return
        val id = currentNodeId ?: run {
            DiagLog.add("LISTEN skip: no node")
            return
        }
        if (force) {
            // 服务重连 / 快应用重启后旧的注册已失效，先按 nodeId 注销再重挂
            runCatching { messageApi.removeListener(id) }
        }
        // 只有 addListener 的回调真的成功才置 true；失败就保持 false，
        // 让握手里的重试逻辑继续尝试。
        listenersAttached = false
        val ctl = OnMessageReceivedListener { _, data ->
            val raw = decodePayload(data)
            if (raw == null) {
                DiagLog.add("RX empty/undecodable")
            } else {
                // 手环所有消息都走同一个 nodeId 通道，靠 tag/action 区分，
                // 所以这里不做双通道拆分：业务全交给 handleIncoming → dispatch。
                handleIncoming(raw)
                // cursor 帧的 motion_ack 回执（手环 transport 依赖它，缺了会判链路丢）
                onCursorFrame?.invoke(raw)
            }
        }
        controlListener = ctl
        cursorListener = null
        // ★ 关键：XMS 官方接口 addListener 的第一个参数是 **nodeId**，不是通道名。
        // 之前传 "controlphone" 被服务端当成一个不存在的设备 → "app not installed"。
        attachPath(id, ctl, isCursor = false)
    }

    /**
     * 注册单个通道，并额外兜底：XMS 有时既不走成功也不走失败（Task 一直挂着），
     * 这种"静默无回调"必须显式记一条，否则日志看起来像什么都没做。
     */
    private fun attachPath(path: String, listener: OnMessageReceivedListener, isCursor: Boolean) {
        val replied = java.util.concurrent.atomic.AtomicBoolean(false)
        DiagLog.add("LISTEN try $path launched=$launched")
        runCatching { messageApi.addListener(path, listener) }
            .onSuccess { t ->
                t.addOnSuccessListener {
                    replied.set(true)
                    if (!isCursor) {
                        listenersAttached = true
                        listenFailCount.set(0)
                        _state.value = LinkState.AWAITING_HANDSHAKE
                    }
                    DiagLog.add("LISTEN ok $path")
                }.addOnFailureListener { e ->
                    replied.set(true)
                    val cnt = if (isCursor) cursorFailCount.incrementAndGet() else listenFailCount.incrementAndGet()
                    val msg = e?.message ?: e?.javaClass?.simpleName ?: "unknown"
                    // 前 3 次全记，之后每 5 次记一条，既能看清时序又不刷屏
                    if (cnt <= 3 || cnt % 5 == 0) {
                        DiagLog.add("LISTEN FAIL $path #$cnt launched=$launched $msg")
                    }
                    if (!isCursor) {
                        listenersAttached = false
                        Log.w(LOG_TAG, "addListener failed", e)
                    }
                }
                scope.launch {
                    kotlinx.coroutines.delay(9_000)
                    if (!replied.get()) DiagLog.add("LISTEN no-callback $path (9s) launched=$launched")
                }
            }
            .onFailure { e -> DiagLog.add("LISTEN throw $path ${e.message}") }
    }

    /**
     * 诊断：服务端是否认为手环上装了"同名快应用"。
     * 原版 r0/s1.j 在建链路前先调 NodeApi.isWearAppInstalled，这里把结果落到日志，
     * 用来区分"包没被认出来"和"包认出来了但通道名不对"。
     */
    private fun probeWearApp() {
        val pkg = appContext.packageName
        DiagLog.add("WEARAPP self=$pkg")
        runCatching { nodeApi.isWearAppInstalled(pkg) }
            .onSuccess { t ->
                t.addOnSuccessListener { r -> DiagLog.add("WEARAPP installed=$r") }
                    .addOnFailureListener { e -> DiagLog.add("WEARAPP check FAIL ${e?.message}") }
            }
            .onFailure { e -> DiagLog.add("WEARAPP throw ${e.message}") }
    }

    private fun refreshNodes() {
        nodeApi.connectedNodes
            .addOnSuccessListener { list ->
                _nodes.value = list
                currentNodeId = list.firstOrNull()?.id
                _state.value = if (currentNodeId != null) LinkState.CONNECTED else LinkState.DISCONNECTED
                _auth.value = if (currentNodeId != null) AuthState.CHECKING else AuthState.UNKNOWN
                Log.i(LOG_TAG, "State connected nodes=${list.size}")
                DiagLog.add("NODES n=${list.size} id=${currentNodeId ?: "-"}")
                // 节点只是"看得见"，真正能不能收发消息取决于 DEVICE_MANAGER 授权
                currentNodeId?.let { ensurePermission(it) }
            }
            .addOnFailureListener { e ->
                Log.w(LOG_TAG, "device query failed", e)
                DiagLog.add("NODES FAIL ${e?.message}")
                _state.value = LinkState.DISCONNECTED
                _auth.value = AuthState.UNKNOWN
            }
    }

    /**
     * 拉起手环端快应用（手环不在前台时，控制帧不会送达）。
     *
     * 必须等 launch 的 Task 真正成功回调后再继续，因为 XMS 的 addListener
     * 在快应用没起来时会直接返回 "app not installed"：
     *   LISTEN FAIL controlphone app not installed
     * 监听没挂上，手环回的帧就全部进不了 onMessageReceived，表现就是 rxCount 恒为 0。
     */
    fun launchWatchApp(onDone: (() -> Unit)? = null) {
        val id = currentNodeId ?: run {
            DiagLog.add("LAUNCH skip: no node")
            onDone?.invoke()
            return
        }
        runCatching { nodeApi.launchWearApp(id, WATCH_ENTRY) }
            .onSuccess { task ->
                task.addOnSuccessListener {
                    DiagLog.add("LAUNCH ok $WATCH_ENTRY")
                    launched = true
                    // 每次成功拉起都允许重新做一次通道名探测：
                    // 之前的探测是在快应用还没起来时做的，全部 app not installed，
                    // 一旦 altProbed 被置 true 就再也没机会重试。
                    altProbed = false
                    onDone?.invoke()
                }.addOnFailureListener { e ->
                    Log.w(LOG_TAG, "launchWearApp failed", e)
                    DiagLog.add("LAUNCH FAIL ${e?.message}")
                    onDone?.invoke()
                }
            }
            .onFailure {
                Log.w(LOG_TAG, "launchWearApp throws", it)
                DiagLog.add("LAUNCH throw ${it.message}")
                onDone?.invoke()
            }
    }

    // ======================= 手表侧授权 =======================

    /**
     * 原版 r0/s1 的真实流程是 checkPermissions → requestPermission → 建链路。
     * 这里直接走 requestPermission：已授权时 XMS 会立即回调成功、不会重复弹框；
     * 未授权时会弹一次"允许控制手表"，点允许才放行双向消息。
     *
     * 少了这一步，XMS 只让节点"可见"（connectedNodes 非空），
     * 但 MessageApi 的双向收发会被拦掉：手机端看着像已连接，手环端握手永远超时。
     */
    fun ensurePermission(nodeId: String? = currentNodeId) {
        val id = nodeId ?: run {
            Log.w(LOG_TAG, "auth skip: no node")
            return
        }
        if (_auth.value == AuthState.PENDING) {
            Log.i(LOG_TAG, "auth pending; waiting user")
            return
        }
        _auth.value = AuthState.PENDING
        Log.i(LOG_TAG, "AUTH request DEVICE_MANAGER node=$id")
        DiagLog.add("AUTH request node=$id")
        runCatching {
            authApi.requestPermission(id, Permission.DEVICE_MANAGER)
        }.onSuccess { task ->
            task.addOnSuccessListener { result ->
                Log.i(LOG_TAG, "AUTH granted result=$result")
                DiagLog.add("AUTH granted")
                _auth.value = AuthState.GRANTED
                startLink(id)
            }.addOnFailureListener { e ->
                Log.w(LOG_TAG, "AUTH denied", e)
                DiagLog.add("AUTH denied ${e?.message}")
                _auth.value = AuthState.DENIED
            }
        }.onFailure { e ->
            Log.w(LOG_TAG, "AUTH request unavailable", e)
            DiagLog.add("AUTH throw ${e.message}")
            _auth.value = AuthState.DENIED
        }
    }

    /** 授权通过后才真正建链路：先把手环快应用拉到前台，起来之后再挂监听、做握手 */
    @Volatile
    private var lastLinkAt = 0L

    private fun startLink(id: String) {
        if (handshakeLevel >= 1) {
            DiagLog.add("LINK already up level=$handshakeLevel")
            return
        }
        // 连点"重新连接"时会被反复触发：5 秒内只放行一次，
        // 否则多次会话互相打断，握手永远走不到第 2 轮。
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastLinkAt < 5_000L) {
            DiagLog.add("LINK skip: throttled")
            return
        }
        lastLinkAt = now
        DiagLog.add("LINK start")
        // 顺序是硬要求：快应用未运行时 addListener 返回 "app not installed"，
        // 必须先 launch，成功回调后再挂监听，否则手环发来的每一帧都会被丢掉。
        launchWatchApp {
            scope.launch {
                // 给手环端快应用冷的启动与通道注册留时间（600ms 仍然太短，
                // 上一版日志里 launch ok 后 1.5s 内 addListener 依旧失败）
                kotlinx.coroutines.delay(1_500)
                // 先问服务端"手环上到底有没有这个包"，结果进日志用于定位 LISTEN FAIL
                probeWearApp()
                kotlinx.coroutines.delay(600)
                attachListeners(force = true)
                // 挂完再补一次：即使第一次失败，这次也在"快应用确已运行"之后
                kotlinx.coroutines.delay(2_000)
                if (!listenersAttached) attachListeners(force = true)
                beginHandshake()
            }
        }
    }

    // ======================= 握手 =======================

    /**
     * 三向握手：手环发 __hs__{count:0}，手机回 __hs__{count:1}，
     * 手环继续 count:2 表示链路彻底就绪。任一方向握手超时则重发 count:0。
     */
    private fun beginHandshake() {
        handshaking = true
        handshakeLevel = 0
        _state.value = LinkState.AWAITING_HANDSHAKE
        linkJob?.cancel()
        linkJob = scope.launch {
            try {
                repeat(3) { attempt ->
                    Log.i(LOG_TAG, "HANDSHAKE_ATTEMPT number=${attempt + 1}")
                    DiagLog.add("HS attempt=${attempt + 1}")
                    if (!listenersAttached) attachListeners(force = true)
                    sendRaw(activePath, """{"tag":"__hs__","count":${attempt},"recoveryPage":1}""")
                    kotlinx.coroutines.delay(HANDSHAKE_TIMEOUT_MS)
                    if (handshakeLevel >= 1) {
                        Log.i(LOG_TAG, "handshake ok level=$handshakeLevel")
                        DiagLog.add("HS ok level=$handshakeLevel")
                        return@launch
                    }
                }
                // 原来这里直接放弃，之后手环再打开也不会重试（SILENT_RECOVER_MS 从没用上）。
                // 改成静默自愈：每 12 秒重发一次 count=0，最多 5 分钟，期间收到任何帧就结束。
                repeat(25) { round ->
                    DiagLog.add("HS retry #${round + 1} rx=${_rx.value}")
                    if (!listenersAttached) attachListeners(force = true)
                    // 手环快应用被系统杀掉、或 launch 完又没跑起来时，只重发 __hs__ 是等不到回包的：
                    // 每 3 轮（约 36 秒）重新拉一次前台，把 app 真正叫起来再握手。
                    if (round % 3 == 2) launchWatchApp { DiagLog.add("HS relaunch ok") }
                    sendRaw(activePath, """{"tag":"__hs__","count":0,"recoveryPage":1}""")
                    kotlinx.coroutines.delay(SILENT_RECOVER_MS)
                    if (handshakeLevel >= 1) {
                        DiagLog.add("HS ok (silent) level=$handshakeLevel")
                        return@launch
                    }
                }
                Log.w(LOG_TAG, "handshake give up")
                DiagLog.add("HS give up")
            } finally {
                handshaking = false
            }
        }
    }

    /** 处理需要传输层立即响应的帧（不进入业务分发） */
    private fun handleIncoming(raw: String) {
        _rx.value = _rx.value + 1
        val tag = runCatching {
            json.parseToJsonElement(raw).jsonObject["tag"]!!.jsonPrimitive.content
        }.getOrNull() ?: run {
            Log.w(LOG_TAG, "Failed to parse message: $raw")
            DiagLog.add("RX parse-fail ${raw.take(120)}")
            return
        }

        Log.d(LOG_TAG, "RX tag=$tag")
        DiagLog.add("RX #${_rx.value} tag=$tag")
        peerSeen = true

        when (tag) {
            Tag.HANDSHAKE -> {
                val count = runCatching {
                    json.parseToJsonElement(raw).jsonObject["count"]!!.jsonPrimitive.content.toInt()
                }.getOrDefault(0)
                Log.i(LOG_TAG, "RX handshake=$count")
                DiagLog.add("RX hs count=$count")
                // 收到握手帧本身就证明"手环→手机"通了；手环发 count=0 是在问"你在吗"，
                // 此时不能再把等级压回 0，否则卡片会一直停在"握手未完成"。
                handshakeLevel = maxOf(count, 1)
                onHandshakeChange?.invoke(handshakeLevel)
                _state.value = LinkState.CONNECTED
                // 手环 count<2 时回推一级，帮助其确认手机在线
                if (count < 2) {
                    // ackVersion=1 / motionAckVersion=3 是手环 transport.peerReady(ackVersion,
                    // motionAckVersion) 的入参：ackVersion 必须严格等于 1 才启用"送达确认"，
                    // motionAckVersion>=3 才进入 window 流式（24 帧在飞 + 2.5s 窗口）。
                    // 缺了这两个字段，手环会认为本机不支持确认，motion 帧一律超时 stall。
                    sendRaw(
                        activePath,
                        """{"tag":"__hs__","count":${count + 1},"recoveryPage":1,"ackVersion":1,"motionAckVersion":3}"""
                    )
                }
                return
            }
            Tag.TRANSPORT_ACK, Tag.MOTION_ACK -> {
                /* 手环对手机下行帧的确认；手机端只在诊断计数里使用，不产生业务动作 */
                return
            }
        }

        // 必须先回确认，再执行业务：手环是按"确认"推进滑动窗口的，
        // 后回会让下一批 motion 帧卡在 pending 里（表现为手势断续、点了没反应）。
        ackInbound(raw)

        onFrame?.invoke(raw)
    }

    // ======================= 发送 =======================

    /** ack 日志只记前 20 条（motion 帧 30+ 条/秒，全记会把环形日志刷爆） */
    private val ackLogCount = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 回手环传输层的确认。对应手环 app.js 两个类的 acknowledge 入参：
     *  - transport（模块 403）: acknowledge({ run, id, ids }) ← 字段 run/id/ids
     *  - motion（模块 359）  : acknowledge({ run, seq })    ← 字段 run/seq
     * `run` 必须与手环侧严格相等（手环 run 是 "base36-base36" 字符串），所以这里用
     * JsonElement.toString() 原样回写，不能强制加引号或转数字。
     */
    private fun ackInbound(raw: String) {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return

        // ---- motion 流（cursor_move / cursor_swipe 等 32ms 合并帧）----
        val motionRun = obj["motionRun"]
        val seq = obj["seq"]?.jsonPrimitive?.longOrNull
        if (motionRun != null && seq != null) {
            sendAck("""{"tag":"motion_ack","run":$motionRun,"seq":$seq}""")
        }

        // ---- transport 批量帧（platform: 成批手势）----
        val tRun = obj["transportRun"]?.jsonPrimitive?.content
        if (tRun != null) {
            val ids = obj["transportIds"]?.jsonArray
            if (ids != null && ids.isNotEmpty()) {
                val list = ids.joinToString(",") { it.jsonPrimitive.longOrNull?.toString() ?: "0" }
                sendAck("""{"tag":"transport_ack","run":"$tRun","ids":[$list]}""")
            }
            val tid = obj["transportId"]?.jsonPrimitive?.longOrNull
            if (tid != null) {
                sendAck("""{"tag":"transport_ack","run":"$tRun","id":$tid}""")
            }
        }
    }

    /** ack 直发：不参与 LAN 转发、不参与 outboundTap（确认必须由本机回给手环） */
    private fun sendAck(payload: String) {
        val id = currentNodeId ?: return
        messageApi.sendMessage(id, payload.toByteArray(Charsets.UTF_8))
            .addOnSuccessListener {
                if (ackLogCount.getAndIncrement() < 20) DiagLog.add("TX ack ${payload.take(72)}")
            }
            .addOnFailureListener { e -> DiagLog.add("TX ack FAIL ${e?.message}") }
    }

    /** TX ok 日志上游限流计数（握手帧只记前 12 条） */
    private val txLogCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** 原样发送一条 JSON（用于握手 / ack 等固定结构） */
    fun sendRaw(path: String, payload: String) {
        // 被控端：所有下行帧先交给 LAN 接力层写回控制方。
        // 握手帧例外——那属于本机与手环之间的链路协商，不能借道别人的通道。
        if (!payload.contains("\"__hs__\"")) {
            outboundTap?.let { tap -> if (tap(path, payload)) return }
        }
        val id = currentNodeId ?: run {
            Log.w(LOG_TAG, "device unavailable")
            DiagLog.add("TX skip: no node")
            return
        }
        val short = payload.take(90)
        val isHandshake = payload.contains("\"__hs__\"")
        messageApi.sendMessage(id, payload.toByteArray(Charsets.UTF_8))
            .addOnSuccessListener {
                // 握手帧每 8~12 秒一条，全记会把环形日志刷爆、把 LISTEN/RX 顶掉
                if (!isHandshake || txLogCount.getAndIncrement() < 12) {
                    DiagLog.add("TX ok $short")
                }
            }
            .addOnFailureListener { e ->
                Log.w(LOG_TAG, "send failed", e)
                DiagLog.add("TX FAIL ${e?.message} $short")
            }
    }

    /** 发送业务帧（bytes 通道，手环端按 UTF-8 JSON 解析） */
    inline fun <reified T> send(message: T) {
        val text = json.encodeToString(message)
        sendText(text)
    }

    /** 仅供 [send] 使用：统一出口，便于诊断计数 */
    fun sendText(text: String) {
        txSeq.incrementAndGet()
        Log.d(LOG_TAG, "TX bytes=${text.length} total=${txSeq.get()}")
        sendRaw(activePath, text)
    }

    // ======================= 工具 =======================

    /**
     * 手环 send({data: <对象或字符串>}) 经 XMS 转成 byte[] 到达手机。
     *
     * 手环端源码（app.js `_sendHandshake`）实际发的是 **对象**：
     *   conn.send({ data: { tag:"__hs__", count:n, recoveryPage:1, diagnostics:{...} } })
     * 原生层会把它 JSON 化，于是手机收到的是 {"data":{"tag":"__hs__",...}}。
     * 这种包一层的帧必须把内层对象原样取出来，否则 tag 永远解析不到、整帧被丢弃
     * —— 表现就是"手机端收不到手环的握手/手势"，但手机发给手环的帧一切正常。
     */
    private fun decodePayload(bytes: ByteArray?): String? {
        if (bytes == null) return null
        val text = String(bytes, Charsets.UTF_8).trim()
        if (text.isEmpty()) return null
        if (text.startsWith("{")) {
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            if (obj != null && obj["tag"] == null) {
                when (val d = obj["data"]) {
                    is JsonObject -> return d.toString()          // {"data":{...}} → 内层对象
                    is JsonPrimitive -> if (d.isString) return d.content
                    else -> Unit
                }
            }
        }
        return text
    }

    /** 请求手环电量/授权/快捷应用等（供 PhoneControlManager 调用） */
    fun requestFromWatch(tag: String) {
        sendRaw(activePath, """{"tag":"$tag"}""")
    }
}
