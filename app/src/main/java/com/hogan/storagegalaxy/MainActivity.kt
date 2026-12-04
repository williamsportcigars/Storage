package com.hogan.storagegalaxy

import android.app.Activity
import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import android.provider.Settings
import android.util.Base64
import android.util.Size
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.PriorityQueue
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var web: WebView
    private val worker = Executors.newFixedThreadPool(2)
    private val thumbWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    class Node(
        val name: String,
        val path: String,
        val dir: Boolean,
        var size: Long,
        val mtime: Long,
        var parent: Node?
    ) {
        val children: MutableList<Node> = ArrayList()
        var fileCount: Int = 0
    }

    @Volatile private var root: Node? = null
    private val dirIndex = HashMap<String, Node>()
    @Volatile private var scanning = false

    private val rootPath: String by lazy { Environment.getExternalStorageDirectory().absolutePath }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(0xFF05070F.toInt())
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = true
        s.textZoom = 100
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) js("window.onResumeApp && window.onResumeApp()")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("(window.handleBack ? window.handleBack() : false)") { r ->
            if (r != "true") {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    private fun js(code: String) {
        main.post { web.evaluateJavascript(code, null) }
    }

    private fun send(fn: String, json: String) {
        js("window.$fn && window.$fn(" + JSONObject.quote(json) + ")")
    }

    private fun hasUsage(): Boolean {
        val ops = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun hasFiles(): Boolean = Environment.isExternalStorageManager()

    private fun startSafely(i: Intent, fallback: Intent? = null) {
        main.post {
            try {
                startActivity(i)
            } catch (e: Exception) {
                if (fallback != null) {
                    try { startActivity(fallback) } catch (_: Exception) {}
                }
            }
        }
    }

    private fun iconBase64(d: Drawable): String {
        val px = 72
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        d.setBounds(0, 0, px, px)
        d.draw(c)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    // ---------- File tree ----------

    private var scannedCount = 0

    private fun walk(f: File, parent: Node?): Node {
        val node = Node(f.name.ifEmpty { "Internal storage" }, f.absolutePath, true, 0, f.lastModified(), parent)
        synchronized(dirIndex) { dirIndex[node.path] = node }
        val list = try { f.listFiles() } catch (e: Exception) { null }
        if (list != null) {
            for (c in list) {
                try {
                    if (java.nio.file.Files.isSymbolicLink(c.toPath())) continue
                    if (c.isDirectory) {
                        val child = walk(c, node)
                        node.children.add(child)
                        node.size += child.size
                        node.fileCount += child.fileCount
                    } else {
                        val len = c.length()
                        node.children.add(Node(c.name, c.absolutePath, false, len, c.lastModified(), node))
                        node.size += len
                        node.fileCount += 1
                        scannedCount++
                        if (scannedCount % 400 == 0) js("window.onScanProgress && window.onScanProgress($scannedCount)")
                    }
                } catch (_: Exception) {}
            }
        }
        return node
    }

    private fun nodeJson(n: Node): JSONObject {
        val o = JSONObject()
        o.put("name", n.name)
        o.put("path", n.path)
        o.put("dir", n.dir)
        o.put("size", n.size)
        o.put("mtime", n.mtime)
        if (n.dir) o.put("count", n.fileCount)
        return o
    }

    private fun childSize(n: Node, name: String): Long =
        n.children.firstOrNull { it.dir && it.name.equals(name, ignoreCase = true) }?.size ?: 0L

    private fun categories(r: Node): JSONObject {
        val media = listOf("DCIM", "Pictures", "Movies").sumOf { childSize(r, it) }
        val downloads = childSize(r, "Download")
        val audio = listOf("Music", "Podcasts", "Recordings", "Audiobooks", "Ringtones", "Notifications", "Alarms").sumOf { childSize(r, it) }
        val docs = childSize(r, "Documents")
        val o = JSONObject()
        o.put("media", media)
        o.put("downloads", downloads)
        o.put("audio", audio)
        o.put("docs", docs)
        o.put("other", (r.size - media - downloads - audio - docs).coerceAtLeast(0))
        o.put("total", r.size)
        return o
    }

    inner class Bridge {

        @JavascriptInterface
        fun status(): String {
            val o = JSONObject()
            o.put("usage", hasUsage())
            o.put("files", hasFiles())
            try {
                val ssm = getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
                o.put("total", ssm.getTotalBytes(StorageManager.UUID_DEFAULT))
                o.put("free", ssm.getFreeBytes(StorageManager.UUID_DEFAULT))
            } catch (e: Exception) {
                val st = File(rootPath)
                o.put("total", st.totalSpace)
                o.put("free", st.usableSpace)
            }
            return o.toString()
        }

        @JavascriptInterface
        fun openUsageSettings() {
            startSafely(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            )
        }

        @JavascriptInterface
        fun openFilesSettings() {
            startSafely(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            )
        }

        @JavascriptInterface
        fun scanApps() {
            worker.execute {
                try {
                    val pm = packageManager
                    val ssm = getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
                    val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
                    val now = System.currentTimeMillis()
                    val lastUsed = HashMap<String, Long>()
                    try {
                        val agg = usm.queryAndAggregateUsageStats(now - 365L * 24 * 3600 * 1000, now)
                        for ((k, v) in agg) lastUsed[k] = v.lastTimeUsed
                    } catch (_: Exception) {}

                    data class A(val info: ApplicationInfo, val app: Long, val data: Long, val cache: Long)
                    val apps = ArrayList<A>()
                    val user = Process.myUserHandle()
                    @Suppress("DEPRECATION")
                    val installed = pm.getInstalledApplications(0)
                    for (ai in installed) {
                        try {
                            val st = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, user)
                            apps.add(A(ai, st.appBytes, st.dataBytes, st.cacheBytes))
                        } catch (_: Exception) {}
                    }
                    apps.sortByDescending { it.app + it.data }
                    val arr = JSONArray()
                    apps.forEachIndexed { idx, a ->
                        val ai = a.info
                        val o = JSONObject()
                        o.put("pkg", ai.packageName)
                        o.put("label", try { pm.getApplicationLabel(ai).toString() } catch (e: Exception) { ai.packageName })
                        o.put("app", a.app)
                        o.put("data", a.data)
                        o.put("cache", a.cache)
                        o.put("total", a.app + a.data)
                        o.put("last", lastUsed[ai.packageName] ?: 0L)
                        o.put("installed", try { pm.getPackageInfo(ai.packageName, 0).firstInstallTime } catch (e: Exception) { 0L })
                        val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        val updated = (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                        o.put("system", isSystem)
                        o.put("updatedSystem", updated)
                        o.put("launchable", pm.getLaunchIntentForPackage(ai.packageName) != null)
                        if (idx < 80 || pm.getLaunchIntentForPackage(ai.packageName) != null && idx < 160) {
                            try { o.put("icon", iconBase64(pm.getApplicationIcon(ai))) } catch (_: Exception) {}
                        }
                        arr.put(o)
                    }
                    send("onApps", arr.toString())
                } catch (e: Exception) {
                    send("onError", "Apps scan failed: " + e.message)
                }
            }
        }

        @JavascriptInterface
        fun scanFiles() {
            if (scanning) return
            scanning = true
            worker.execute {
                try {
                    scannedCount = 0
                    synchronized(dirIndex) { dirIndex.clear() }
                    val r = walk(File(rootPath), null)
                    root = r
                    val o = JSONObject()
                    o.put("root", nodeJson(r))
                    o.put("categories", categories(r))
                    o.put("files", scannedCount)
                    send("onFiles", o.toString())
                } catch (e: Exception) {
                    send("onError", "File scan failed: " + e.message)
                } finally {
                    scanning = false
                }
            }
        }

        @JavascriptInterface
        fun folder(path: String): String {
            val n = synchronized(dirIndex) { dirIndex[path] } ?: return "{\"error\":\"not found\"}"
            val o = nodeJson(n)
            val arr = JSONArray()
            val kids = synchronized(n) { n.children.sortedByDescending { it.size } }
            for (c in kids) arr.put(nodeJson(c))
            o.put("children", arr)
            o.put("isRoot", n.parent == null)
            o.put("parent", n.parent?.path ?: "")
            return o.toString()
        }

        @JavascriptInterface
        fun bigFiles(limit: Int, minBytes: Double): String {
            val r = root ?: return "[]"
            val pq = PriorityQueue<Node>(compareBy { it.size })
            val stack = ArrayDeque<Node>()
            stack.addLast(r)
            val min = minBytes.toLong()
            while (stack.isNotEmpty()) {
                val n = stack.removeLast()
                val kids = synchronized(n) { ArrayList(n.children) }
                for (c in kids) {
                    if (c.dir) stack.addLast(c)
                    else if (c.size >= min) {
                        pq.add(c)
                        if (pq.size > limit) pq.poll()
                    }
                }
            }
            val sorted = pq.toList().sortedByDescending { it.size }
            val arr = JSONArray()
            for (n in sorted) {
                val o = nodeJson(n)
                o.put("folder", n.parent?.path?.removePrefix(rootPath)?.ifEmpty { "/" } ?: "")
                arr.put(o)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun delete(path: String): String {
            val o = JSONObject()
            try {
                val f = File(path)
                val canon = f.canonicalPath
                if (!canon.startsWith("$rootPath/") || canon == rootPath) {
                    o.put("ok", false); o.put("error", "Outside storage"); return o.toString()
                }
                val node: Node? = synchronized(dirIndex) {
                    dirIndex[path] ?: dirIndex[f.parent ?: ""]?.children?.firstOrNull { it.path == path }
                }
                val ok = if (f.isDirectory) f.deleteRecursively() else f.delete()
                o.put("ok", ok)
                if (ok && node != null) {
                    val freed = node.size
                    val parent = node.parent
                    if (parent != null) synchronized(parent) { parent.children.remove(node) }
                    var p = parent
                    while (p != null) {
                        p.size -= freed
                        p.fileCount -= if (node.dir) node.fileCount else 1
                        p = p.parent
                    }
                    if (node.dir) synchronized(dirIndex) {
                        val prefix = node.path + "/"
                        dirIndex.keys.removeAll { it == node.path || it.startsWith(prefix) }
                    }
                    o.put("freed", freed)
                    root?.let { o.put("categories", categories(it)) }
                } else if (ok) {
                    o.put("freed", 0)
                }
                if (ok) MediaScannerConnection.scanFile(this@MainActivity, arrayOf(path), null, null)
            } catch (e: Exception) {
                o.put("ok", false); o.put("error", e.message ?: "error")
            }
            return o.toString()
        }

        @JavascriptInterface
        fun thumb(path: String, id: String) {
            thumbWorker.execute {
                var url = ""
                try {
                    val f = File(path)
                    val lower = f.name.lowercase()
                    val size = Size(240, 240)
                    val bmp: Bitmap? = when {
                        lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".mkv") ||
                            lower.endsWith(".webm") || lower.endsWith(".3gp") || lower.endsWith(".avi") ->
                            ThumbnailUtils.createVideoThumbnail(f, size, null)
                        lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                            lower.endsWith(".webp") || lower.endsWith(".heic") || lower.endsWith(".heif") ||
                            lower.endsWith(".gif") ->
                            ThumbnailUtils.createImageThumbnail(f, size, null)
                        else -> null
                    }
                    if (bmp != null) {
                        val out = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                        url = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                    }
                } catch (_: Exception) {}
                js("window.onThumb && window.onThumb(" + JSONObject.quote(id) + "," + JSONObject.quote(url) + ")")
            }
        }

        @JavascriptInterface
        fun appInfo(pkg: String) {
            startSafely(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
        }

        @JavascriptInterface
        fun uninstall(pkg: String) {
            @Suppress("DEPRECATION")
            startSafely(
                Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
            )
        }

        @JavascriptInterface
        fun launch(pkg: String) {
            val i = packageManager.getLaunchIntentForPackage(pkg) ?: return
            startSafely(i)
        }

        @JavascriptInterface
        fun systemCleanup() {
            startSafely(
                Intent(StorageManager.ACTION_MANAGE_STORAGE),
                Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            )
        }

        @JavascriptInterface
        fun storageSettings() {
            startSafely(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
        }

        @JavascriptInterface
        fun openPhotos() {
            val i = packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
            if (i != null) startSafely(i)
        }
    }
}
