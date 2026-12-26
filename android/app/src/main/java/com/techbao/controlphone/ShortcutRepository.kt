package com.techbao.controlphone

/*
 * ShortcutRepository —— 快捷位配置与图标（还原自 APK 中的 l0/k6 与 SharedPreferences 使用点）
 *
 * 存储布局（原实现同名键，已在 dex 字符串表确认）：
 *   SharedPreferences "cursor_settings" -> 灵敏度、光标大小、步长、滑动距离百分比、手势映射、调试开关
 *   SharedPreferences "controlphone_quick" -> 快捷位列表(JSON) + iconVersion + 图标 base64
 *   手环端对应缓存键 "__controlPhoneQuickOpenV1__"，图标落盘 internal://files/quick-open-icons/
 */

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.Base64
import com.techbao.controlphone.ShortcutAppConfig
import com.techbao.controlphone.ShortcutSyncItem
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream

class ShortcutRepository(private val context: Context) {

    companion object {
        /** 光标/手势设置（dex 中的 "cursor_settings"） */
        const val PREF_CURSOR = "cursor_settings"

        /** 快捷位配置 */
        const val PREF_QUICK = "controlphone_quick"

        private const val KEY_ITEMS = "items"
        private const val KEY_ICON_VERSION = "icon_version"
        private const val KEY_ICON_PREFIX = "icon_"

        /** 桌面图标下发尺寸（手环屏小，32dp 足够，减少蓝牙传输量） */
        private const val ICON_PX = 96

        /** 首次使用的推荐快捷位（与 MainActivity "推荐添加" 列表一致） */
        val RECOMMENDED = listOf(
            ShortcutAppConfig(0, "抖音", Targets.DOUYIN, null),
            ShortcutAppConfig(1, "微信", Targets.WECHAT, null),
            ShortcutAppConfig(2, "小红书", Targets.XIAOHONGSHU, null),
            ShortcutAppConfig(3, "哔哩哔哩", Targets.BILIBILI, null)
        )
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val sp = context.getSharedPreferences(PREF_QUICK, Context.MODE_PRIVATE)

    /** 手环端据此判断图标缓存是否要重拉 */
    val iconVersion: Int
        get() = sp.getInt(KEY_ICON_VERSION, 0)

    fun snapshot(): List<ShortcutSyncItem> {
        val configs = load()
        return (0 until MAX_SLOT).map { slot ->
            val cfg = configs.firstOrNull { it.slot == slot }
            ShortcutSyncItem(
                slot = slot,
                label = cfg?.label ?: "未设置",
                configured = cfg != null,
                iconKey = cfg?.let { iconKey(slot) }
            )
        }
    }

    fun find(slot: Int): ShortcutAppConfig? = load().firstOrNull { it.slot == slot }

    /**
     * 设置某个快捷位。
     * @param activity 选择器里拿到的入口 Activity；传 null 时回退到 launchIntent。
     */
    fun set(slot: Int, pkg: String, activity: String? = null) {
        val pm = context.packageManager
        val label = runCatching {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        val activityName = activity
            ?: context.packageManager.getLaunchIntentForPackage(pkg)?.component?.className

        val list = load().filterNot { it.slot == slot }.toMutableList()
        list.add(ShortcutAppConfig(slot, label, pkg, activityName))
        save(list.sortedBy { it.slot })
        bumpIconVersion()
        cacheIcon(slot, pkg)
    }

    fun remove(slot: Int) {
        save(load().filterNot { it.slot == slot })
        sp.edit().remove(KEY_ICON_PREFIX + slot).apply()
        bumpIconVersion()
    }

    /** 图标 key = 包名 hash + 版本，手环端以此做缓存文件名 */
    fun iconKey(slot: Int): String? {
        val cfg = find(slot) ?: return null
        return "${cfg.packageName.hashCode().toUInt().toString(16)}_v$iconVersion"
    }

    fun iconBase64(slot: Int): String? {
        val cached = sp.getString(KEY_ICON_PREFIX + slot, null)
        if (cached != null) return cached
        val cfg = find(slot) ?: return null
        return cacheIcon(slot, cfg.packageName)
    }

    private fun cacheIcon(slot: Int, pkg: String): String? {
        val pm = context.packageManager
        val drawable = runCatching { pm.getApplicationIcon(pkg) }.getOrNull() ?: return null
        val bitmap = drawable.toBitmap(ICON_PX)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        sp.edit().putString(KEY_ICON_PREFIX + slot, b64).apply()
        return b64
    }

    private fun Drawable.toBitmap(size: Int): Bitmap {
        if (this is BitmapDrawable && bitmap != null) {
            return Bitmap.createScaledBitmap(bitmap, size, size, true)
        }
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        setBounds(0, 0, size, size)
        draw(canvas)
        return bmp
    }

    private fun load(): List<ShortcutAppConfig> {
        val raw = sp.getString(KEY_ITEMS, null) ?: return RECOMMENDED
        return runCatching {
            json.decodeFromString(ListSerializer(ShortcutAppConfig.serializer()), raw)
        }.getOrDefault(RECOMMENDED)
    }

    private fun save(items: List<ShortcutAppConfig>) {
        val raw = json.encodeToString(ListSerializer(ShortcutAppConfig.serializer()), items)
        sp.edit().putString(KEY_ITEMS, raw).apply()
    }

    private fun bumpIconVersion() {
        sp.edit().putInt(KEY_ICON_VERSION, iconVersion + 1).apply()
    }
}

/** 快捷位总数：手环端 pages/quickOpen 一格一屏，默认 8 格 */
const val MAX_SLOT = 8
