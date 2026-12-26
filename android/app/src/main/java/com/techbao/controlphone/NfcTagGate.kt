package com.techbao.controlphone

import android.app.Activity
import android.content.Context
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/*
 * NfcTagGate —— 「不用开页面也能碰卡」的中转页（1.20.2 新增）
 *
 * 为什么需要它：
 *   1.20.1 及以前只靠 NfcUnlockActivity 里的 NfcAdapter.enableReaderMode，
 *   Reader Mode 是「前台独占」的读卡方式 —— 页面在 onResume 里开、onPause 里关，
 *   所以只有这个页面停在最前面时碰标签才有效；回桌面或切到别的 App，读卡已经关了，
 *   系统会把标签交给正常的 NFC 分发流程（谁在清单里声明了 intent-filter 谁收），
 *   而这个 App 之前一条 NFC 分发都没有声明，于是"碰了没反应"。
 *
 * 现在的做法：
 *   清单里给本页注册 NDEF_DISCOVERED（text/plain）与 TECH_DISCOVERED（res/xml/nfc_tech_filter.xml），
 *   系统在桌面/别的 App 里读到标签就会把带 EXTRA_TAG 的 Intent 交给这里。
 *   本页透明、无 UI、立刻 finish()，请求在进程后台跑完再用 Toast 报结果 ——
 *   不会把手机界面顶到前台，也不占用 Reader Mode。
 *
 * 想要"精确触发、不弹系统选择框"：用 NFC 页新增的「写入标签」把
 * CPUNLOCK:地址:端口 + Android Application Record 写进标签，
 * 有 AAR 时系统会直接拉起本 App，不和别的 NFC 应用抢。
 */
class NfcTagGate : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val appCtx: Context = applicationContext
        val tag = readTag()
        if (tag == null) {
            finish()
            return
        }
        if (!NfcConfig.enabled(appCtx)) {
            finish()
            return
        }

        val uid = uidOf(tag)
        val bound = NfcConfig.boundUid(appCtx)
        if (bound.isBlank() || !uid.equals(bound, ignoreCase = true)) {
            toast(appCtx, "不是绑定的标签（读到 $uid）")
            finish()
            return
        }

        // NDEF 里带 CPUNLOCK:地址:端口 时，顺手把配置改过来（免得换了网段还得进页面改）
        ndefText(tag)?.let { t ->
            if (t.startsWith("CPUNLOCK:")) {
                val parts = t.removePrefix("CPUNLOCK:").split(":")
                if (parts.isNotEmpty() && parts[0].isNotBlank())
                    NfcConfig.set(appCtx, NfcConfig.P_HOST, parts[0].trim())
                if (parts.size >= 2 && parts[1].isNotBlank())
                    NfcConfig.set(appCtx, NfcConfig.P_PORT, parts[1].trim())
            }
        }

        val host = NfcConfig.host(appCtx).trim()
        val port = NfcConfig.port(appCtx).trim()
        val sec = NfcConfig.secret(appCtx).trim()
        if (host.isBlank() || sec.isBlank()) {
            toast(appCtx, "还没填电脑地址/密钥")
            finish()
            return
        }

        val mode0 = NfcConfig.action(appCtx)
        // 立刻收掉这个透明页，界面不闪；下面在后台把请求发完
        finish()

        CoroutineScope(Dispatchers.IO).launch {
            var mode = mode0
            if (mode == "auto") {
                val st = fetchState(host, port)
                mode = if (st.ok && st.text == "unlocked") "lock" else "unlock"
            }
            val path = if (mode == "lock") "/lock" else "/unlock"
            val r = postCommand(host, port, sec, path, uid)
            val verb = if (mode == "lock") "锁定" else "解锁"
            toast(appCtx, if (r.ok) "电脑已$verb" else "失败：${r.text}")
        }
    }

    private fun readTag(): Tag? {
        val i = intent ?: return null
        return if (Build.VERSION.SDK_INT >= 33)
            i.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        else
            @Suppress("DEPRECATION") i.getParcelableExtra(NfcAdapter.EXTRA_TAG)
    }

    private fun toast(ctx: Context, msg: String) {
        try {
            android.os.Handler(ctx.mainLooper).post {
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
        }
    }
}
