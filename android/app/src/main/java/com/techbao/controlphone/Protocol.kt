package com.techbao.controlphone

/*
 * 遥控手机 (ControlPhone) 手机端 <-> 手环端 通信协议数据模型
 *
 * 还原依据：APK 内 24 个 @Serializable 类的 $$serializer.<clinit> 中
 * kotlinx.serialization 生成的 SerialDescriptor 字段次序与类型。
 * 字段名、次序、可空性均为原样还原；Kotlin 字段名已按 JSON 名重命名（原为 a,b,c...）。
 *
 * 帧结构：一条消息 = 一个 JSON 对象，必须有 "tag" 字段。
 * 除 "__hs__" / "transport_ack" / "motion_ack" 三个由传输层直接处理的帧外，
 * 其余 tag 由 PhoneControlManager 注册的监听器处理。
 */

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ============================ 传输层公共字段 ============================

/**
 * 所有控制帧共有的可靠投递字段（手环端 transportRun 生成，手机端原样回显在 ack 里）。
 * 1.10 以后手环端对 control / motion 均开启 ack，故 control 帧通常带全这三个字段。
 */
interface Transported {
    /** 36 进制随机 run id，标识"一次手环会话/一次重连周期" */
    val transportRun: String?
    /** run 内自增序号，从 0 起 */
    val transportId: Long?
    /** true 表示该帧需要 transport_ack 确认 */
    val transportBatch: Boolean?
}

// ============================ 手环 -> 手机 ============================

/**
 * 核心控制帧。action 见 [Action]；seq 为手环侧单调递增序号，用于去重与诊断。
 */
@Serializable
data class ControlMessage(
    val tag: String = Tag.CONTROL,
    val action: String,
    val seq: Long = 0,
    /** 手势分组 id：一次"按下-滑动-抬起"共享同一 gesture，用于光标合并与去重 */
    val gesture: Long? = null,
    val motionSeq: Long? = null,
    val cursorSession: Long? = null,
    val modeSession: Long? = null,
    override val transportRun: String? = null,
    override val transportId: Long? = null,
    override val transportBatch: Boolean? = null
) : Transported

/** 手环请求切换/查询鼠标模式 */
@Serializable
data class WatchCursorRequest(
    val tag: String = Tag.CURSOR_MODE_REQUEST,
    val diagnostics: WatchCursorDiagnostics? = null
)

/** 手环请求手机回传当前光标设置（灵敏度、光标大小、步长、滑动距离百分比等） */
@Serializable
data class CursorSettingsRequest(
    val tag: String = Tag.CURSOR_SETTINGS,
    val requestId: Long? = null
)

/** 手环心跳诊断，每 5s 一次，手机端据此判断链路存活 */
@Serializable
data class WatchDiagnosticsMessage(
    val tag: String = Tag.WATCH_DIAGNOSTICS,
    val v: Int = 0,
    val run: String? = null,
    val uptimeMs: Long = 0,
    val lastRxAgeMs: Long = 0,
    val rxCount: Long = 0,
    val txCount: Long = 0,
    val transport: WatchTransportDiagnostics? = null
)

/** 手环前后台切换（进入/退出快应用） */
@Serializable
data class WatchLifecycleMessage(
    val tag: String = Tag.WATCH_LIFECYCLE,
    val event: String,          // "foreground" / "background" / "destroy"
    val userExit: Boolean = false,
    val run: String? = null
)

/** 手环请求手机电量 */
@Serializable
data class PhoneBatteryRequest(val tag: String = Tag.PHONE_BATTERY_REQUEST)

/** 手环请求授权状态 */
@Serializable
data class LicenseStatusRequest(val tag: String = Tag.LICENSE_STATUS_REQUEST)

/** 手环请求快捷应用配置（source 区分是全量拉取还是增量） */
@Serializable
data class ShortcutConfigRequestMessage(
    val tag: String = Tag.SHORTCUT_CONFIG_REQUEST,
    val source: String? = null,
    val iconKeys: List<String> = emptyList()
)

/** 手环为某个快捷位请求图标（base64 PNG） */
@Serializable
data class ShortcutIconRequest(
    val tag: String = Tag.SHORTCUT_ICON_REQUEST,
    val slot: Int,
    val iconKey: String? = null
)

/** 手环请求手势映射表 */
@Serializable
data class GestureConfigRequest(
    val tag: String = Tag.GESTURE_CONFIG_REQUEST,
    val requestId: Long? = null
)

/** 手环设置"断开震动提醒" */
@Serializable
data class DisconnectAlertConfig(
    val tag: String = Tag.DISCONNECT_ALERT_CONFIG,
    val enabled: Boolean,
    val pending: Boolean = false
)

/** 手环设置"保持屏幕常亮" */
@Serializable
data class ScreenOnConfig(
    val tag: String = Tag.SCREEN_ON_CONFIG,
    val enabled: Boolean,
    val pending: Boolean = false
)

/** 手环上报自身 App 信息（版本、机型、电量、存储），手机端用于更新检查与 UI 展示 */
@Serializable
data class WatchAppInfoMessage(
    val tag: String = Tag.WATCH_APP_INFO,
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val requestId: String? = null,
    val brand: String? = null,
    val model: String? = null,
    val product: String? = null,
    val batteryLevel: Int = -1,
    val charging: Boolean = false,
    val storageTotalBytes: Long = 0,
    val storageAvailableBytes: Long = 0
)

/** 三向握手帧：count 0/1/2 递进，手机端按 count 决定回发哪一级 */
@Serializable
data class HandshakeMessage(
    val tag: String = Tag.HANDSHAKE,
    val count: Int,
    val recoveryPage: Int = 1,
    val diagnostics: Map<String, String> = emptyMap()
)

/** 手环收到控制帧后的确认（批量） */
@Serializable
data class TransportAck(
    val tag: String = Tag.TRANSPORT_ACK,
    val run: String? = null,
    val id: Long? = null,
    val ids: List<Long> = emptyList()     // 最多 32 个
)

/** 手环收到 motion 帧后的确认 */
@Serializable
data class MotionAck(
    val tag: String = Tag.MOTION_ACK,
    val run: String? = null,
    val id: Long? = null,
    val ids: List<Long> = emptyList()
)

// ============================ 手机 -> 手环 ============================

/** 手机告知手环当前鼠标模式（enabled/session/motionVersion 等） */
@Serializable
data class PhoneCursorModeMessage(
    val enabled: Boolean,
    val session: Long,
    val requestSeq: Long? = null,
    val message: String? = null,
    val tag: String = Tag.CURSOR_MODE,
    val motionVersion: Int = 0,
    val modeSwitchVersion: Int = 0,
    val lastMotionSeq: Long = 0,
    val lastMotionGesture: Long = 0,
    /** true 表示本次模式切换只允许一次滑动，随后自动退出 */
    val oneShotSwipe: Boolean = false
)

/**
 * 手机电量回传。label = 这台手机的显示名（拼在电量前面），ip = 它在局域网里的 IPv4，
 * 手环顶部靠这两个字段区分"现在控的是哪台手机"。
 */
@Serializable
data class PhoneBatteryStatusMessage(
    val tag: String = Tag.PHONE_BATTERY,
    val level: Int,
    val charging: Boolean,
    val label: String? = null,
    val ip: String? = null
)

/** 「可切换的设备」清单里的一项：ip 为空串 = 本机；active = 当前控制目标 */
@Serializable
data class DeviceListItem(
    val name: String = "",
    val ip: String = "",
    val battery: Int = -1,
    val active: Boolean = false
)

/** 手机 -> 手环：设备清单（手环「更多」页列出来，点一行就切过去） */
@Serializable
data class DeviceListMessage(
    val tag: String = Tag.DEVICE_LIST,
    val items: List<DeviceListItem> = emptyList()
)

/**
 * 授权状态回传。state 取值：trial / licensed / trial_expired / unlicensed / verifying。
 * canControl=false 时手环端会灰掉全部控制入口。
 */
@Serializable
data class PhoneLicenseStatusMessage(
    val tag: String = Tag.LICENSE_STATUS,
    val state: String,
    val message: String? = null,
    val canControl: Boolean = false,
    val expiresAt: Long? = null
)

/** 快捷位配置 */
@Serializable
data class ShortcutAppConfig(
    val slot: Int,
    val label: String,
    val packageName: String,
    val activityName: String? = null
)

/** 快捷位同步（手机 -> 手环） */
@Serializable
data class ShortcutSyncItem(
    val slot: Int,
    val label: String,
    val configured: Boolean,
    val iconKey: String? = null
)

@Serializable
data class ShortcutSyncMessage(
    val tag: String = Tag.SHORTCUT_SYNC,
    val items: List<ShortcutSyncItem> = emptyList(),
    val iconRequestVersion: Int = 0
)

/** 图标下发（base64 PNG，手环写入 internal://files/quick-open-icons/） */
@Serializable
data class ShortcutIconMessage(
    val tag: String = Tag.SHORTCUT_ICON,
    val slot: Int,
    val iconKey: String? = null,
    val iconBase64: String? = null
)

/** 手机告知手环"手机端 App 版本/最新版本" */
@Serializable
data class WatchAppInfoReply(
    val tag: String = Tag.WATCH_APP_INFO,
    val packageName: String,
    val versionCode: Int,
    val versionName: String
)

/**
 * 快捷打开结果回执。
 * 手环 quickOpen 页的匹配条件是 Number(requestId) === pendingId，
 * 缺 requestId 会被直接丢弃 → 手环一直显示"正在打开"直到 10s 超时。
 */
@Serializable
data class QuickOpenResult(
    val tag: String = Tag.QUICK_OPEN_RESULT,
    val requestId: Long = -1L,
    val slot: Int = 0,
    val ok: Boolean = true,
    /** false 表示临时性结果（手环会延长等待窗口继续接受后续回执） */
    val final: Boolean = true,
    val skipped: Boolean = false,
    val message: String? = null
)

// ============================ cursor 子协议 ============================

/**
 * 光标移动包（手环 -> 手机）。motionVersion>=3 时为 window 流式，
 * x/y 为归一化坐标（0..1），end=true 表示本次拖动结束。
 */
@Serializable
data class CursorMotionPacket(
    val gesture: Long,
    val seq: Long,
    val x: Float,
    val y: Float,
    val end: Boolean = false,
    val motionSentAt: Long = 0
)

/** 光标滑动包（手环 -> 手机），dx/dy 为像素/步长单位位移 */
@Serializable
data class CursorSwipePacket(
    val seq: Long,
    val dx: Int,
    val dy: Int,
    val durationMs: Long,
    val motionGesture: Long? = null,
    val motionSeq: Long? = null,
    val verticalScroll: Boolean = false
)

/** motion 通道诊断 */
@Serializable
data class MotionTransportDiagnostics(
    val sent: Long = 0,
    val acked: Long = 0,
    val pending: Int = 0,
    val busy: Long = 0,
    val maxPending: Int = 0,
    val throttled: Long = 0
)

/** 手环光标侧全量诊断（watch_diagnostics.diagnostics 或 cursor_mode_request 内携带） */
@Serializable
data class WatchCursorDiagnostics(
    val v: Int = 0,
    val run: Long = 0,
    val touch: Long = 0,
    val queued: Long = 0,
    val sent: Long = 0,
    val ok: Long = 0,
    val timeout: Long = 0,
    val failed: Long = 0,
    val stale: Long = 0,
    val merged: Long = 0,
    val maxWait: Long = 0,
    val maxCallback: Long = 0,
    val lastSeq: Long = 0,
    val activeMs: Long = 0,
    val pending: Int = 0,
    val transport: WatchTransportDiagnostics? = null
)

/** 手环 transport 层诊断 */
@Serializable
data class WatchTransportDiagnostics(
    val ackVersion: Int = 0,
    val run: String? = null,
    val sent: Long = 0,
    val callbacks: Long = 0,
    val acked: Long = 0,
    val timeouts: Long = 0,
    val busy: Long = 0,
    val pending: Int = 0,
    val maxPending: Int = 0,
    val blocked: Boolean = false,
    val motion: MotionTransportDiagnostics? = null
)

typealias WatchAppInfo = WatchAppInfoMessage

// ============================ 手势映射（gesture_config） ============================

/** 单个手势槽的映射项：label 给手环显示，action 是手机要执行的动作 */
@Serializable
data class GestureActionItem(
    val label: String,
    val action: String
)

/**
 * 手机 -> 手环 的手势映射表。
 * 字段名严格对齐手环 pages/index/index.js 的读法：
 *   t.items.double_tap.label / t.items.long_press.label / t.items.long_press.action
 *   t.items.hold_up.label / hold_down.label / hold_left.label / hold_right.label / t.pressHold
 *
 * 注意：v1.11 手环只用 label 改文案、只用 long_press.action 判断是否"切鼠标模式"，
 * 真正按 action 执行要 v1.12 之后的手环固件。
 *
 * version 必须是 1：手环 index.js 的 gesture_config 监听器第一句就是
 * `if (!t || 1 !== t.version || !t.items || …) return;`，缺 version 会被整帧丢弃。
 */
@Serializable
data class GestureConfigMessage(
    val tag: String = Tag.GESTURE_CONFIG,
    val version: Int = 1,
    val pressHold: Boolean = true,
    val items: Map<String, GestureActionItem> = emptyMap()
)

/** 6 个手势槽：key 即手环 items 的键名，defaultAction 为原版默认动作 */
object GestureSlot {
    const val DOUBLE_TAP = "double_tap"
    const val LONG_PRESS = "long_press"
    const val HOLD_UP = "hold_up"
    const val HOLD_DOWN = "hold_down"
    const val HOLD_LEFT = "hold_left"
    const val HOLD_RIGHT = "hold_right"

    data class Slot(val key: String, val title: String, val defaultAction: String)

    val ALL = listOf(
        Slot(DOUBLE_TAP, "双击屏幕", Action.DOUBLE_TAP),
        Slot(LONG_PRESS, "长按后松手", Action.OPEN_COMMENTS),
        Slot(HOLD_UP, "长按后上滑", Action.SPEED_UP),
        Slot(HOLD_DOWN, "长按后下滑", Action.SPEED_DOWN),
        Slot(HOLD_LEFT, "长按后左滑", Action.SEEK_BACKWARD),
        Slot(HOLD_RIGHT, "长按后右滑", Action.SEEK_FORWARD)
    )
}

/** 手势可绑定的动作清单（action -> 中文名），用于「手势动作」页的下拉 */
object GestureCatalog {
    val ACTIONS: List<Pair<String, String>> = listOf(
        Action.DOUBLE_TAP to "双击",
        Action.OPEN_COMMENTS to "打开评论",
        Action.SPEED_UP to "增加倍速",
        Action.SPEED_DOWN to "降低倍速",
        Action.SEEK_FORWARD to "快进",
        Action.SEEK_BACKWARD to "快退",
        Action.MEDIA_PLAY_PAUSE to "播放/暂停",
        Action.MEDIA_NEXT to "下一首",
        Action.MEDIA_PREVIOUS to "上一首",
        Action.VOLUME_UP to "音量加",
        Action.VOLUME_DOWN to "音量减",
        Action.TOGGLE_MUTE to "静音切换",
        Action.GO_BACK to "返回",
        Action.GO_HOME to "回桌面",
        Action.RECENTS to "最近任务",
        Action.LOCK_SCREEN to "锁屏",
        Action.CLEAN_SCREEN to "清屏",
        Action.TOGGLE_CURSOR to "切换鼠标模式",
        Action.SWITCH_DEVICE to "切换控制设备",
        Action.TAP to "单击",
        Action.NONE to "不执行"
    )

    fun label(action: String): String =
        ACTIONS.firstOrNull { it.first == action }?.second ?: action
}

// ============================ 常量 ============================

/** 消息 tag 全集（与手环端 index.js 中 sendTag / 分支判断一一对应） */
object Tag {
    // 传输层（由 WearableBridge 直接消费，不进入业务分发）
    const val HANDSHAKE = "__hs__"
    const val TRANSPORT_ACK = "transport_ack"
    const val MOTION_ACK = "motion_ack"

    // 手环 -> 手机
    const val CONTROL = "control"
    const val CURSOR_MODE_REQUEST = "cursor_mode_request"
    const val CURSOR_SETTINGS = "cursor_settings"
    const val WATCH_DIAGNOSTICS = "watch_diagnostics"
    const val WATCH_LIFECYCLE = "watch_lifecycle"
    const val PHONE_BATTERY_REQUEST = "phone_battery_request"
    const val LICENSE_STATUS_REQUEST = "license_status_request"
    const val SHORTCUT_CONFIG_REQUEST = "shortcut_config_request"
    const val SHORTCUT_ICON_REQUEST = "shortcut_icon_request"
    const val GESTURE_CONFIG_REQUEST = "gesture_config_request"
    const val DISCONNECT_ALERT_CONFIG = "disconnect_alert_config"
    const val SCREEN_ON_CONFIG = "screen_on_config"
    const val WATCH_APP_INFO = "watch_app_info"

    /** 手环 -> 手机：要一份"可切换的设备清单" */
    const val DEVICE_LIST_REQUEST = "device_list_request"

    // 手机 -> 手环
    const val CURSOR_MODE = "cursor_mode"
    const val PHONE_BATTERY = "phone_battery"
    const val LICENSE_STATUS = "license_status"
    const val SHORTCUT_SYNC = "shortcut_config"   // 手环端监听器名就是 shortcut_config
    const val SHORTCUT_ICON = "shortcut_icon"
    const val QUICK_OPEN_RESULT = "quick_open_result"

    /** 手机 -> 手环：手势映射表（手环 addListener("gesture_config") 消费） */
    const val GESTURE_CONFIG = "gesture_config"

    /** 手环 -> 手机：手势执行结果（本次不处理，仅保证 tag 可识别） */
    const val GESTURE_RESULT = "gesture_result"

    /** 手机 -> 手环：可切换的设备清单（手环「更多」页列出来点选） */
    const val DEVICE_LIST = "device_list"
}

/**
 * 控制动作全集（共 34 个）。
 * 手环端手势识别后只发这 34 个字符串之一；手机端 ControlAccessibilityService 负责执行。
 */
object Action {
    const val TAP = "tap"
    const val DOUBLE_TAP = "double_tap"
    const val SWIPE_UP = "swipe_up"
    const val SWIPE_DOWN = "swipe_down"
    const val SWIPE_LEFT = "swipe_left"
    const val SWIPE_RIGHT = "swipe_right"
    const val HOLD_START = "hold_start"
    const val HOLD_END = "hold_end"
    const val GO_BACK = "go_back"
    const val GO_HOME = "go_home"
    const val RECENTS = "recents"
    const val LOCK_SCREEN = "lock_screen"
    const val KEEP_SCREEN_ON = "keep_screen_on"
    const val MEDIA_NEXT = "media_next"
    const val MEDIA_PREVIOUS = "media_previous"
    const val MEDIA_PLAY_PAUSE = "media_play_pause"
    const val TOGGLE_MUTE = "toggle_mute"
    const val VOLUME_UP = "volume_up"
    const val VOLUME_DOWN = "volume_down"
    const val CLEAN_SCREEN = "clean_screen"
    const val CURSOR_ENTER = "cursor_enter"
    const val CURSOR_EXIT = "cursor_exit"
    const val CURSOR_MOVE = "cursor_move"
    const val CURSOR_SWIPE = "cursor_swipe"
    const val OPEN_COMMENTS = "open_comments"
    const val SPEED_UP = "speed_up"
    const val SPEED_DOWN = "speed_down"
    const val SEEK_FORWARD = "seek_forward"
    const val SEEK_BACKWARD = "seek_backward"
    const val OPEN_DOUYIN = "open_douyin"
    const val OPEN_WECHAT = "open_wechat"
    const val OPEN_XIAOHONGSHU = "open_xiaohongshu"
    const val OPEN_BILIBILI = "open_bilibili"
    const val OPEN_CUSTOM_APP = "open_custom_app"
    const val TOGGLE_CURSOR = "toggle_cursor"

    /** 本地扩展（非原版）：切换"手环当前控制哪台手机"，本机 → 局域网设备 → 本机 */
    const val SWITCH_DEVICE = "switch_device"

    /** 本地扩展（非原版）：按 ip 精确切到某台（ip 为空 = 本机）。手环「更多」页点选设备时用 */
    const val SWITCH_TARGET = "switch_target"

    const val NONE = "none"
}

/** 目标应用包名白名单（评论区自动点击、倍速面板、快捷打开均以此为准） */
object Targets {
    const val DOUYIN = "com.ss.android.ugc.aweme"
    const val DOUYIN_LITE = "com.ss.android.ugc.aweme.lite"
    const val KUAISHOU = "com.smile.gifmaker"
    const val XIAOHONGSHU = "com.xingin.xhs"
    const val BILIBILI = "tv.danmaku.bili"
    const val HONGGUO = "com.phoenix.read"
    const val PILIPLUS = "com.example.piliplus"
    const val WECHAT = "com.tencent.mm"
    const val FANQIE = "com.dragon.read"
    const val LUNA = "com.luna.music"
    const val YOUKU = "com.youku.phone"
    const val SYSTEMUI = "com.android.systemui"
    const val MI_HEALTH = "com.mi.health"

    /** 评论区可用（open_comments 生效）的应用集合 */
    val COMMENT_SUPPORTED = setOf(DOUYIN, DOUYIN_LITE, KUAISHOU, XIAOHONGSHU, BILIBILI, HONGGUO, PILIPLUS)
}
