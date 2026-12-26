package io.inputlink.app

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT as FILL
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT as FIT
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** Only opened by the receiver's explicit attachment action. */
@Suppress("DEPRECATION")
class ReceivedFileActivity : Activity() {
    private val blue = 0xff1763d9.toInt()
    private val ink = 0xff15283f.toInt()
    private val muted = 0xff596f89.toInt()
    private val tint = 0xffe6efff.toInt()
    private lateinit var name: TextView
    private lateinit var detail: TextView
    private lateinit var status: TextView
    private lateinit var actions: List<Button>
    private lateinit var save: SaveState
    private val expiry = Runnable { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        save = lastNonConfigurationInstance as? SaveState ?: SaveState()
        val root = column().apply { setBackgroundColor(0xfff5f7fa.toInt()) }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val box = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                view.setPadding(box.left, box.top, box.right, box.bottom)
                insets
            }
        } else root.fitsSystemWindows = true
        root.add(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            addView(action("返回", Color.WHITE) { finish() }, dp(70), FIT)
            addView(label("处理附件", 19, ink, true).apply { gravity = Gravity.CENTER },
                LayoutParams(0, FIT, 1f))
            addView(View(context), dp(70), 1)
        })
        val scroll = ScrollView(this).apply { id = android.R.id.list }
        root.addView(scroll, LayoutParams(FILL, 0, 1f))
        val host = column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(14), dp(16), dp(14), dp(16))
        }
        scroll.addView(host, FILL, FIT)
        val card = column().apply {
            background = shape(Color.WHITE, 18).apply { setStroke(dp(1), 0xffdce5ef.toInt()) }
            setPadding(dp(18), dp(18), dp(18), dp(18))
            name = label("", 19, ink, true)
            detail = label("", 14)
            status = label("", 14, ink).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
            add(name)
            add(detail, 6)
            add(status, 14)
            actions = listOf(
                action("分享到微信", blue) { share(wechat = true) },
                action("其他应用", tint) { share(wechat = false) },
                action("另存为", tint) { chooseDestination() }
            )
            actions.forEach { add(it, 12) }
            add(label("请在微信中选择联系人并确认发送。若微信无法接收，可先另存为，再从聊天中选择文件。", 13), 14)
        }
        host.addView(card, FILL, FIT)
        host.addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val width = minOf(dp(540), right - left - view.paddingLeft - view.paddingRight)
            if (width > 0 && card.layoutParams.width != width) {
                card.layoutParams = card.layoutParams.apply { this.width = width }
            }
        }
        setContentView(root)
    }

    override fun onRetainNonConfigurationInstance(): Any = save

    override fun onResume() {
        super.onResume()
        save.changed = ::refresh
        refresh()
    }

    override fun onPause() {
        save.changed = null
        status.removeCallbacks(expiry)
        super.onPause()
    }

    private fun current() = intent.data?.let { ContentDepot.resolve(this, it) }

    private fun refresh() {
        status.removeCallbacks(expiry)
        val item = current()
        name.text = item?.name ?: "附件已失效"
        detail.text = if (item != null) {
            val remaining = item.file.lastModified() + AttachmentCache.LIFETIME - System.currentTimeMillis()
            status.postDelayed(expiry, remaining.coerceAtLeast(100))
            val size = Formatter.formatFileSize(this, item.file.length())
            "${item.mime}  ·  $size\n附件自接收起最多保留 ${AttachmentCache.LIFETIME / 60_000} 分钟，请及时处理。"
        } else "如需处理，请从输入端重新发送。"
        status.text = save.message
        status.visibility = if (save.message.isEmpty()) View.GONE else View.VISIBLE
        actions.forEach {
            it.isEnabled = item != null && !save.busy
            it.alpha = if (it.isEnabled) 1f else .48f
        }
    }

    private fun share(wechat: Boolean) {
        val item = current() ?: return refresh()
        val source = intent.data ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = item.mime
            putExtra(Intent.EXTRA_STREAM, source)
            clipData = ClipData.newRawUri("附件", source)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (wechat) setPackage("com.tencent.mm")
        }
        save.message = ""
        try {
            startActivity(if (wechat) send else Intent.createChooser(send, "分享附件"))
        } catch (_: RuntimeException) {
            save.message = if (wechat) "无法用微信分享此附件，请检查微信是否已安装，或选择其他应用。"
                else "无法打开系统分享，请尝试另存为。"
            refresh()
        }
    }

    private fun chooseDestination() {
        val item = current() ?: return refresh()
        val create = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = item.mime
            putExtra(Intent.EXTRA_TITLE, item.name)
        }
        try {
            startActivityForResult(create, CREATE_DOCUMENT)
        } catch (_: RuntimeException) {
            save.message = "无法打开系统文件选择器，请尝试分享至其他应用。"
            refresh()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != CREATE_DOCUMENT || save.busy) return
        val source = intent.data
        val target = data?.data
        when {
            resultCode != RESULT_OK -> save.message = "已取消保存。"
            source == null || target?.scheme != "content" || target.authority.isNullOrBlank() ||
                target.authority == source.authority -> save.message = "保存位置不可用，请重新选择。"
            else -> save.copy(applicationContext, source, target)
        }
        refresh()
    }

    // Rotation keeps the copy and its outcome, never a reference to a paused screen.
    private class SaveState {
        var busy = false
        var message = ""
        var changed: (() -> Unit)? = null

        fun copy(app: Context, source: Uri, target: Uri) {
            busy = true
            message = "正在保存附件…"
            thread(name = "InputLink-save") {
                val result = try {
                    val item = ContentDepot.resolve(app, source)
                    if (item == null) "附件已失效，未能保存。" else {
                        val size = item.file.length()
                        item.file.inputStream().use { input ->
                            checkNotNull(app.contentResolver.openOutputStream(target, "w")).use { output ->
                                check(input.copyTo(output, 64 * 1024) == size)
                            }
                        }
                        "已保存到所选位置。"
                    }
                } catch (_: Exception) {
                    "保存未完成，请检查剩余空间或更换保存位置。"
                }
                Handler(Looper.getMainLooper()).post {
                    busy = false
                    message = result
                    changed?.invoke()
                }
            }
        }
    }

    private fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun LinearLayout.add(view: View, top: Int = 0) {
        addView(view, LayoutParams(FILL, FIT).apply { topMargin = dp(top) })
    }
    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }
    private fun label(value: String, size: Int, color: Int = muted, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            setLineSpacing(0f, 1.12f)
            if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }
    private fun action(value: String, fill: Int, click: () -> Unit) = Button(this).apply {
        text = value
        textSize = 15f
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(if (fill == blue) Color.WHITE else blue)
        background = RippleDrawable(ColorStateList.valueOf(0x231763d9), shape(fill, 11), null)
        stateListAnimator = null
        minHeight = dp(48)
        minWidth = 0
        setPadding(dp(8), dp(9), dp(8), dp(9))
        setOnClickListener { click() }
    }

    private companion object {
        const val CREATE_DOCUMENT = 1
    }
}
