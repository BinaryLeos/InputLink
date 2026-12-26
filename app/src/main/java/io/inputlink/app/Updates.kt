package io.inputlink.app

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

internal enum class UpdateAction { CHECK, PREPARE, INSTALL, WAIT, IDLE }

/** Distinguish an explicit retry from the foreground timer. Never resubmit a
 * cancelled system prompt, or install a stale file over a changed release. */
internal fun nextUpdateAction(
    manual: Boolean, due: Boolean, available: Boolean, ready: Boolean,
    attempted: Boolean, idle: Boolean
): UpdateAction = when {
    !manual && due -> UpdateAction.CHECK
    !available -> if (manual) UpdateAction.CHECK else UpdateAction.IDLE
    !manual && attempted -> UpdateAction.IDLE
    !idle -> UpdateAction.WAIT
    ready -> UpdateAction.INSTALL
    else -> UpdateAction.PREPARE
}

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
    private var announced = 0L
    private var nextCheck = 0L
    private var requested = false
    private var waitingPermission = false
    private var working = false
    private var failed = false
    private var online = false
    private val directory get() = File(app.cacheDir, "updates")
    private val apk get() = File(directory, "github-ready.apk")
    var current = ""
        private set
    var status = ""
        private set
    val busy get() = working || UpdateInstaller.busy
    private val ready get() = staged != null && staged == published && apk.isFile
    val latest get() = published?.let { "v" + it.name + " (" + it.code + ")" }.orEmpty()
    val hasUpdate get() = (published?.code ?: 0) > installed
    val hint get() = if (hasUpdate) "发现 $latest，查看更新" else ""
    val action get() = when {
        busy -> if (hasUpdate) "正在更新…" else "正在检查…"
        failed -> "重试"
        hasUpdate -> "立即更新"
        else -> "检查更新"
    }

    fun init(context: Context) {
        app = context.applicationContext
        prefs = app.getSharedPreferences("github-update-feed", Context.MODE_PRIVATE)
        feed = UpdateFeed()
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        installed = info.longVersionCode
        current = "v" + info.versionName + " ($installed)"
        published = saved("published")?.takeIf { it.code >= installed }
        staged = saved("staged")?.takeIf { it.code > installed && apk.isFile }
        if (staged == null) {
            prefs.edit().remove("staged").apply()
            worker.execute { apk.delete() }
        }
    }

    private fun saved(key: String) = runCatching {
        prefs.getString(key, null)?.let { Release.parse(it) }
    }.getOrNull()

    fun foreground(activity: Activity, changed: () -> Unit) {
        owner = WeakReference(activity)
        refresh = changed
        UpdateInstaller.consumeResult(app)?.let { status = it }
        if (waitingPermission) {
            waitingPermission = false
            requested = allowed() && ready && hasUpdate
            if (!requested) status = "需要安装权限，可稍后重试"
        }
        schedule(900)
    }

    fun background(activity: Activity) {
        if (owner.get() !== activity) return
        refresh = null
        owner.clear()
        main.removeCallbacks(tick)
    }

    private fun allowed() = runCatching { app.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    private fun idle(page: Activity) = owner.get() === page && page.hasWindowFocus() &&
        !page.isFinishing && !page.isDestroyed && !Link.updatingBlocked

    private val tick = Runnable { advance() }

    private fun schedule(delay: Long) {
        main.removeCallbacks(tick)
        if (owner.get() != null) main.postDelayed(tick, delay)
    }

    fun manual(activity: Activity) {
        if (busy || owner.get() !== activity) return
        requested = true
        advance()
    }

    private fun advance() {
        val page = owner.get() ?: return
        schedule(30_000)
        if (busy) return
        val release = published
        val due = SystemClock.elapsedRealtime() >= nextCheck
        val decision = nextUpdateAction(requested, due, hasUpdate && online, ready,
            prefs.getLong("attempted", 0L) == release?.code, idle(page))
        when (decision) {
            UpdateAction.CHECK -> check()
            UpdateAction.PREPARE -> prepare(checkNotNull(release))
            UpdateAction.INSTALL -> install(page, checkNotNull(release))
            UpdateAction.WAIT -> {
                show("空闲后将继续更新")
                schedule(2000)
            }
            UpdateAction.IDLE -> refresh?.invoke()
        }
    }

    private fun show(note: String) {
        status = note
        refresh?.invoke()
    }

    private fun failed(e: Exception) {
        val message = when (e) {
            is FeedException -> e.message
            is SSLException, is java.security.GeneralSecurityException -> "无法验证更新服务器证书，请检查系统时间与发行地址"
            is IOException -> "更新暂不可用，请检查网络或可用空间"
            is IllegalArgumentException -> e.message?.takeIf { it.any { ch -> ch in '一'..'龥' } }
            else -> null
        }
        main.post {
            requested = false
            working = false
            online = false
            failed = true
            show(message ?: "更新验证失败，请稍后重试")
        }
    }

    private fun check() {
        nextCheck = SystemClock.elapsedRealtime() + 15 * 60_000L
        working = true
        failed = false
        show("正在检查更新…")
        worker.execute {
            try {
                val release = feed.latest()
                main.post {
                    published = release
                    prefs.edit().putString("published", release.json()).apply()
                    working = false
                    online = true
                    if (!hasUpdate) {
                        requested = false
                        show("当前已是最新版本")
                    } else {
                        show("发现新版 v" + release.name)
                        if (owner.get() != null && announced != release.code) {
                            announced = release.code
                            Toast.makeText(app, "发现 InputLink v" + release.name, Toast.LENGTH_SHORT).show()
                        }
                        advance()
                    }
                }
            } catch (e: Exception) { failed(e) }
        }
    }

    private fun install(page: Activity, release: Release) {
        val auto = !requested
        requested = false
        failed = false
        waitingPermission = !auto && !allowed()
        prefs.edit().putLong("attempted", release.code).apply()
        UpdateInstaller.install(page, apk, auto, idle = { idle(page) }, discard = {
            if (staged == release) {
                staged = null
                prefs.edit().remove("staged").apply()
            }
        }) { note ->
            if (note == UpdateInstaller.LATER) {
                prefs.edit().remove("attempted").apply()
                schedule(2000)
            }
            show(note)
        }
    }

    private fun prepare(release: Release) {
        working = true
        failed = false
        show("正在准备更新…")
        worker.execute {
            val temp = File(directory, "github-pending.apk")
            try {
                directory.mkdirs()
                feed.download(release, temp) { percent -> main.post { show("正在更新  $percent%") } }
                val name = UpdateInstaller.verify(app, temp, release.code, release.hash)
                if (name != release.name) throw FeedException("安装包版本与清单不一致")
                if (!temp.renameTo(apk)) throw FeedException("无法保存更新文件")
                prefs.edit().putString("staged", release.json()).apply()
                main.post {
                    staged = release
                    working = false
                    show("更新已就绪")
                    advance()
                }
            } catch (e: Exception) { failed(e) }
            finally { temp.delete() }
        }
    }
}
