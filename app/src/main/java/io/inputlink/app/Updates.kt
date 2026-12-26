package io.inputlink.app

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

/** Checks only while an InputLink page is visible. No inputs, peer ids or
 * clipboard data are available to the HTTPS feed. */
@Suppress("DEPRECATION")
internal object Updates {
    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var feed: UpdateFeed
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var owner = WeakReference<Activity>(null)
    private var refresh: (() -> Unit)? = null
    private var installed = 0L
    private var published: Release? = null
    private var staged: Release? = null
    private var attempted = 0L
    private var announced = 0L
    private var lastAttempt = 0L
    private var automaticPending = false
    private val directory get() = File(app.cacheDir, "updates")
    private val apk get() = File(directory, "github-ready.apk")
    var current = ""
        private set
    var status = ""
        private set
    var busy = false
        private set
    val ready get() = (staged?.code ?: 0) > installed && apk.isFile &&
        (staged?.code ?: 0) >= (published?.code ?: 0)
    private val candidate get() = if (ready) staged else published
    val latest get() = candidate?.let { "v" + it.name + " (" + it.code + ")" }.orEmpty()
    val checked get() = prefs.getLong("checked", 0L).takeIf { it > 0 }?.let {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it))
    }.orEmpty()
    val hasUpdate get() = (candidate?.code ?: 0) > installed
    val hint get() = if (!hasUpdate) "" else if (ready) "$latest 已就绪，点击安装" else "发现 $latest，查看更新"

    fun init(context: Context) {
        app = context.applicationContext
        prefs = app.getSharedPreferences("github-update-feed", Context.MODE_PRIVATE)
        feed = UpdateFeed()
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        installed = info.longVersionCode
        current = "v" + info.versionName + " ($installed)"
        published = saved("published")
        staged = saved("staged")
        if ((staged?.code ?: 0) <= installed || !apk.exists()) {
            staged = null
            prefs.edit().remove("staged").apply()
            worker.execute { apk.delete() }
        }
        if (ready) status = "已校验安装包，可以安装"
    }

    private fun saved(key: String) = runCatching {
        prefs.getString(key, null)?.let { Release.parse(it) }
    }.getOrNull()

    fun foreground(activity: Activity, changed: () -> Unit) {
        owner = WeakReference(activity)
        refresh = changed
        val result = UpdateInstaller.consumeResult(app)
        if (result != null) status = result
        main.removeCallbacks(tick)
        main.postDelayed(tick, 900)
    }

    fun background(activity: Activity) {
        if (owner.get() !== activity) return
        refresh = null
        owner.clear()
        main.removeCallbacks(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            val page = owner.get() ?: return
            if (!busy && Options.updateMode != 0) {
                if (automaticPending && Options.updateMode == 2 && ready && !Link.editing &&
                    page.hasWindowFocus() && attempted != candidate?.code) {
                    install(page, true)
                } else if (System.currentTimeMillis() - lastAttempt >= 15 * 60_000L) check()
            }
            main.postDelayed(this, if (automaticPending) 2500L else 30000L)
        }
    }

    fun modeChanged() {
        attempted = 0
        automaticPending = false
        if (Options.updateMode != 0) check()
    }

    private fun show(note: String) {
        status = note
        refresh?.invoke()
    }

    private fun failed(e: Exception) {
        val message = when (e) {
            is FeedException -> e.message
            is SSLException, is java.security.GeneralSecurityException -> "无法验证更新服务器证书，请检查系统时间与发行地址"
            is IOException -> "连接或读取失败，请检查网络连接和可用空间"
            is IllegalArgumentException -> e.message?.takeIf { it.any { ch -> ch in '一'..'龥' } }
            else -> null
        }
        main.post {
            busy = false
            show(message ?: "更新文件无效，请检查发行版本")
        }
    }

    fun check() {
        if (busy) return
        busy = true
        lastAttempt = System.currentTimeMillis()
        show("正在检查 GitHub 上的最新版本…")
        worker.execute {
            try {
                val release = feed.latest()
                main.post {
                    published = release
                    prefs.edit().putString("published", release.json())
                        .putLong("checked", System.currentTimeMillis()).apply()
                    busy = false
                    show(when {
                        ready -> "安装包已通过校验，等待安装"
                        hasUpdate -> "发现新版本 " + release.name + "\n" + release.notes
                        installed == release.code -> "当前已是最新版本"
                        else -> "本机版本高于 GitHub 上的版本"
                    })
                    if (hasUpdate && owner.get() != null && announced != candidate?.code) {
                        announced = candidate!!.code
                        Toast.makeText(app, "发现 InputLink $latest，可在设置中更新", Toast.LENGTH_LONG).show()
                    }
                    if (Options.updateMode == 2 && hasUpdate && !busy) {
                        if (ready) scheduleInstall() else download(release, true)
                    }
                }
            } catch (e: Exception) { failed(e) }
        }
    }

    fun update(activity: Activity) {
        if (busy || !hasUpdate) return
        if (ready) install(activity, false) else published?.let { download(it, false) }
    }

    private fun install(activity: Activity, auto: Boolean) {
        if (!ready || busy || (auto && Options.updateMode != 2)) return
        automaticPending = false
        attempted = candidate!!.code
        UpdateInstaller.install(activity, apk, auto, idle = {
            !Link.editing && owner.get() === activity && (!auto || Options.updateMode == 2)
        }) { note -> show(note) }
    }

    private fun scheduleInstall() {
        if (attempted == candidate?.code) return
        automaticPending = true
        main.removeCallbacks(tick)
        if (owner.get() != null) main.postDelayed(tick, 1200)
    }

    private fun download(release: Release, auto: Boolean) {
        if (busy || release.code <= installed) return
        stage(auto, "准备下载更新…") { temp ->
            feed.download(release, temp) { percent -> main.post { show("正在下载更新  $percent%") } }
            release
        }
    }

    fun importApk(uri: Uri) {
        if (busy || uri.scheme != "content") return
        stage(false, "正在校验本地安装包…") { temp ->
            val digest = app.contentResolver.openInputStream(uri)?.use { input ->
                copyUpdate(input, temp, MAX_APK_SIZE) {}
            } ?: throw FeedException("无法读取所选文件")
            val info = app.packageManager.getPackageArchiveInfo(temp.path, 0)
                ?: throw FeedException("不是有效的 APK")
            val name = info.versionName.orEmpty()
            Release(info.longVersionCode, name, "InputLink-$name.apk", temp.length(), digest)
        }
    }

    private fun stage(auto: Boolean, note: String, fetch: (File) -> Release) {
        busy = true
        show(note)
        worker.execute {
            val temp = File(directory, "github-pending.apk")
            try {
                directory.mkdirs()
                val release = fetch(temp)
                if (release.code < (published?.code ?: 0)) throw FeedException("所选版本低于已发布版本")
                val name = UpdateInstaller.verify(app, temp, release.code, release.hash)
                if (name != release.name) throw FeedException("安装包版本与清单不一致")
                if (!temp.renameTo(apk)) throw FeedException("无法保存更新文件")
                prefs.edit().putString("staged", release.json()).apply()
                main.post {
                    staged = release
                    busy = false
                    show("已验证安装包及签名，等待安装")
                    if (auto && Options.updateMode == 2) scheduleInstall()
                    if (!auto) owner.get()?.takeIf { it is SettingsActivity }?.let { install(it, false) }
                }
            } catch (e: Exception) { failed(e) }
            finally { temp.delete() }
        }
    }
}
