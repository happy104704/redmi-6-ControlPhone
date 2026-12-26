package com.techbao.controlphone

import android.content.Context
import android.os.Build

/*
 * BuildInfo —— 版本号改为运行时从安装包读取（原来是写死的 const "1.18.0"，
 * 结果装 1.20.0 的包，关于页还显示 1.18.0）。以后改 build.gradle.kts 的
 * versionName/versionCode 就会自动跟着变，不用再动这里。
 */
object BuildConfigLike {

    fun versionName(ctx: Context): String = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        pi.versionName ?: "未知"
    } catch (t: Throwable) {
        "未知"
    }

    fun versionCode(ctx: Context): Long = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (t: Throwable) {
        0L
    }
}
