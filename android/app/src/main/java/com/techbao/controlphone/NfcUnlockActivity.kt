package com.techbao.controlphone

/*
 * NfcUnlockActivity —— 「NFC 解锁电脑」模块（v1.16.0 新增）
 *
 * 流程：
 *   1) 手机碰标签（NFC Reader Mode，只在本页前台有效）；
 *   2) 读 tag.id（UID，十六进制）与 NDEF 文本（可选，形如 CPUNLOCK:192.168.1.10:8769）；
 *   3) UID 与已绑定值一致 → 按「碰一下做什么」决定动作（默认自动：先 GET /status，
 *      锁着就 POST /unlock，开着就 POST /lock —— 一张标签同时当开和关用）
 *      请求头：X-CP-UID / X-CP-TS / X-CP-SIG
 *      SIG = HMAC-SHA256(密钥, "unlock|UID|TS")
 *   4) 电脑侧校验签名 + 时间窗（±60 s）+ UID 白名单，然后唤醒显示器；若装了锁屏解锁组件，
 *
 * 关键限制（写在这里免得以后又踩）：
 *   Windows 的登录界面跑在「安全桌面」上，任何普通进程（包括本模块对端）都无法在锁屏状态下注入按键。
 *   真正的免密解锁要靠电脑端安装「凭据提供程序」（pc-unlock\cp\）：碰标签时对端投放一次性令牌，
 *   登录界面据此自动回填密码并把锁屏解开。没装组件时只做「唤醒屏幕 + 解除屏保」，对端回 state=locked。
 */

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.techbao.controlphone.ui.components.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/* ---------------- 配置存储 ---------------- */

object NfcConfig {
    private const val FILE = "nfc_unlock"
    private const val K_ENABLED = "enabled"
    private const val K_HOST = "host"
    private const val K_PORT = "port"
    private const val K_SECRET = "secret"
    private const val K_UID = "uid"
    private const val K_NAME = "tag_name"
    private const val K_ACTION = "action"

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun host(ctx: Context) = prefs(ctx).getString(K_HOST, "") ?: ""
    fun port(ctx: Context) = prefs(ctx).getString(K_PORT, "8769") ?: "8769"
    fun secret(ctx: Context) = prefs(ctx).getString(K_SECRET, "") ?: ""
    fun boundUid(ctx: Context) = prefs(ctx).getString(K_UID, "") ?: ""
    fun tagName(ctx: Context) = prefs(ctx).getString(K_NAME, "") ?: ""
    fun enabled(ctx: Context) = prefs(ctx).getBoolean(K_ENABLED, true)
    fun action(ctx: Context) = prefs(ctx).getString(K_ACTION, "auto") ?: "auto"

    fun set(ctx: Context, key: String, value: Any?) {
        val e = prefs(ctx).edit()
        when (value) {
            null -> e.remove(key)
            is Boolean -> e.putBoolean(key, value)
            else -> e.putString(key, value.toString())
        }
        e.apply()
    }

    const val P_ENABLED = K_ENABLED
    const val P_HOST = K_HOST
    const val P_PORT = K_PORT
    const val P_SECRET = K_SECRET
    const val P_UID = K_UID
    const val P_NAME = K_NAME
    const val P_ACTION = K_ACTION
}

/* ---------------- 标签与请求 ---------------- */

internal fun uidOf(tag: Tag): String =
    tag.id.joinToString("") { String.format("%02X", it) }

internal fun ndefText(tag: Tag): String? {
    return try {
        val ndef = Ndef.get(tag) ?: return null
        ndef.connect()
        val msg: NdefMessage? = ndef.ndefMessage
        ndef.close()
        msg?.records?.firstOrNull { it.tnf == NdefRecord.TNF_WELL_KNOWN }?.payload
            ?.let { p ->
                if (p.size > 1) String(p, 1, p.size - 1, Charsets.UTF_8) else null
            }
    } catch (t: Throwable) {
        null
    }
}

private fun hmacHex(secret: String, data: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
    val raw = mac.doFinal(data.toByteArray())
    val sb = StringBuilder()
    for (b in raw) sb.append(String.format("%02x", b))
    return sb.toString()
}

private fun sha256Hex(s: String): String {
    val md = MessageDigest.getInstance("SHA-256")
    return md.digest(s.toByteArray()).joinToString("") { String.format("%02x", it) }
}

data class UnlockResult(val ok: Boolean, val text: String)

/* 只读查询电脑当前是 locked 还是 unlocked（/status 不需要签名） */
internal fun fetchState(host: String, port: String): UnlockResult {
    val portNum = port.trim().toIntOrNull()
    if (portNum == null || portNum < 1 || portNum > 65535)
        return UnlockResult(false, "端口「$port」不合法，电脑端默认 8769")
    return try {
        val url = URL("http://$host:$port/status")
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.connectTimeout = 3000
        c.readTimeout = 3000
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        val state = Regex("\"state\":\"([^\"]+)\"").find(body)?.groupValues?.get(1) ?: ""
        if (state.isBlank()) UnlockResult(false, "查不到电脑状态（HTTP $code）")
        else UnlockResult(true, state)
    } catch (t: Throwable) {
        UnlockResult(false, "连不上 ${host}:${port} —— ${t.message ?: t.javaClass.simpleName}")
    }
}

/* 只读查一次状态，返回 "locked" / "unlocked"；连不上返回 null */
internal fun stateNow(host: String, port: String): String? {
    val portNum = port.trim().toIntOrNull() ?: return null
    if (portNum < 1 || portNum > 65535) return null
    return try {
        val c = URL("http://$host:$portNum/status").openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.connectTimeout = 3000
        c.readTimeout = 3000
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        Regex("\"state\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)
    } catch (t: Throwable) {
        null
    }
}

/* 等命令超时后，靠反复查状态来判定到底成没成（15 秒内见到目标状态就算成功） */
internal fun confirmByState(host: String, port: String, want: String): Boolean {
    val deadline = System.currentTimeMillis() + 12_000
    while (System.currentTimeMillis() < deadline) {
        if (stateNow(host, port) == want) return true
        try { Thread.sleep(600) } catch (_: Throwable) {}
    }
    return false
}

internal fun postCommand(
    host: String, port: String, secret: String, path: String, uid: String
): UnlockResult {
    if (host.isBlank() || secret.isBlank()) return UnlockResult(false, "先填电脑地址与密钥")
    val portNum = port.trim().toIntOrNull()
    if (portNum == null || portNum < 1 || portNum > 65535)
        return UnlockResult(false, "端口「$port」不合法，电脑端默认 8769")
    val isUnlock = path != "/lock"
    val ts = System.currentTimeMillis() / 1000
    val sig = hmacHex(secret, "$path|$uid|$ts")
    return try {
        val url = URL("http://$host:$portNum$path")
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 4000
        // 解锁在电脑端是慢动作：唤醒显示器 + 等凭据自动提交（最多 6 秒）+ 兜底令牌（最多再 20 秒），
        // 原先 4 秒就判超时，实际电脑还在解，界面先写了一条"失败"。
        c.readTimeout = if (isUnlock) 12_000 else 8_000
        c.doOutput = true
        c.setRequestProperty("X-CP-UID", uid)
        c.setRequestProperty("X-CP-TS", ts.toString())
        c.setRequestProperty("X-CP-SIG", sig)
        c.outputStream.use { it.write(ByteArray(0)) }
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        val okFlag = body.contains("\"ok\":true")
        val state = Regex("\"state\":\"([^\"]+)\"").find(body)?.groupValues?.get(1) ?: ""
        val msg = Regex("\"message\":\"([^\"]*)\"").find(body)?.groupValues?.get(1) ?: body.take(200)
        UnlockResult(okFlag, "HTTP $code · state=$state · $msg")
    } catch (t: Throwable) {
        val m = t.message ?: ""
        val isTimeout = t is java.net.SocketTimeoutException || m.contains("timeout", true)
        when {
            m.contains("Cleartext", true) ->
                UnlockResult(false, "系统拦了明文 HTTP：这个 APK 没开 usesCleartextTraffic，装 1.20.0 及以上")
            isTimeout -> {
                // 超时 ≠ 失败：电脑可能已经动作完成，只是回话慢。查状态定性。
                val want = if (isUnlock) "unlocked" else "locked"
                val verb = if (isUnlock) "解锁" else "锁定"
                val reached = confirmByState(host, port, want)
                val now = stateNow(host, port)
                when {
                    reached -> UnlockResult(true, "电脑已$verb（电脑端回话慢，超时后按状态确认）")
                    now == null -> UnlockResult(false, "连不上 ${host}:${port} —— 托盘没响应。确认托盘在跑、同一局域网、防火墙放行 ${port}")
                    else -> UnlockResult(false, "电脑没${if (isUnlock) "解开" else "锁上"}（当前 state=$now）。看电脑端 pc.log 与凭据组件是否装好")
                }
            }
            else ->
                UnlockResult(false, "连不上 ${host}:${port} —— ${t.javaClass.simpleName}: $m")
        }
    }
}

/* ---------------- 页面 ---------------- */

class NfcUnlockActivity : ComponentActivity() {

    private var adapter: NfcAdapter? = null
    private val scope = CoroutineScope(Dispatchers.IO)

    private var sHost by mutableStateOf("")
    private var sPort by mutableStateOf("8769")
    private var sSecret by mutableStateOf("")
    private var sUid by mutableStateOf("")
    private var sName by mutableStateOf("")
    private var sEnabled by mutableStateOf(true)
    private var sAction by mutableStateOf("auto")
    private var sLearning by mutableStateOf(false)
    private var sWriting by mutableStateOf(false)
    private var sMsg by mutableStateOf("把手机背面贴到标签上")
    private var sTagInfo by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adapter = NfcAdapter.getDefaultAdapter(this)
        load()

        setContent {
            ControlPhoneTheme {
                NfcScreen()
            }
        }
    }

    private fun load() {
        sHost = NfcConfig.host(this)
        // 老版本把 65535 这类占位值存进了配置，这里顺手纠正回默认端口，免得一直连不上
        val stored = NfcConfig.port(this)
        sPort = if (stored.isBlank() || stored == "65535" || stored == "0") "8769" else stored
        sSecret = NfcConfig.secret(this)
        sUid = NfcConfig.boundUid(this)
        sName = NfcConfig.tagName(this)
        sEnabled = NfcConfig.enabled(this)
        sAction = NfcConfig.action(this)
        if (adapter == null) sMsg = "本机没有 NFC 硬件，或系统里被关闭了"
    }

    private fun save() {
        NfcConfig.set(this, NfcConfig.P_HOST, sHost.trim())
        NfcConfig.set(this, NfcConfig.P_PORT, sPort.trim().ifBlank { "8769" })
        NfcConfig.set(this, NfcConfig.P_SECRET, sSecret.trim())
        NfcConfig.set(this, NfcConfig.P_UID, sUid.trim())
        NfcConfig.set(this, NfcConfig.P_NAME, sName.trim())
        NfcConfig.set(this, NfcConfig.P_ENABLED, sEnabled)
        NfcConfig.set(this, NfcConfig.P_ACTION, sAction)
    }

    override fun onResume() {
        super.onResume()
        val a = adapter
        if (a == null) { sMsg = "本机没有 NFC 硬件"; return }
        if (!a.isEnabled) { sMsg = "NFC 已关闭，去系统设置里打开"; return }
        try {
            a.enableReaderMode(
                this,
                { tag -> onTag(tag) },
                NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
                    NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V or
                    NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                null
            )
            sMsg = "把手机背面贴到标签上"
        } catch (t: Throwable) {
            sMsg = "启动 NFC 读卡失败：${t.message}"
        }
    }

    override fun onPause() {
        super.onPause()
        try { adapter?.disableReaderMode(this) } catch (_: Throwable) {}
    }

    private fun onTag(tag: Tag) {
        val uid = uidOf(tag)
        val text = ndefText(tag)
        runOnUiThread {
            sTagInfo = "UID $uid" + (text?.let { " · NDEF「${it.take(24)}」" } ?: "")
            if (sLearning) {
                sUid = uid
                if (sName.isBlank()) sName = "我的标签"
                save()
                sLearning = false
                sMsg = "已绑定这张标签：$uid"
                return@runOnUiThread
            }
            // 写标签模式：把「CPUNLOCK:地址:端口」+ 应用记录(AAR) 写进刚碰到的这张标签
            if (sWriting) {
                sWriting = false
                val h = sHost.trim(); val p = sPort.trim()
                if (h.isBlank()) { sMsg = "先填电脑地址"; return@runOnUiThread }
                sMsg = "正在写入标签…"
                scope.launch {
                    val r = writeNdef(tag, h, p)
                    runOnUiThread { sMsg = r }
                }
                return@runOnUiThread
            }
            // NDEF 里带地址就直接填进去，省得手输
            if (text != null && text.startsWith("CPUNLOCK:")) {
                val parts = text.removePrefix("CPUNLOCK:").split(":")
                if (parts.size >= 2) {
                    sHost = parts[0]
                    sPort = parts[1]
                    save()
                }
            }
            if (!sEnabled) { sMsg = "开关是关的，这次不请求电脑"; return@runOnUiThread }
            if (sUid.isBlank()) { sMsg = "还没绑定标签，先点「学习标签」碰一下"; return@runOnUiThread }
            if (!uid.equals(sUid, ignoreCase = true)) {
                sMsg = "这张标签不是绑定的那张（读到 $uid）"
                return@runOnUiThread
            }
            sMsg = "校验通过，正在请求电脑…"
            val h = sHost.trim(); val p = sPort.trim(); val sec = sSecret.trim()
            if (h.isBlank() || sec.isBlank()) { sMsg = "先填电脑地址和密钥"; return@runOnUiThread }
            val mode = sAction
            scope.launch {
                // auto：先读电脑状态，锁着就开、开着就关 —— 一张标签同时当"开"和"关"用
                var act = mode
                if (act == "auto") {
                    val st = fetchState(h, p)
                    if (!st.ok) { runOnUiThread { sMsg = "失败：${st.text}" }; return@launch }
                    act = if (st.text == "unlocked") "lock" else "unlock"
                }
                val path = if (act == "lock") "/lock" else "/unlock"
                val r = postCommand(h, p, sec, path, uid)
                val verb = if (act == "lock") "锁定" else "解锁"
                runOnUiThread {
                    sMsg = if (r.ok) "电脑已$verb：${r.text}" else "失败：${r.text}"
                }
            }
        }
    }

    /*
     * 把「CPUNLOCK:地址:端口」文本记录 + 本应用 AAR 写进标签（1.20.2）。
     * 有 AAR 时，系统在桌面/别的 App 里读到这个标签会直接拉起本应用（NfcTagGate），
     * 不会弹「选择打开方式」；同时 NDEF 文本里带着地址，换网段也不用再进页面改。
     * 只能写可写的标签；已出厂锁定的标签会返回「只读」。
     */
    private fun writeNdef(tag: Tag, host: String, port: String): String {
        val text = "CPUNLOCK:$host:$port"
        return try {
            val rec = NdefRecord.createTextRecord("zh", text)
            val aar = NdefRecord.createApplicationRecord("com.techbao.controlphone")
            val msg = NdefMessage(arrayOf(rec, aar))
            val ndef = Ndef.get(tag)
            if (ndef != null) {
                ndef.connect()
                try {
                    if (!ndef.isWritable) return "这张标签是只读的，写不进去（换一张可写的 NFC 贴纸）"
                    ndef.writeNdefMessage(msg)
                } finally {
                    try { ndef.close() } catch (_: Throwable) {}
                }
                "已写入标签：$text + 应用记录（桌面碰卡会直接触发）"
            } else {
                val fmt = NdefFormatable.get(tag) ?: return "这张标签不支持 NDEF，写不了"
                fmt.connect()
                try { fmt.format(msg) } finally { try { fmt.close() } catch (_: Throwable) {} }
                "标签已格式化为 NDEF 并写入：$text + 应用记录"
            }
        } catch (t: Throwable) {
            "写入失败：${t.javaClass.simpleName}: ${t.message}"
        }
    }

    @Composable
    private fun NfcScreen() {
        val scroll = rememberScrollState()

        Column(
            Modifier.fillMaxSize().background(UiToken.Bg)
                .verticalScroll(scroll)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SubPageTopBar("NFC 解锁电脑") { finish() }

            HeroCard(
                ok = sUid.isNotBlank() && sEnabled && sHost.isNotBlank(),
                title = when {
                    sLearning -> "学习模式：请碰一下要绑定的标签"
                    sUid.isBlank() -> "还没绑定标签"
                    !sEnabled -> "已关闭"
                    sHost.isBlank() -> "还没填电脑地址"
                    else -> "已就绪，碰标签即开/关"
                },
                subtitle = buildString {
                    append(if (sHost.isBlank()) "电脑地址未填" else "$sHost:$sPort")
                    if (sUid.isNotBlank()) append(" · 标签 ${sUid.take(8)}…")
                    if (sName.isNotBlank()) append(" · $sName")
                },
                buttonText = if (sLearning) "取消学习" else "学习标签",
                onButton = {
                    sLearning = !sLearning
                    sMsg = if (sLearning) "现在碰一下标签，读到 UID 就绑定" else "已取消学习"
                }
            )

            SectionLabel("电脑")
            GroupCard {
                Field("电脑局域网地址（如 192.168.1.10）", sHost, KeyboardType.Uri) { sHost = it; save() }
                RowDivider()
                Field("端口（电脑端默认 8769）", sPort, KeyboardType.Number) {
                    sPort = it.filter { c -> c.isDigit() }.take(5)
                    save()
                }
                RowDivider()
                Field("共享密钥（与电脑端 config.json 里的 secret 一致）", sSecret, KeyboardType.Text) {
                    sSecret = it; save()
                }
                RowDivider()
                ListRow("启用 NFC 解锁", "碰标签后自动请求电脑") {
                    PillButton(if (sEnabled) "已开启" else "已关闭") { sEnabled = !sEnabled; save() }
                }
                RowDivider()
                ListRow(
                    title = "碰一下做什么",
                    subtitle = when (sAction) {
                        "lock" -> "只锁定电脑（开着碰一下就锁）"
                        "unlock" -> "只解锁电脑（锁屏时碰一下开）"
                        else -> "自动：锁着就开，开着就关（一张标签两用）"
                    }
                ) {
                    PillButton(
                        when (sAction) { "lock" -> "只锁"; "unlock" -> "只开"; else -> "自动" }
                    ) {
                        sAction = when (sAction) { "auto" -> "unlock"; "unlock" -> "lock"; else -> "auto" }
                        save(); sMsg = "碰标签动作已切换"
                    }
                }
            }

            SectionLabel("标签")
            GroupCard {
                ListRow(
                    title = if (sUid.isBlank()) "未绑定" else (sName.ifBlank { "已绑定标签" }),
                    subtitle = if (sUid.isBlank()) "点上面的「学习标签」后碰一下" else "UID $sUid"
                ) {
                    if (sUid.isNotBlank()) {
                        PillButton("解绑") {
                            sUid = ""; sName = ""; save(); sMsg = "已解绑"
                        }
                    } else {
                        PillButton("学习") { sLearning = true; sMsg = "现在碰一下标签" }
                    }
                }
                RowDivider()
                Field("标签备注（可空）", sName, KeyboardType.Text) { sName = it; save() }
                RowDivider()
                ListRow(
                    title = "写入标签内容",
                    subtitle = "把「CPUNLOCK:地址:端口 + 应用记录」写进标签，桌面碰卡也能直接触发"
                ) {
                    PillButton("写入") {
                        sWriting = true
                        sMsg = "现在碰一下要写入的标签（会覆盖标签原有内容）"
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("解锁电脑") {
                    val h = sHost.trim(); val p = sPort.trim(); val sec = sSecret.trim()
                    if (h.isBlank() || sec.isBlank()) { sMsg = "先填电脑地址与密钥"; return@PillButton }
                    sMsg = "正在请求…"
                    scope.launch {
                        val r = postCommand(h, p, sec, "/unlock", sUid.ifBlank { "SELFTEST" })
                        runOnUiThread { sMsg = if (r.ok) "电脑已解锁：${r.text}" else "失败：${r.text}" }
                    }
                }
                PillButton("锁定电脑") {
                    val h = sHost.trim(); val p = sPort.trim(); val sec = sSecret.trim()
                    if (h.isBlank() || sec.isBlank()) { sMsg = "先填电脑地址与密钥"; return@PillButton }
                    sMsg = "正在请求锁定…"
                    scope.launch {
                        val r = postCommand(h, p, sec, "/lock", sUid.ifBlank { "SELFTEST" })
                        runOnUiThread { sMsg = if (r.ok) "电脑已锁定：${r.text}" else "失败：${r.text}" }
                    }
                }
            }

            SectionLabel("最近一次")
            InsetPanel {
                Text(sMsg, fontSize = 12.5.sp, color = if (sMsg.startsWith("失败")) UiToken.Bad else UiToken.Text,
                    lineHeight = 18.sp)
                if (sTagInfo.isNotBlank()) {
                    Text(sTagInfo, fontSize = 11.sp, color = UiToken.Hint,
                        modifier = Modifier.padding(top = 4.dp))
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    @Composable
    private fun Field(
        placeholder: String,
        value: String,
        keyboard: KeyboardType,
        onChange: (String) -> Unit
    ) {
        val shape = RoundedCornerShape(12.dp)
        BasicTextField(
            value = value,
            onValueChange = { v -> onChange(v.take(120)) },
            singleLine = true,
            textStyle = TextStyle(color = UiToken.Text, fontSize = 13.5.sp),
            cursorBrush = SolidColor(UiToken.Accent),
            keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth()
                        .clip(shape)
                        .background(UiToken.CardAlt)
                        .border(1.dp, UiToken.Line, shape)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (value.isEmpty()) {
                        Text(placeholder, fontSize = 12.5.sp, color = UiToken.Faint)
                    }
                    inner()
                }
            }
        )
    }
}
