package com.geogebra.suite.offline

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 暴露给离线网页 JavaScript 的原生桥接对象（window.GeoGebraApp）。
 *
 * GeoGebra 计算器套件在浏览器模式下导出 .ggb / PNG 时，会调用 window.ggbExportFile(url, name)
 * （url 为 blob: 或 data: 链接）；增强脚本把内容读成 Base64 分块传给这里，
 * 由原生代码写入系统「下载/GeoGebra」目录。
 *
 * 另外提供：
 *  - openFilePicker：主菜单「打开」→ 系统文件选择器（替代在线资源搜索对话框）
 *  - openExternal：帮助/版权等官方外链 → 系统浏览器
 *  - printPage：window.print() → Android 打印框架
 *
 * 所有方法都在 WebView 的 JavaBridge 后台线程里被调用。
 */
class WebBridge(
    private val context: Context,
    private val onToast: (String) -> Unit,
    private val onPrintRequested: () -> Unit,
    private val onOpenExternal: (String) -> Unit,
    private val onOpenFilePicker: () -> Unit,
) {
    private class SaveSession(val fileName: String, val mimeType: String) {
        val data = StringBuilder()
    }

    private val sessions = ConcurrentHashMap<String, SaveSession>()
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    /** 开始一次保存：由 JS 传入文件名与 MIME 类型 */
    @JavascriptInterface
    fun beginSave(id: String, fileName: String, mimeType: String) {
        sessions[id] = SaveSession(fileName, mimeType)
    }

    /** 追加一段 Base64 数据（JS 按 512K 字符分块，避免单次跨桥字符串过大） */
    @JavascriptInterface
    fun appendChunk(id: String, chunkBase64: String) {
        sessions[id]?.data?.append(chunkBase64)
    }

    /** 结束保存：解码并写入「下载/GeoGebra」目录，完成后 Toast 提示 */
    @JavascriptInterface
    fun finishSave(id: String) {
        val session = sessions.remove(id) ?: return
        val base64 = session.data.toString()
        session.data.setLength(0)
        ioExecutor.execute {
            try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                val message = saveToDownloads(session.fileName, session.mimeType, bytes)
                onToast(message)
            } catch (t: Throwable) {
                Log.w(TAG, "save failed", t)
                onToast(context.getString(R.string.save_failed))
            }
        }
    }

    /** window.print() 被重定向到这里，走 Android 打印框架 */
    @JavascriptInterface
    fun printPage() {
        onPrintRequested()
    }

    /** 主菜单「打开」→ 系统文件选择器 */
    @JavascriptInterface
    fun openFilePicker() {
        onOpenFilePicker()
    }

    /** 官方外链（帮助、隐私政策等）→ 系统浏览器 */
    @JavascriptInterface
    fun openExternal(url: String) {
        onOpenExternal(url)
    }

    /** 供 JS 弹出原生 Toast（如「已打开 xxx.ggb」） */
    @JavascriptInterface
    fun toast(message: String) {
        onToast(message)
    }

    fun shutdown() {
        sessions.clear()
        ioExecutor.shutdownNow()
    }

    /** 保存并返回要展示给用户的提示文案 */
    private fun saveToDownloads(rawName: String, mimeType: String?, bytes: ByteArray): String {
        val mime = if (mimeType.isNullOrBlank()) "application/octet-stream" else mimeType
        val name = sanitizeFileName(rawName, mime)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+：通过 MediaStore 写入公共「下载」目录，无需存储权限
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GeoGebra")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("openOutputStream failed")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (t: Throwable) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Throwable) {
                }
                throw t
            }
            return context.getString(R.string.saved_to_downloads, name)
        } else {
            // Android 7~9：写入应用专属外部目录，同样不需要存储权限
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val dir = File(baseDir, "GeoGebra").apply { mkdirs() }
            var file = File(dir, name)
            if (file.exists()) {
                val stem = name.substringBeforeLast('.', name)
                val ext = name.substringAfterLast('.', "")
                var i = 1
                while (file.exists()) {
                    val candidate = if (ext.isEmpty()) "$stem ($i)" else "$stem ($i).$ext"
                    file = File(dir, candidate)
                    i++
                }
            }
            file.writeBytes(bytes)
            try {
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime), null)
            } catch (_: Throwable) {
            }
            return context.getString(R.string.saved_to_app_dir, file.absolutePath)
        }
    }

    private fun sanitizeFileName(raw: String, mime: String): String {
        var name = raw.substringAfterLast('/').substringAfterLast('\\')
        name = name.replace(Regex("[\\x00-\\x1F\"*?<>|:]"), "_").trim().trim('.')
        if (name.isEmpty()) name = "GeoGebra-" + System.currentTimeMillis()
        if (name.length > 120) {
            val ext = name.substringAfterLast('.', "")
            if (ext.isNotEmpty() && ext.length < 20) {
                val stem = name.substringBeforeLast('.')
                name = stem.take(119 - ext.length) + "." + ext
            } else {
                name = name.take(120)
            }
        }
        if (!name.contains('.')) name += "." + extensionForMime(mime)
        return name
    }

    private fun extensionForMime(mime: String?): String {
        val m = mime?.lowercase().orEmpty()
        return when {
            m.contains("png") -> "png"
            m.contains("pdf") -> "pdf"
            m.contains("svg") -> "svg"
            m.contains("jpeg") || m.contains("jpg") -> "jpg"
            m.contains("gif") -> "gif"
            m.contains("geogebra") || m.contains("zip") -> "ggb"
            m.contains("plain") -> "txt"
            m.contains("csv") -> "csv"
            else -> "bin"
        }
    }

    companion object {
        private const val TAG = "GGBSuite"
    }
}
