package io.inputlink.app

import android.app.Application
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors

private const val CHANGED = "接收端已切换或收起输入框，请重新选择文件"
private const val DISCONNECTED = "连接已中断，未继续传输。请检查接收端后重试"
private const val REFUSED = "添加失败，接收端输入框不支持此内容"
private const val TIMEOUT = "传输超时，请检查接收端"
private const val LIMIT = "文件过大，单个文件不能超过 32 MiB"

/** Owned by Link on the main thread. Workers only read a picked URI or write a
 * private temp file. Completion always checks identity before touching the IME. */
internal class FileTransfer(
    private val app: Application,
    private val send: (JSONObject) -> Boolean,
    private val changed: () -> Unit,
    private val insert: (File, String, String, Boolean) -> FileResult
) {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private class Job(val target: Target, val id: String) {
        var input: InputStream? = null
        var file: File? = null
        var info: FileInfo? = null
        var offset = 0
        var waiting = false
        var ended = false
        var capture: ByteArray? = null
        var thumbnail: Bitmap? = null
        fun frame(type: String) = JSONObject().put("type", type).put("id", target.id).put("transfer", id)
    }

    private var job: Job? = null
    private var pick: PickedFile? = null
    private var sending = false
    val busy get() = sending
    val active get() = job != null || pick != null || sending
    private val pictures = LocalPictures<Bitmap>(
        minOf(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 6)) { it.allocationByteCount }
    private val expirePictures = Runnable {
        pictures.expire(SystemClock.elapsedRealtime())
        scheduleExpiry()
        changed()
    }
    private fun scheduleExpiry() {
        main.removeCallbacks(expirePictures)
        pictures.nextExpiry?.let { main.postDelayed(expirePictures, it - SystemClock.elapsedRealtime()) }
    }
    fun thumbnail(id: String) = pictures[id]
    fun thumbnailExpiry(id: String) = pictures.expiry(id)
    fun clearThumbnails() {
        main.removeCallbacks(expirePictures)
        pictures.clear()
    }
    val awaitingTarget get() = pick != null
    var status = ""
        private set
    var message = ""
        private set
    fun dismiss() {
        if (message.isEmpty()) return
        message = ""
        changed()
    }
    private val timeout = Runnable { cancel(TIMEOUT) }

    init { io.execute { runCatching { ContentDepot.clean(app) } } }

    private fun progress(value: String) {
        if (value != status) {
            status = value
            changed()
        }
    }

    private fun keepAlive() {
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 30_000)
    }

    private fun notice(text: String, keep: Boolean = true) {
        if (keep) {
            message = text
            changed()
        } else Toast.makeText(app, text, Toast.LENGTH_LONG).show()
    }

    private fun finish(text: String? = null, keep: Boolean = true) {
        main.removeCallbacks(timeout)
        val old = job
        job = null
        pick = null
        if (old != null) io.execute {
            runCatching { old.input?.close() }
            old.file?.let { ContentDepot.discardUnpublished(app, it) }
        }
        val show = sending
        sending = false
        if (show && text != null) notice(text, keep)
        progress("")
    }

    fun cancel(reason: String? = CHANGED, notifyPeer: Boolean = true) {
        if (job == null && pick == null) return
        val old = job
        finish(reason)
        if (old != null && notifyPeer) send(old.frame("fileCancel"))
    }

    fun disconnected() = cancel(DISCONNECTED, notifyPeer = false)

    fun selected(item: PickedFile, expectedPeer: String?) {
        if (expectedPeer != item.request.peer || job != null || pick != null) {
            notice("原设备尚未重新连接，请连接后重新选择文件")
            return
        }
        sending = true
        pick = item
        progress("正在核对接收框")
        main.postDelayed(timeout, 12_000)
    }

    // Resuming after a system picker obtains a NEW subscription ticket. Only the
    // authenticated peer and the original opaque field identity may bridge the
    // pause. Android can freeze cached activities and drop the idle socket.
    fun bindPictures(target: Target?, authenticated: String?) {
        pictures.bind(authenticated, target?.takeIf { it.desktopDraft }?.fileKey)
        pictures.expire(SystemClock.elapsedRealtime())
        scheduleExpiry()
    }

    fun target(target: Target?, authenticated: String?) {
        if (job != null && job?.target != target) cancel()
        val item = pick ?: return
        pick = null
        if (target == null || !item.request.matches(authenticated, target)) return finish(CHANGED)
        if (!target.canPick(item.request.image)) return finish(REFUSED)
        val out = Job(target, UUID.randomUUID().toString())
        job = out
        progress("正在读取文件")
        work(out, {
            val info = item.describe(app)
            if (!target.canTransfer(info.mime) || item.request.image && !info.mime.startsWith("image/"))
                throw UnsupportedOperationException()
            require(info.size != 0L)
            out.input = requireNotNull(app.contentResolver.openInputStream(item.uri))
            info
        }) { info ->
            out.info = info
            // Decode only bytes actually transmitted. Avoid a second read of a
            // mutable content URI and bound the extra memory independent of file size.
            if (target.desktopDraft && Link.mirror != null && info.mime.startsWith("image/") &&
                info.size in 1L..8L * 1024 * 1024) out.capture = ByteArray(info.size.toInt())
            progress("正在传输")
            dispatch(out, out.frame("fileOffer").put("name", info.name).put("mime", info.mime)
                .put("size", info.size).put("draft", target.desktopDraft))
        }
    }

    private fun <T> work(task: Job, block: () -> T, done: (T) -> Unit) {
        task.waiting = false
        keepAlive()
        io.execute {
            val result = runCatching(block)
            main.post {
                if (job !== task) return@post
                result.fold(done) { error ->
                    if (sending) cancel(when (error) {
                        is TooLarge -> LIMIT
                        is UnsupportedOperationException -> REFUSED
                        else -> "无法读取所选文件，请重新选择"
                    }) else reply(task, "failed")
                }
            }
        }
    }

    private fun dispatch(task: Job, frame: JSONObject) {
        task.waiting = true
        keepAlive()
        if (!send(frame) && job === task) finish(DISCONNECTED)
    }

    private fun reply(task: Job, result: String) {
        finish()
        send(task.frame("fileResult").put("result", result))
    }

    fun receive(msg: JSONObject, target: Target?, receiver: Boolean) {
        if (target == null || target.id != msg.optString("id")) return
        val type = msg.optString("type")
        val id = msg.optString("transfer")
        if (id.length !in 1..64) return
        if (receiver && type == "fileOffer" && job == null) {
            val incoming = Job(target, id)
            val mime = msg.optString("mime")
            val size = msg.optLong("size", -2)
            if (!target.canTransfer(mime) || size !in -1L..FILE_LIMIT.toLong() || size == 0L) {
                send(incoming.frame("fileResult").put("result", "unsupported"))
                return
            }
            job = incoming
            incoming.info = FileInfo(displayFileName(msg.optString("name").take(512)), mime, size)
            work(incoming, { incoming.file = ContentDepot.create(app) }) {
                dispatch(incoming, incoming.frame("fileNext").put("offset", 0))
            }
            return
        }
        val current = job ?: return
        if (id != current.id || target != current.target) return
        if (type == "fileCancel") return finish("接收端已取消传输，请检查输入框是否切换或收起")
        if (!receiver && type == "fileResult") {
            val result = msg.optString("result")
            if (result == "draft" && current.ended && current.target.desktopDraft && Link.mirror != null)
                current.thumbnail?.let {
                    pictures.add(current.id, it, SystemClock.elapsedRealtime())
                    scheduleExpiry()
                }
            return finish(when (result) {
                "ok" -> when {
                    !current.ended -> "接收结果异常"
                    current.target.canRelay -> "应用已接受请求。如未显示，请在接收端点「处理附件」"
                    else -> "接收端应用已接受请求"
                }
                "draft" -> if (current.ended && current.target.desktopDraft)
                    "已请求粘贴，请检查电脑草稿。若未显示，可从 InputLink 拖入或另存" else "接收结果异常"
                "stored" -> when {
                    !current.ended || !current.target.canRelay -> "接收结果异常"
                    current.target.desktopFiles.isNotEmpty() -> "已传到电脑。请在 InputLink 中拖动附件或点「另存为」"
                    else -> "未直接插入。文件已传到接收端，请点「处理附件」分享或保存"
                }
                "unsupported" -> REFUSED
                else -> "添加失败，请检查接收端的可用空间或重新选择"
            }, keep = !(current.ended && (result == "ok" || result == "draft" && current.target.desktopDraft)))
        }
        if (!current.waiting || current.ended || msg.optLong("offset", -1L) != current.offset.toLong())
            return cancel("传输顺序异常，已停止")
        if (receiver && type == "fileBlock") {
            val encoded = msg.opt("data") as? String ?: return reply(current, "failed")
            write(current, encoded)
        } else if (!receiver && type == "fileNext") read(current)
    }

    private fun read(task: Job) {
        val length = task.info!!.size
        work(task, {
            val block = readBlock(task.input!!, task.offset, task.capture)
            if (block.first == 0) {
                task.capture?.takeIf { it.size == task.offset }?.let { task.thumbnail = decodeThumbnail(it) }
                task.capture = null
            }
            block
        }) { (count, data) ->
            val offset = task.offset
            task.offset += count
            task.ended = count == 0
            if (length >= 0 && (task.offset > length || task.ended && task.offset.toLong() != length) ||
                task.ended && offset == 0) return@work cancel("文件为空或大小已变化，请重新选择")
            progress(when {
                task.ended -> "等待应用确认"
                length > 0 -> "正在传输 " + (task.offset * 100L / length) + "%"
                else -> "正在传输 " + (task.offset / 1024) + " KiB"
            })
            dispatch(task, task.frame("fileBlock").put("offset", offset).put("data", data))
        }
    }

    private fun write(task: Job, encoded: String) {
        val info = task.info!!
        val file = task.file!!
        if (encoded.isEmpty()) {
            if (task.offset == 0 || info.size >= 0 && task.offset.toLong() != info.size)
                return reply(task, "failed")
            val result = runCatching { insert(file, info.name, info.mime, task.target.canRelay) }
                .getOrDefault(FileResult.FAILED)
            if (result == FileResult.INSERTED || result == FileResult.STORED) task.file = null
            return reply(task, result.wire)
        }
        work(task, {
            val bytes = blockBytes(encoded, task.offset)
            require(info.size < 0 || task.offset + bytes.size <= info.size)
            file.appendBytes(bytes)
            bytes.size
        }) { count ->
            task.offset += count
            dispatch(task, task.frame("fileNext").put("offset", task.offset))
        }
    }
}
