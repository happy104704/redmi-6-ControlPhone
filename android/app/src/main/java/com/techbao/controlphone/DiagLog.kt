package com.techbao.controlphone

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * DiagLog —— 应用内环形日志（内存 3000 条 + 同步落盘）。
 *
 * 为什么需要它：普通应用没有 READ_LOGS 权限，logcat 读不到；
 * 真机联调时（尤其手表端连不上）必须能在界面上看到 AUTH / LISTEN / TX / RX 的先后顺序。
 *
 * 为什么要落盘：界面只显示内存里的最近若干条，握手会每 8~12 秒刷一条，
 * 重要的 LISTEN / PATH 结论很快被顶掉。调用 [attachFile] 之后每条都会同步追加到
 *   Android/data/com.techbao.controlphone/files/logs/diag.log
 * 这个文件不会被环形缓冲覆盖，用户可以直接整份拷出来。
 */
object DiagLog {

    private const val MAX = 3000
    private const val FILE_MAX_BYTES = 512 * 1024L

    private val items = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val fileFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Volatile
    private var file: File? = null
    private val fileLock = Any()

    /** 在 Application.onCreate 里调用一次，之后的日志都会落盘 */
    fun attachFile(context: Context) {
        runCatching {
            val dir = context.getExternalFilesDir("logs") ?: context.filesDir
            val f = File(dir, "diag.log")
            if (f.length() > FILE_MAX_BYTES) runCatching { f.delete() }
            file = f
            appendRaw("===== session " + fileFmt.format(Date()) + " =====\n")
        }
    }

    /** 日志文件绝对路径（界面展示用） */
    fun filePath(): String? = file?.absolutePath

    @Synchronized
    fun add(line: String) {
        val t = fmt.format(Date())
        val text = "$t  $line"
        items.addLast(text)
        while (items.size > MAX) items.removeFirst()
        appendRaw(text + "\n")
    }

    private fun appendRaw(s: String) {
        val f = file ?: return
        synchronized(fileLock) {
            runCatching { f.appendText(s) }
        }
    }

    /** 多行文本，供弹窗直接展示 / 复制 */
    @Synchronized
    fun dump(): String = items.joinToString("\n")

    @Synchronized
    fun snapshot(): List<String> = items.toList()

    @Synchronized
    fun size(): Int = items.size

    @Synchronized
    fun clear() {
        items.clear()
    }
}
