package io.inputlink.app

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors

private const val CHANGED = "连接或接收框已变化，请重新选择文件"
private const val REFUSED = "添加失败，接收端输入框不支持此内容"
private const val TIMEOUT = "传输超时，请检查接收端"
private const val LIMIT = "文件过大，单个文件不能超过 32 MiB"

/** Owned by Link on the main thread. Workers only read a picked URI or write a
 * private temp file. Completion always checks identity before touching the IME. */
internal class FileTransfer(
    private val app: Application,
    private val send: (JSONObject) -> Boolean,
    private val changed: () -> Unit,
    private val insert: (File, String, String) -> Boolean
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
        fun frame(type: String) = JSONObject().put("type", type).put("id", target.id).put("transfer", id)
    }

    private var job: Job? = null
    private var pick: PickedFile? = null
    private var sending = false
    val busy get() = sending
    val awaitingTarget get() = pick != null
    var status = ""
        private set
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

    private fun notice(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()

    private fun finish(text: String? = null) {
        main.removeCallbacks(timeout)
        val old = job
        job = null
        pick = null
        if (old != null) io.execute {
            runCatching { old.input?.close() }
            old.file?.delete()
        }
        if (sending && text != null) notice(text)
        sending = false
        progress("")
    }

    fun cancel(reason: String? = CHANGED, notifyPeer: Boolean = true) {
        if (job == null && pick == null) return
        val old = job
        finish(reason)
        if (old != null && notifyPeer) send(old.frame("fileCancel"))
    }

    fun selected(item: PickedFile, expectedPeer: String?) {
        if (expectedPeer != item.request.peer || job != null || pick != null) {
            notice(CHANGED)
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
            if (!target.acceptsFile(info.mime) || item.request.image && !info.mime.startsWith("image/"))
                throw UnsupportedOperationException()
            require(info.size != 0L)
            out.input = requireNotNull(app.contentResolver.openInputStream(item.uri))
            info
        }) { info ->
            out.info = info
            progress("正在传输")
            dispatch(out, out.frame("fileOffer").put("name", info.name).put("mime", info.mime)
                .put("size", info.size))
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
        if (!send(frame) && job === task) finish(CHANGED)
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
            if (!target.acceptsFile(mime) || size !in -1L..FILE_LIMIT.toLong() || size == 0L) {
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
        if (type == "fileCancel") return finish("对端已取消传输")
        if (!receiver && type == "fileResult") {
            return finish(when (msg.optString("result")) {
                "ok" -> if (current.ended) "接收端应用已接受" else "接收结果异常"
                "unsupported" -> REFUSED
                else -> "添加失败，请检查接收端的可用空间或重新选择"
            })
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
        work(task, { readBlock(task.input!!, task.offset) }) { (count, data) ->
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
            val ok = runCatching { insert(file, info.name, info.mime) }.getOrDefault(false)
            if (ok) task.file = null // Lifetime is now managed by ContentDepot.
            return reply(task, if (ok) "ok" else "unsupported")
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
