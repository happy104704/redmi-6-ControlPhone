package com.techbao.controlphone

/*
 * MainActivity —— 手机端 UI（还原自 MainActivity.kt）
 *
 * 说明：原 APK 的 UI 层是 Compose，7272 个 androidx.compose 类无法从字节码还原成源码。
 * 但 Compose 编译器会把每个 @Composable 的源文件名与行号写进合成类名，
 * 因此"页面/卡片组成"是可以逐个确认的（下表即 dex 中的合成类名 -> 行号）：
 *
 *   MainApp(1166) / BottomNavigationBar(1103) / HomeScreen(1296) / DeviceCard(1425)
 *   BatteryCell(1565) / StorageRow(1589) / StatusCell(1619) / PrimaryActionButton(1627)
 *   CursorTitleGuide(1650) / QuickTiles(1673) / QuickTile(1705) / CursorArrowIcon(1738)
 *   GestureSummaryCard(1754) / LaunchBlockedCard(1807) / BackgroundKilledCard(1840)
 *   KeepAliveBanner(1873) / SetupChecklist(1910) / SetupStepRow(1948) / ConnectionHelpCard(1978)
 *   ControlSettingsScreen(2123) / FeedbackScreen(2274) / LogDialog(2322)
 *   UpdateAvailableDialog(2381) / UpdateDownloadingDialog(2412) / ActivationDialog(2450)
 *   ShortcutSettingsScreen(2556) / AppPickerDialog(2810) / WatchInstallGuideDialog(2928)
 *   KeepAliveGuideDialog(2963) / MineScreen(2998)
 *
 * 本文件按上述结构重写为可读的等价实现：布局与文案保留，像素级样式从略。
 */

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.techbao.controlphone.ui.components.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val app by lazy { application as App }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 原实现 onCreate 里做三件事：读 watch_app_info、下发 cursor_settings、注册广播
        app.manager.sendPhoneBattery()
        app.manager.sendLicenseStatus()

        setContent {
            ControlPhoneTheme {
                MainApp(app)
            }
        }
    }
}

// ============================ 顶层框架 ============================

private enum class Tab { Home, Control, Devices, Mine }

@Composable
fun MainApp(app: App) {
    var tab by remember { mutableStateOf(Tab.Home) }
    var showLog by remember { mutableStateOf(false) }
    val linkState by app.bridge.state.collectAsState()
    val authState by app.bridge.authState.collectAsState()
    val handshake by app.bridge.handshake.collectAsState()
    val rxCount by app.bridge.rxCount.collectAsState()

    val accessibilityOn = remember {
        mutableStateOf(isAccessibilityEnabled(app))
    }

    // 无障碍开关是在系统设置里点的，回到 App 时必须重新读一次，
    // 否则卡片会一直停在"还需开启控制服务"（原实现只在首次组合时求值）。
    LaunchedEffect(Unit) {
        while (true) {
            val now = isAccessibilityEnabled(app)
            if (now != accessibilityOn.value) {
                Log.i("ControlService", "ACCESSIBILITY state=$now")
                accessibilityOn.value = now
            }
            delay(1000)
        }
    }

    Scaffold(
        containerColor = UiToken.Bg,
        bottomBar = {
            BottomNavigationBar(current = tab, onSelect = { tab = it })
        }
    ) { padding ->
        Column(Modifier.padding(padding)) {
            when (tab) {
                Tab.Home -> HomeScreen(
                    app = app,
                    linkState = linkState,
                    authState = authState,
                    handshake = handshake,
                    rxCount = rxCount,
                    accessibilityOn = accessibilityOn.value,
                    onOpenAccessibility = { app.openAccessibilitySettings() },
                    onOpenMiHealth = { app.openMiHealthSettings() },
                    onShowLog = { showLog = true },
                    onOpenDevices = { tab = Tab.Devices }
                )
                Tab.Control -> ControlSettingsScreen(app)
                Tab.Devices -> DevicesScreen(app)
                Tab.Mine -> MineScreen(app)
            }
        }
    }

    if (showLog) {
        LogDialog(onDismiss = { showLog = false })
    }
}

@Composable
private fun BottomNavigationBar(current: Tab, onSelect: (Tab) -> Unit) {
    NavigationBar(
        containerColor = Color(0xFF0A0C11),
        contentColor = UiToken.Sub,
        tonalElevation = 0.dp
    ) {
        NavigationBarItem(
            selected = current == Tab.Home, onClick = { onSelect(Tab.Home) },
            icon = {}, label = { Text("首页") })
        NavigationBarItem(
            selected = current == Tab.Control, onClick = { onSelect(Tab.Control) },
            icon = {}, label = { Text("控制", maxLines = 1) })
        NavigationBarItem(
            selected = current == Tab.Devices, onClick = { onSelect(Tab.Devices) },
            icon = {}, label = { Text("设备", maxLines = 1) })
        NavigationBarItem(
            selected = current == Tab.Mine, onClick = { onSelect(Tab.Mine) },
            icon = {}, label = { Text("我的", maxLines = 1) })
    }
}

// ============================ 首页 ============================

@Composable
private fun HomeScreen(
    app: App,
    linkState: LinkState,
    authState: AuthState,
    handshake: Int,
    rxCount: Int,
    accessibilityOn: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenMiHealth: () -> Unit,
    onShowLog: () -> Unit,
    onOpenDevices: () -> Unit
) {
    val lan = app.manager.lan
    val peers by lan.peers.collectAsState()
    val conn by lan.connection.collectAsState()
    val target by lan.target.collectAsState()
    val appContext = LocalContext.current.applicationContext

    // 状态文案：先看授权，再看握手；connectedNodes 非空只代表"节点可见"，不代表通道通了
    val title = when {
        authState == AuthState.PENDING -> "等待你在手机上允许控制手表"
        authState == AuthState.DENIED -> "手表授权被拒绝"
        handshake >= 1 && accessibilityOn -> "已连接，可以遥控"
        handshake >= 1 && !accessibilityOn -> "已连接，还需开启控制服务"
        linkState == LinkState.CONNECTED || linkState == LinkState.AWAITING_HANDSHAKE -> "已找到手表，握手未完成"
        else -> "未连接手表"
    }
    val ok = handshake >= 1 && accessibilityOn

    val targetPeer = peers.firstOrNull { it.ip == target }
    val place = if (target == null) "本机" else (targetPeer?.name?.takeIf { it.isNotBlank() } ?: lan.targetLabel())
    val ipText = if (target == null) (lan.localIp() ?: "IP 未获取") else (conn?.ip ?: target!!)
    val battery = if (target == null) lan.batteryLevel() else (targetPeer?.battery ?: -1)
    val batteryText = if (battery in 0..100) " · 电量 $battery%" else ""

    val actionText = when {
        !accessibilityOn -> "去开启控制服务"
        authState == AuthState.DENIED -> "重新申请手表授权"
        handshake < 1 -> "重新连接手表"
        else -> "重新连接"
    }
    val action = {
        when {
            !accessibilityOn -> onOpenAccessibility()
            authState == AuthState.DENIED -> {
                DiagLog.add("USER re-auth")
                app.bridge.ensurePermission()
            }
            else -> {
                DiagLog.add("USER relink")
                app.bridge.relink()
            }
        }
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { PageTitle("遥控手机") }

        // 一张卡收完：状态 + 目标 + 电量 + IP + 主按钮
        item {
            HeroCard(
                ok = ok,
                title = title,
                subtitle = "$place · $ipText$batteryText",
                buttonText = actionText,
                onButton = { action() }
            )
        }

        item { SectionLabel("快捷应用") }
        item { GroupCard { QuickTiles(app) } }

        // 只在出问题时提醒，不再常驻整卡
        item {
            InsetPanel {
                Text("连接容易断开？", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = UiToken.Text)
                Text(
                    "多半是系统清理了小米运动健康的后台。允许自启动并锁定后台即可。",
                    fontSize = 11.5.sp, color = UiToken.Hint,
                    lineHeight = 16.sp, modifier = Modifier.padding(top = 5.dp)
                )
                Spacer(Modifier.height(9.dp))
                PillButton("去设置") { onOpenMiHealth() }
            }
        }

        if (!accessibilityOn) {
            item { SectionLabel("使用前准备") }
            item {
                GroupCard {
                    ListRow("开启无障碍控制服务", "手环的滑动和点击要靠它落到手机上") {
                        PillButton("去开启") { onOpenAccessibility() }
                    }
                    RowDivider()
                    ListRow("加入后台白名单", "小米运动健康需要常驻，否则一锁屏就断") {
                        PillButton("去设置") { onOpenMiHealth() }
                    }
                }
            }
        }

        item { SectionLabel("工具") }
        item {
            GroupCard {
                ListRow("运行日志", "排查连接与手势问题") {
                    PillButton("查看") { onShowLog() }
                }
                RowDivider()
                // v1.16.0：碰 NFC 标签唤醒/解锁绑定的电脑（独立页面，避免把首页撑爆）
                ListRow("NFC 解锁电脑", "手机碰标签，局域网唤醒或锁定本机电脑") {
                    PillButton("打开") {
                        runCatching {
                            appContext.startActivity(
                                Intent(appContext, NfcUnlockActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                }
            }
        }

        item { SectionLabel("当前控制目标") }
        item {
            GroupCard {
                ListRow(
                    title = place,
                    subtitle = if (target == null)
                        "手环的指令在本机执行$batteryText"
                    else
                        "手环的指令转发到 $ipText$batteryText"
                ) {
                    if (target == null) {
                        TagBadge("本机")
                    } else {
                        PillButton("切换") { onOpenDevices() }
                    }
                }
            }
        }
        item { FootNote("在「设备」页可以选择要控制哪一台手机；同一 Wi-Fi 下会自动发现。") }
    }
}

@Composable
private fun QuickTiles(app: App) {
    val repo = remember { ShortcutRepository(app) }
    GroupCard("快捷应用") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            repo.snapshot().filter { it.configured }.forEach { item ->
                QuickTile(item.label) { app.manager.openShortcut(item.slot) }
            }
        }
        FootNote("在「控制设置 → 快捷应用」里可自定义每个快捷位对应的应用")
    }
}

@Composable
private fun QuickTile(label: String, onClick: () -> Unit) {
    AssistChip(onClick = onClick, label = { Text(label) })
}

// ============================ 控制设置 ============================

@Composable
private fun ControlSettingsScreen(app: App) {
    val sp = remember { app.getSharedPreferences(ShortcutRepository.PREF_CURSOR, 0) }

    // 三档参数都落到 SharedPreferences，改完立即对本地手势生效
    var cursorSize by remember { mutableStateOf(sp.getInt("cursor_size_dp", 32)) }      // 16/24/32
    var stepDp by remember { mutableStateOf(sp.getInt("step_dp", 12)) }                 // 8/12/20
    var swipePercent by remember { mutableStateOf(sp.getInt("swipe_distance_percent", 80)) } // 60/80/100
    var commentSpeed by remember { mutableStateOf(sp.getInt("comment_scroll_speed", 2)) }    // 1/2/3

    var cursorMode by remember { mutableStateOf(sp.getBoolean("cursor_mode_enabled", false)) }
    var screenOn by remember { mutableStateOf(sp.getBoolean("keep_screen_on", false)) }
    var disconnectAlert by remember { mutableStateOf(sp.getBoolean("disconnect_vibration", true)) }

    var gestureSlot by remember { mutableStateOf<String?>(null) }
    var gestureMap by remember { mutableStateOf(app.manager.gestureMap()) }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { PageTitle("控制设置") }

        // ---------- 鼠标光标 ----------
        item { SectionLabel("鼠标光标") }
        item {
            GroupCard {
                ToggleRow(
                    title = "手环鼠标模式",
                    subtitle = "在手环上滑动控制手机光标；长按手环顶部标题也可快捷开关",
                    checked = cursorMode
                ) { on ->
                    cursorMode = on
                    app.manager.setCursorMode(on)
                }
                RowDivider()
                SectionLabel("光标大小")
                SegmentedSelector(
                    options = listOf("小", "中", "标准"),
                    selected = when (cursorSize) { 16 -> 0; 24 -> 1; else -> 2 }
                ) { i ->
                    cursorSize = listOf(16, 24, 32)[i]
                    sp.edit().putInt("cursor_size_dp", cursorSize).apply()
                    app.manager.sendCursorSettings()
                }
                SectionLabel("移动速度")
                SegmentedSelector(
                    options = listOf("精细", "标准", "快速"),
                    selected = when (stepDp) { 8 -> 0; 12 -> 1; else -> 2 }
                ) { i ->
                    stepDp = listOf(8, 12, 20)[i]
                    sp.edit().putInt("step_dp", stepDp).apply()
                    app.manager.sendCursorSettings()
                }
            }
        }
        item { FootNote("光标大小和移动速度调整后立即生效，可以在手环上边滑边试") }

        // ---------- 滑动翻页 ----------
        item { SectionLabel("滑动翻页") }
        item {
            GroupCard {
                SectionLabel("每次滑动的距离")
                SegmentedSelector(
                    options = listOf("短", "标准", "长"),
                    selected = when (swipePercent) { 60 -> 0; 80 -> 1; else -> 2 }
                ) { i ->
                    swipePercent = listOf(60, 80, 100)[i]
                    sp.edit().putInt("swipe_distance_percent", swipePercent).apply()
                    app.manager.sendCursorSettings()
                }
                RowDivider()
                SectionLabel("评论区滚动速度")
                SegmentedSelector(
                    options = listOf("快速", "标准", "更慢"),
                    selected = when (commentSpeed) { 3 -> 0; 2 -> 1; else -> 2 }
                ) { i ->
                    commentSpeed = listOf(3, 2, 1)[i]
                    sp.edit().putInt("comment_scroll_speed", commentSpeed).apply()
                }
            }
        }
        item { FootNote("翻页太快选“短”，一次翻不过去选“长”。不影响鼠标和倍速操作") }
        item { FootNote("在支持的评论区，选得越慢，每次滑动的距离越短。") }

        // ---------- 手势动作 ----------
        item { SectionLabel("手势动作") }
        item {
            GroupCard {
                GestureSlot.ALL.forEachIndexed { index, slot ->
                    if (index > 0) RowDivider()
                    val action = gestureMap[slot.key] ?: slot.defaultAction
                    GestureRow(title = slot.title, action = action) { gestureSlot = slot.key }
                }
            }
        }
        item { FootNote("自定义手势仅在普通遥控模式下生效。把「长按后松手」设为「切换鼠标模式」后，新版手环端也支持长按触摸板退出。旧版请长按顶部标题退出。") }

        // ---------- 手环设置 ----------
        item { SectionLabel("手环设置") }
        item {
            GroupCard {
                ToggleRow(
                    title = "手环屏幕常亮",
                    subtitle = "打开遥控页面时保持手环常亮，与手环同步",
                    checked = screenOn
                ) { on ->
                    screenOn = on
                    app.manager.setWatchToggle("screen_on", on)
                }
                RowDivider()
                ToggleRow(
                    title = "断开震动提醒",
                    subtitle = "手环与手机断开 3 秒后震动并大字提示，与手环同步",
                    checked = disconnectAlert
                ) { on ->
                    disconnectAlert = on
                    app.manager.setWatchToggle("disconnect_alert", on)
                }
            }
        }

        // ---------- 快捷应用 ----------
        item { SectionLabel("快捷应用") }
        item {
            GroupCard {
                ShortcutsGridIcon(app)
            }
        }
    }

    gestureSlot?.let { key ->
        val slot = GestureSlot.ALL.first { it.key == key }
        val current = gestureMap[key] ?: slot.defaultAction
        GesturePickerDialog(
            title = slot.title,
            current = current,
            onDismiss = { gestureSlot = null },
            onPick = { action ->
                app.manager.setGestureAction(key, action)
                gestureMap = app.manager.gestureMap()
                gestureSlot = null
            }
        )
    }
}

/** 一行开关：左标题+说明，右 Switch */
@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp)
            FootNote(subtitle)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** 手势动作行：标题 + 当前动作名 + ›，整行可点 */
@Composable
private fun GestureRow(title: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text(
            GestureCatalog.label(action),
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text("  ›", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 选择某个手势要执行的动作 */
@Composable
private fun GesturePickerDialog(
    title: String,
    current: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        title = { Text(title) },
        text = {
            LazyColumn {
                items(GestureCatalog.ACTIONS) { (action, label) ->
                    TextButton(onClick = { onPick(action) }) {
                        Text(if (action == current) "✓ $label" else label)
                    }
                }
            }
        }
    )
}


@Composable
private fun ShortcutsGridIcon(app: App) {
    val repo = remember { ShortcutRepository(app) }
    var pickerSlot by remember { mutableStateOf<Int?>(null) }
    var version by remember { mutableStateOf(0) }
    val items = remember(version) { repo.snapshot() }

    Column {
        items.forEach { item ->
            ListRow(title = "快捷位 ${item.slot + 1}", subtitle = item.label) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.configured) {
                        TextButton(onClick = {
                            repo.remove(item.slot)
                            app.manager.pushShortcuts()
                            version++
                        }) { Text("清空") }
                    }
                    PillButton("修改") { pickerSlot = item.slot }
                }
            }
        }
        FootNote("共 $MAX_SLOT 个快捷位，点「修改」可从手机全部应用里自由挑选，改完自动同步到手环")
    }

    pickerSlot?.let { slot ->
        AppPickerDialog(
            slot = slot,
            current = if (items.firstOrNull { it.slot == slot }?.configured == true) repo.find(slot)?.packageName else null,
            onDismiss = { pickerSlot = null },
            onPick = { entry ->
                repo.set(slot, entry.pkg, entry.activity)
                app.manager.pushShortcuts()
                version++
                pickerSlot = null
            }
        )
    }
}

// ============================ 应用选择器 ============================

private data class AppEntry(
    val label: String,
    val pkg: String,
    val activity: String?,
    val icon: ImageBitmap?
)

private fun Drawable.toIconBitmap(size: Int): ImageBitmap? = runCatching {
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    setBounds(0, 0, size, size)
    draw(canvas)
    bmp.asImageBitmap()
}.getOrNull()

/**
 * 列出手机上所有"能打开的应用"。
 * 优先用 queryIntentActivities(MAIN/LAUNCHER) 拿到精确入口 Activity；
 * 再用 getInstalledApplications + getLaunchIntentForPackage 补齐没有桌面图标的入口。
 * 两条路径都依赖 manifest 里的 QUERY_ALL_PACKAGES，否则 Android 11+ 只会返回本应用。
 */
private fun loadAllApps(pm: PackageManager, selfPkg: String): List<AppEntry> {
    val byPkg = LinkedHashMap<String, AppEntry>()

    fun labelOf(pkg: String, fallback: CharSequence? = null): String = runCatching {
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().ifBlank { fallback?.toString() ?: pkg }
    }.getOrDefault(fallback?.toString() ?: pkg)

    fun iconOf(pkg: String): ImageBitmap? = runCatching {
        pm.getApplicationIcon(pkg).toIconBitmap(72)
    }.getOrNull()

    runCatching {
        pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            PackageManager.MATCH_ALL
        )
    }.getOrDefault(emptyList()).forEach { ri ->
        val ai = ri.activityInfo ?: return@forEach
        if (ai.packageName == selfPkg) return@forEach
        if (byPkg.containsKey(ai.packageName)) return@forEach
        byPkg[ai.packageName] = AppEntry(
            labelOf(ai.packageName, runCatching { ai.loadLabel(pm) }.getOrNull()),
            ai.packageName, ai.name, iconOf(ai.packageName)
        )
    }

    runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList()).forEach { info ->
        val pkg = info.packageName
        if (pkg == selfPkg || byPkg.containsKey(pkg)) return@forEach
        val launch = runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull() ?: return@forEach
        byPkg[pkg] = AppEntry(
            labelOf(pkg, runCatching { info.loadLabel(pm) }.getOrNull()),
            pkg, launch.component?.className, iconOf(pkg)
        )
    }

    val collator = Collator.getInstance(Locale.CHINA)
    return byPkg.values.sortedWith { a, b -> collator.compare(a.label, b.label) }
}

@Composable
private fun AppPickerDialog(
    slot: Int,
    current: String?,
    onDismiss: () -> Unit,
    onPick: (AppEntry) -> Unit
) {
    val ctx = LocalContext.current
    val pm = ctx.packageManager
    val selfPkg = ctx.packageName

    var query by remember { mutableStateOf("") }
    val all by produceState<List<AppEntry>?>(null, selfPkg) {
        value = withContext(Dispatchers.IO) { loadAllApps(pm, selfPkg) }
    }
    val shown = remember(all, query) {
        val src = all ?: emptyList()
        if (query.isBlank()) src
        else src.filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.94f),
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("快捷位 ${slot + 1} · 选择应用", fontSize = 16.sp, modifier = Modifier.weight(1f))
            }
        },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("搜索应用名或包名", fontSize = 13.sp) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    when {
                        all == null -> "正在读取已安装应用…"
                        else -> "共 ${all!!.size} 个应用" + if (query.isNotBlank()) "，匹配 ${shown.size} 个" else ""
                    },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 6.dp)
                )
                if (all != null && shown.isEmpty()) {
                    Text("没有匹配的应用", fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
                }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(shown, key = { it.pkg }) { entry ->
                        val selected = entry.pkg == current
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { onPick(entry) }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (entry.icon != null) {
                                Image(
                                    bitmap = entry.icon,
                                    contentDescription = null,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.size(36.dp).clip(RoundedCornerShape(8.dp))
                                )
                            } else {
                                Box(Modifier.size(36.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(entry.label, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    entry.pkg, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (selected) {
                                Text("✓", fontSize = 15.sp, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    )
}

// ============================ 设备（一台手环控多台手机） ============================

@Composable
private fun DevicesScreen(app: App) {
    val lan = app.manager.lan
    val peers by lan.peers.collectAsState()
    val conn by lan.connection.collectAsState()
    val target by lan.target.collectAsState()
    val controller by lan.controller.collectAsState()
    val lastError by lan.lastError.collectAsState()

    var allow by remember { mutableStateOf(lan.allowRemote()) }
    var pin by remember { mutableStateOf(lan.myPin()) }
    var pairing by remember { mutableStateOf<PeerDevice?>(null) }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { PageTitle("设备") }

        item { SectionLabel("本机") }
        item {
            GroupCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(lan.myName, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = UiToken.Text)
                            Spacer(Modifier.width(8.dp))
                            TagBadge("本机")
                        }
                        Text(
                            "${lan.localIp() ?: "IP 未获取"} · 电量 ${lan.batteryLevel()}%",
                            fontSize = 11.5.sp, color = UiToken.Hint,
                            modifier = Modifier.padding(top = 5.dp)
                        )
                    }
                }
                RowDivider()
                ToggleRow(
                    title = "允许其他手机控制本机",
                    subtitle = "同一 Wi-Fi 下，对方输入下面的配对码即可接管",
                    checked = allow,
                    onChange = { on ->
                        allow = on
                        lan.setAllowRemote(on)
                    }
                )
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("配对码", fontSize = 13.sp, color = UiToken.Sub)
                        Text(
                            pin,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 6.sp,
                            color = UiToken.Text,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    PillButton("换一个") { pin = lan.rotatePin() }
                }
                controller?.let { who ->
                    RowDivider()
                    ListRow("正在被 $who 控制", "手环的指令现在落在本机执行")
                }
            }
        }

        item { SectionLabel("局域网内的其他手机 · ${peers.size} 台在线") }
        item {
            GroupCard {
                if (peers.isEmpty()) {
                    FootNote("正在搜索…两台手机要连同一个 Wi-Fi，对方的 App 要开着并允许被控。")
                }
                peers.forEachIndexed { index, peer ->
                    if (index > 0) RowDivider()
                    PeerRow(
                        peer = peer,
                        paired = lan.hasPeerPin(peer.ip),
                        current = target == peer.ip,
                        onControl = { lan.setTarget(peer.ip) },
                        onPair = { pairing = peer }
                    )
                }
            }
        }

        if (target != null) {
            item {
                InsetPanel {
                    Text("手环指令正在转发到", fontSize = 12.sp, color = UiToken.Sub)
                    Text(
                        "${lan.targetLabel()} · ${conn?.ip ?: target}",
                        fontSize = 15.sp, fontWeight = FontWeight.Medium, color = UiToken.Text,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    if (conn == null) {
                        FootNote("目标手机还没连上，指令会先退回本机执行，连上后自动切回。")
                    }
                    Spacer(Modifier.height(6.dp))
                    PillButton("切回本机") { lan.setTarget(null) }
                }
            }
        }

        lastError?.let { err -> item { FootNote("最近问题：$err") } }
        item { FootNote("控制方需要连着这条手环，被控方不用。两台都要开启无障碍服务，被控方还要允许「后台弹出界面」。") }
    }

    pairing?.let { peer ->
        PeerPairDialog(peer, onDismiss = { pairing = null }) { code ->
            lan.rememberPeerPin(peer.ip, code)
            lan.setTarget(peer.ip)
            pairing = null
        }
    }
}

@Composable
private fun PeerRow(
    peer: PeerDevice,
    paired: Boolean,
    current: Boolean,
    onControl: () -> Unit,
    onPair: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    peer.name.ifBlank { "未命名手机" },
                    fontSize = 15.sp,
                    color = UiToken.TextDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (current) {
                    Spacer(Modifier.width(8.dp))
                    TagBadge("当前", ok = true)
                }
            }
            Row(Modifier.padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(peer.ip, fontSize = 11.5.sp, color = UiToken.Hint)
                Spacer(Modifier.width(8.dp))
                BatteryBar(peer.battery)
                Spacer(Modifier.width(6.dp))
                Text(
                    if (peer.battery in 0..100) "${peer.battery}%" else "—",
                    fontSize = 11.sp, color = UiToken.Faint
                )
            }
        }
        when {
            current -> TagBadge("控制中", ok = true)
            peer.connected || paired -> PillButton("控制", onControl)
            peer.allowRemote -> PillButton("配对", onPair)
            else -> Text("未开启被控", fontSize = 11.sp, color = UiToken.Faint)
        }
    }
}

@Composable
private fun BatteryBar(level: Int) {
    val w = if (level in 0..100) level else 0
    val color = when {
        level < 0 -> UiToken.Faint
        level <= 20 -> UiToken.Bad
        level <= 50 -> UiToken.Warn
        else -> UiToken.Ok
    }
    Box(
        Modifier
            .width(46.dp).height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(UiToken.Line)
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(w / 100f)
                .background(color, RoundedCornerShape(2.dp))
        )
    }
}
@Composable
private fun PeerPairDialog(peer: PeerDevice, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配对 ${peer.name}") },
        text = {
            Column {
                Text(
                    "在对方手机的「设备 → 本机被控」里看 6 位配对码，输入后就把手环的控制权切到那台手机。",
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = code,
                    onValueChange = { v -> code = v.filter { it.isDigit() }.take(6) },
                    singleLine = true,
                    label = { Text("配对码") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(code) }, enabled = code.length == 6) { Text("连接") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

// ============================ 我的 ============================

@Composable
private fun MineScreen(app: App) {
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { PageTitle("我的") }
        item {
            // 原版此处是「授权」卡片（赞助激活 + 设备码），已随授权体系整体删除
            GroupCard("诊断工具") {
                ListRow(title = "运行日志", subtitle = "复制后发给开发者") { PillButton("查看") { } }
            }
        }
        item {
            GroupCard("关于") {
                val ctx = LocalContext.current
                ListRow(
                    title = "遥控手机 v${BuildConfigLike.versionName(ctx)}（vc${BuildConfigLike.versionCode(ctx)}）",
                    subtitle = "本地构建 · 无授权校验"
                )
                ListRow(title = "开发者", subtitle = "大佬")
                ListRow(title = "手环端", subtitle = "用随包附带的 rpk 安装，需与本 APK 同签名")
            }
        }
    }
}

// ============================ 弹窗 ============================

@Composable
private fun LogDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember {
        mutableStateOf(DiagLog.dump().ifEmpty { "（暂无记录：先点一次「重新连接手表」，再回来看）" })
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("运行日志") },
        text = {
            Column {
                DiagLog.filePath()?.let { p ->
                    Text(
                        "整份日志已同步写入：$p",
                        style = LocalTextStyle.current.copy(fontSize = 9.sp)
                    )
                    Spacer(Modifier.height(6.dp))
                }
                Text(
                    text,
                    maxLines = 16,
                    style = LocalTextStyle.current.copy(fontSize = 11.sp)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val body = buildString {
                    append(text)
                    DiagLog.filePath()?.let { append("\n---\n整份日志文件：").append(it) }
                }
                copyToClipboard(ctx, body)
            }) { Text("复制") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    text = DiagLog.dump().ifEmpty { "（暂无记录）" }
                }) { Text("刷新") }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        }
    )
}

// ============================ 工具 ============================

private fun isAccessibilityEnabled(app: App): Boolean {
    // 服务实例已连上，最可信
    if (ControlAccessibilityService.instance != null) return true

    val expected = "${app.packageName}/${ControlAccessibilityService::class.java.name}"
    val enabled = Settings.Secure.getString(
        app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    // 不同 ROM 记录格式不一：pkg/pkg.Class、pkg/.Class、带大小写差异都算
    return enabled.split(':').any { entry ->
        entry.equals(expected, ignoreCase = true) ||
            (entry.startsWith(app.packageName, ignoreCase = true) &&
                entry.endsWith("ControlAccessibilityService", ignoreCase = true))
    }
}

/** 从应用内环形缓冲取最近日志（不依赖 READ_LOGS，普通应用也能看） */
private fun collectRecentLog(): String = DiagLog.dump()

private fun copyToClipboard(context: android.content.Context, text: String) {
    runCatching {
        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("ControlPhone 日志", text))
    }
}
