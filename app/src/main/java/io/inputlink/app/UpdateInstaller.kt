package io.inputlink.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

private class UpdateRejected(val reason: String) : IllegalArgumentException(reason)

private fun requireUpdate(valid: Boolean, reason: String) {
    if (!valid) throw UpdateRejected(reason)
}

internal data class ApkIdentity(val name: String, val code: Long, val signers: Set<String>) {
    fun checkUpdate(candidate: ApkIdentity, expected: Long) {
        requireUpdate(candidate.name == name, "安装包与当前应用不匹配")
        requireUpdate(candidate.code == expected && expected > code, "安装包版本不符或无需更新")
        // Require *all* current signers. A historic key in a rotation chain isn't sufficient.
        requireUpdate(signers.isNotEmpty() && signers == candidate.signers, "安装包签名与当前应用不一致")
    }
}

internal object UpdateFiles {
    fun privateApk(cache: File, file: File): File {
        val apk = file.canonicalFile
        requireUpdate(apk.parentFile == File(cache.canonicalFile, "updates") &&
            apk.isFile && apk.length() > 0, "更新文件不可用，请重试")
        return apk
    }

    /** Check the bytes actually sent to PackageInstaller, even after a successful download check. */
    fun checkDigest(apk: File, expected: String, output: OutputStream? = null) {
        requireUpdate(expected.matches(Regex("[0-9a-fA-F]{64}")), "更新校验信息无效")
        val digest = MessageDigest.getInstance("SHA-256")
        apk.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                output?.write(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        requireUpdate(actual.equals(expected, ignoreCase = true), "更新文件校验失败，请重试")
    }
}

/** The downloader owns cache/updates. Only the system session holds an additional staged copy. */
object UpdateInstaller {
    private const val ACTION = "io.inputlink.app.UPDATE_RESULT"
    private const val VERIFIED = "verified"
    private const val SESSION = "session"
    private const val RESULT = "result"
    internal const val LATER = "请结束输入或附件操作后重试"
    private val worker = Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var active: Request? = null
    internal val busy get() = active != null
    private fun prefs(context: Context) = context.getSharedPreferences("github-update-install", Context.MODE_PRIVATE)

    private fun PackageInfo.identity() = ApkIdentity(packageName, longVersionCode,
        signingInfo?.apkContentsSigners.orEmpty().map { it.toCharsString() }.toSet())

    @Suppress("DEPRECATION")
    private fun inspect(context: Context, apk: File, code: Long): PackageInfo {
        val pm = context.packageManager
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val update = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw UpdateRejected("无法读取更新安装包")
        installed.identity().checkUpdate(update.identity(), code)
        requireUpdate((update.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) <= Build.VERSION.SDK_INT,
            "此版本需要更高的 Android 系统版本")
        requireUpdate(!update.versionName.isNullOrBlank(), "安装包版本名称无效")
        return update
    }

    /** Called on the download worker. A verified file may be renamed before installation. */
    fun verify(context: Context, file: File, versionCode: Long, sha256: String): String {
        val apk = UpdateFiles.privateApk(context.cacheDir, file)
        UpdateFiles.checkDigest(apk, sha256)
        val info = inspect(context, apk, versionCode)
        check(prefs(context).edit().putString(VERIFIED, "$versionCode:$sha256").commit()) {
            "无法保存校验信息，请检查存储空间"
        }
        return checkNotNull(info.versionName)
    }

    /** Main-thread, once per foreground entry. Never start a confirmation UI from the background. */
    fun consumeResult(context: Context): String? {
        val storage = prefs(context)
        // Process death before commit can leave an incomplete staged copy. A sealed
        // session already belongs to the system and may still be awaiting consent.
        val id = storage.getInt(SESSION, -1)
        if (active == null && id >= 0) {
            val app = context.applicationContext
            worker.execute {
                runCatching {
                    val installer = app.packageManager.packageInstaller
                    val session = installer.getSessionInfo(id)
                    if (session?.isSealed == true) return@runCatching
                    if (session != null) installer.abandonSession(id)
                    main.post {
                        if (storage.getInt(SESSION, -1) == id) storage.edit().remove(SESSION).apply()
                    }
                }
            }
        }
        return storage.getString(RESULT, null)?.also { storage.edit().remove(RESULT).apply() }
    }

    fun install(activity: Activity, file: File, automatic: Boolean, idle: () -> Boolean,
                discard: () -> Unit, notify: (String) -> Unit) {
        val request = Request(activity, idle, discard, notify)
        if (!request.visible()) {
            prefs(activity).edit().putString(RESULT, LATER).apply()
            return
        }
        if (active != null) return notify("正在等待安装结果")
        if (!request.canProceed()) return notify(LATER)
        if (!runCatching { activity.packageManager.canRequestPackageInstalls() }.getOrDefault(false)) {
            if (automatic) return notify("请点「立即更新」并允许安装应用")
            val message = "请允许 InputLink 安装应用"
            notify(message)
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.fromParts("package", activity.packageName, null)))
                prefs(activity).edit().putString(RESULT, "允许安装后即可继续更新").apply()
            } catch (_: RuntimeException) {
                notify("请在系统设置中允许 InputLink 安装应用")
            }
            return
        }
        active = request
        activity.window.decorView.addOnAttachStateChangeListener(request)
        // Allow retries if the system never delivers a terminal callback.
        main.postDelayed(request.timeout, TimeUnit.MINUTES.toMillis(5))
        notify("正在校验并准备安装")
        val app = activity.applicationContext
        worker.execute { stage(app, file, automatic, request) }
    }

    private class Request(val activity: Activity, val idle: () -> Boolean, val discard: () -> Unit,
                          val notify: (String) -> Unit) :
        View.OnAttachStateChangeListener {
        var id = -1
        val timeout = Runnable {
            if (active === this) finish(activity, this, -1, "尚未收到系统安装结果，请检查版本后重试")
        }
        fun visible() = !activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus()
        fun canProceed() = visible() && idle()
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) = release()
        fun release() {
            if (active === this) active = null
            main.removeCallbacks(timeout)
            activity.window.decorView.removeOnAttachStateChangeListener(this)
        }
    }

    private fun stage(app: Context, file: File, automatic: Boolean, request: Request) {
        val storage = prefs(app)
        val installer = app.packageManager.packageInstaller
        var id = -1
        var submitted = false
        try {
            val verified = storage.getString(VERIFIED, "").orEmpty()
            val code = verified.substringBefore(':').toLongOrNull()
                ?: throw UpdateRejected("缺少校验信息，请重试")
            val apk = UpdateFiles.privateApk(app.cacheDir, file)
            inspect(app, apk, code)

            // An interrupted process can leave an uncommitted session behind. Only
            // recover this app's own recorded session when the user retries.
            val previous = storage.getInt(SESSION, -1)
            if (previous >= 0) {
                val old = installer.getSessionInfo(previous)
                if (old != null) {
                    requireUpdate(!old.isSealed || !automatic, "仍有安装请求待确认，请手动重试")
                    installer.abandonSession(previous)
                }
            }
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(app.packageName)
            params.setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(if (automatic) PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                    else PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
            id = installer.createSession(params)
            check(storage.edit().putInt(SESSION, id).remove(RESULT).commit())
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0L, apk.length()).use { out ->
                    UpdateFiles.checkDigest(apk, verified.substringAfter(':'), out)
                    session.fsync(out)
                }
                // API 35+ requires a mutable PendingIntent for the system to fill in
                // status extras. Restrict delivery to our explicit private receiver.
                val intent = Intent(app, UpdateInstallReceiver::class.java).setAction(ACTION)
                    .setData(Uri.fromParts("inputlink-update", id.toString(), null))
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val receiver = PendingIntent.getBroadcast(app, id, intent, flags).intentSender
                val allowed = FutureTask {
                    request.id = id
                    active === request && request.canProceed()
                }
                main.post(allowed)
                if (!allowed.get(5, TimeUnit.SECONDS)) throw UpdateRejected(LATER)
                session.commit(receiver)
                submitted = true
            }
        } catch (e: Exception) {
            if (submitted) return
            if (id >= 0) runCatching { installer.abandonSession(id) }
            val message = when (e) {
                is SecurityException -> "系统未允许安装，请检查安装权限"
                is IOException -> "无法写入安装包，请检查文件与可用空间"
                is UpdateRejected -> e.reason
                else -> "无法准备安装，请稍后重试"
            }
            main.post {
                if (e is UpdateRejected && e.reason != LATER) request.discard()
                finish(app, request, id, message)
            }
        }
    }

    @Suppress("DEPRECATION")
    internal fun receive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val id = prefs(context).getInt(SESSION, -1)
        if (id < 0 || id != intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, id) ||
            intent.data != Uri.fromParts("inputlink-update", id.toString(), null)) return
        val request = active?.takeIf { it.id == id }
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_FAILURE_INVALID) request?.discard()
        val message = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val prompt = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (prompt != null && request != null && request.canProceed()) {
                    try {
                        request.activity.startActivity(prompt)
                        return
                    } catch (_: RuntimeException) { /* Return control to the update page. */ }
                }
                val app = context.applicationContext
                worker.execute { runCatching { app.packageManager.packageInstaller.abandonSession(id) } }
                "系统需要确认，请回到应用后点击「立即更新」"
            }
            PackageInstaller.STATUS_SUCCESS -> "更新安装成功"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "安装已取消，可稍后重试"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "系统已阻止安装，请检查安装权限或设备策略"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "存储空间不足，请清理后重试"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "更新与这台设备不兼容"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "安装包与已安装版本冲突"
            PackageInstaller.STATUS_FAILURE_INVALID -> "安装包无效，请重试"
            else -> "系统安装失败，请稍后重试"
        }
        finish(context, request, id, message)
    }

    private fun finish(context: Context, request: Request?, id: Int, message: String) {
        val storage = prefs(context)
        if (id >= 0 && storage.getInt(SESSION, -1) == id) storage.edit().remove(SESSION).apply()
        val visible = request != null && request === active && request.visible()
        request?.release()
        if (visible) request.notify(message) else storage.edit().putString(RESULT, message).apply()
    }
}

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = UpdateInstaller.receive(context, intent)
}
