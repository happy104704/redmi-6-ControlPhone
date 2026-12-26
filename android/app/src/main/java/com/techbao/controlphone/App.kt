package com.techbao.controlphone

/*
 * App —— 应用入口，持有全部单例（还原自 com.techbao.controlphone.App）
 *
 * 原实现里 ControlAccessibilityService 与 MainActivity 都通过
 * `applicationContext as App` 取控制器（字节码中的
 * "null cannot be cast to non-null type com.techbao.controlphone.App" 即此处）。
 */

import android.app.Application
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {

    companion object {
        private const val LOG_TAG = "ControlService"
        lateinit var instance: App
            private set
    }

    val appScope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    val bridge: WearableBridge by lazy { WearableBridge(this, appScope) }
    val manager: PhoneControlManager by lazy { PhoneControlManager(this, bridge, appScope) }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // 原版这里原本做三件事：授权判定（本地 token -> 试用 -> 过期）、首次启动向服务端
        // 打点开试用、启动版本检查。三者全部走 license.techbao.net，现在整段删除：
        // 本构建无授权、无设备码认证、无任何联网请求。
        // 唯一保留的启动动作是拉起穿戴通道。
        DiagLog.attachFile(this)
        logSignature()
        bridge.start()
    }

    /**
     * 把本机签名指纹落进诊断日志。
     * XMS 服务端按"包名 + 签名"识别配套的手环快应用，签名一变就可能被当成"未安装"，
     * 日志里有指纹才能和手环 rpk 的证书直接比对。
     */
    private fun logSignature() {
        runCatching {
            val pm = packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, android.content.pm.PackageManager.GET_SIGNATURES)
            }
            val signer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners?.firstOrNull()
            } else {
                @Suppress("DEPRECATION")
                info.signatures?.firstOrNull()
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(signer?.toByteArray() ?: ByteArray(0))
            val hex = digest.joinToString("") { b -> "%02x".format(b) }.take(16)
            DiagLog.add("SIG $hex vc=${info.longVersionCode} vn=${info.versionName} pkg=$packageName")
        }.onFailure { e -> DiagLog.add("SIG err ${e.message}") }
    }

    /** 无障碍服务连上后回填给控制器 */
    fun onAccessibilityConnected(svc: ControlAccessibilityService) {
        manager.service = svc
        // 手环若已在等待，主动补一份状态
        manager.sendPhoneBattery()
        manager.sendLicenseStatus()
    }

    /** 拉起系统无障碍设置页（MainActivity 引导用） */
    fun openAccessibilitySettings() {
        val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    /** 拉起小米运动健康的应用详情页（用于设置后台白名单） */
    fun openMiHealthSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = android.net.Uri.parse("package:${Targets.MI_HEALTH}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = android.net.Uri.parse("package:${Targets.MI_HEALTH}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching { startActivity(intent) }
            .onFailure { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }) }
    }
}
