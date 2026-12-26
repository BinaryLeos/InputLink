package io.inputlink.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT as FILL
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT as FIT
import android.view.WindowInsets
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

@Suppress("DEPRECATION")
class SettingsActivity : Activity() {
    private val blue = 0xff1763d9.toInt()
    private val ink = 0xff15283f.toInt()
    private val muted = 0xff596f89.toInt()
    private val surface = 0xfff5f7fa.toInt()
    private val border = 0xffdce5ef.toInt()
    private val tint = 0xffe6efff.toInt()
    private val green = 0xff007868.toInt()
    private lateinit var current: TextView
    private lateinit var latest: TextView
    private lateinit var checked: TextView
    private lateinit var status: TextView
    private lateinit var check: Button
    private lateinit var install: Button
    private lateinit var local: Button
    private lateinit var modeHint: TextView
    private var visible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column().apply { setBackgroundColor(surface) }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val box = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                view.setPadding(box.left, box.top, box.right, box.bottom)
                insets
            }
        } else root.fitsSystemWindows = true
        root.add(row().apply {
            setBackgroundColor(Color.WHITE)
            pad(10, 4)
            addView(action("返回", blue, Color.WHITE) { finish() }, dp(70), FIT)
            addView(label("设置", 19, ink, true).apply { gravity = Gravity.CENTER },
                LayoutParams(0, FIT, 1f))
            addView(View(context), dp(70), 1)
        })
        val scroll = ScrollView(this).apply {
            id = android.R.id.list
            isFillViewport = true
        }
        root.addView(scroll, LayoutParams(FILL, 0, 1f))
        val host = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        scroll.addView(host, FILL, FIT)
        val wide = resources.configuration.screenWidthDp >= 760
        val content = if (wide) row().apply { gravity = Gravity.TOP } else column()
        content.pad(if (wide) 20 else 14, 16)
        // Let the measured window (including display cutouts and split screen) set the width.
        host.addView(content, FILL, FIT)
        host.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val width = minOf(dp(if (wide) 1024 else 570), r - l)
            if (width > 0 && content.layoutParams.width != width) {
                content.layoutParams = content.layoutParams.apply { this.width = width }
            }
        }
        val preferences = column().apply {
            add(connectionCard())
            add(inputCard(), 14)
        }
        if (wide) {
            content.addView(updateCard(), LayoutParams(0, FIT, 1f))
            content.addView(preferences, LayoutParams(0, FIT, 1f).apply { marginStart = dp(16) })
        } else {
            content.add(updateCard())
            content.add(preferences, 14)
        }
        setContentView(root)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        visible = true
        Updates.foreground(this) { runOnUiThread { if (visible) refresh() } }
        refresh()
    }

    override fun onPause() {
        visible = false
        Updates.background(this)
        super.onPause()
    }

    private fun updateCard() = card().apply {
        add(row().apply {
            addView(ImageView(context).apply {
                background = shape(blue, 11)
                setImageResource(R.drawable.ic_inputlink)
            }, dp(36), dp(36))
            addView(label("版本更新", 18, ink, true), LayoutParams(0, FIT, 1f).apply {
                marginStart = dp(10)
            })
            addView(label("GitHub", 12, blue, true).apply {
                background = shape(tint, 9)
                pad(9, 5)
            })
        })
        current = label("", 17, ink, true)
        latest = label("", 17, ink, true)
        add(row().apply {
            background = shape(surface, 12)
            pad(12, 12)
            addView(column().apply {
                add(label("当前版本", 13))
                add(current, 4)
            }, LayoutParams(0, FIT, 1f))
            addView(View(context).apply { setBackgroundColor(border) },
                LayoutParams(dp(1), dp(34)).apply { setMargins(dp(10), 0, dp(14), 0) })
            addView(column().apply {
                add(label("最新版本", 13))
                add(latest, 4)
            }, LayoutParams(0, FIT, 1f))
        }, 16)
        status = label("", 14, ink)
        checked = label("", 12)
        add(status, 12)
        add(checked, 4)
        check = action("检查更新") { Updates.check(); refresh() }
        install = action("下载并安装", Color.WHITE, blue) {
            Updates.update(this@SettingsActivity)
            refresh()
        }
        add(row().apply {
            addView(check, LayoutParams(0, FIT, 1f))
            addView(install, LayoutParams(0, FIT, 1.18f).apply { marginStart = dp(10) })
        }, 14)
        local = action("选择本地 APK 安装", blue, Color.WHITE, ::pickApk)
        add(local, 3)
        divider()
        add(label("更新方式", 16, ink, true))
        modeHint = label("", 13)
        add(segments(listOf("手动", "仅提醒", "自动更新"), Options.updateMode) { index ->
            Options.updateMode = index
            Updates.modeChanged()
            refresh()
        }, 12)
        add(modeHint, 10)
    }

    // Change just the live fields. Keep the scroll position, focused switch and selection.
    private fun refresh() {
        current.show(Updates.current)
        latest.show(Updates.latest.ifBlank { "待检查" })
        latest.setTextColor(if (Updates.hasUpdate) green else ink)
        status.show(Updates.status.ifBlank { "连接互联网后可通过 GitHub 检查更新。" })
        checked.show("上次检查  " + Updates.checked.ifBlank { "尚未检查" })
        install.show(if (Updates.ready) "安装更新" else "下载并安装")
        check.enabledWhen(!Updates.busy)
        install.enabledWhen(!Updates.busy && (Updates.hasUpdate || Updates.ready))
        local.enabledWhen(!Updates.busy)
        modeHint.show(when (Options.updateMode) {
            0 -> "点「检查更新」时查询新版本。"
            2 -> "发现新版本后自动下载并尝试安装。系统可能要求你确认安装。"
            else -> "自动检查新版本，收到提醒后由你决定何时安装。"
        })
    }

    private fun pickApk() {
        val request = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/vnd.android.package-archive"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(request, 31)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "系统中没有可用的文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 31 || resultCode != RESULT_OK) return
        val uri = data?.data
        if (uri == null || uri.scheme != "content") {
            Toast.makeText(this, "请重新选择 APK 文件", Toast.LENGTH_SHORT).show()
            return
        }
        Updates.importApk(uri)
        refresh()
    }

    private fun connectionCard() = card().apply {
        add(label("连接与隐私", 18, ink, true))
        toggle("同步编辑", "两端共享输入框全文、光标和选区。任一端关闭后，输入端仅显示本段。已识别的密码框、超过 256 KiB 或无法读取全文的输入框仅显示本段。",
            Options.mirror) {
            Options.mirror = it
            Link.preferenceChanged()
        }
        divider()
        toggle("自动重连", "优先连接上次使用的设备。主动断开后需手动重连。",
            Options.reconnect, 0) { Options.reconnect = it }
        divider()
        toggle("连接后保持亮屏", "使用遥控输入页时保持屏幕常亮。",
            Options.keepAwake, 0) { Options.keepAwake = it }
        if (Link.isReceiver) {
            divider()
            toggle("其他应用也允许附件中转", "微信默认可用。开启后，其他普通文本框无法直接插入的文件也可传到本机。点接收栏「处理附件」后手动分享或另存为，临时文件保留 30 分钟。",
                Options.relayOthers, 0) {
                Options.relayOthers = it
                Link.preferenceChanged()
            }
        }
    }

    private fun inputCard() = card().apply {
        add(label("输入与操控", 18, ink, true))
        val sizes = listOf(16, 19, 23, 27)
        val sizeLabel = label("输入字号  ${Options.fontSize} sp", 15, ink)
        add(sizeLabel, 18)
        add(segments(listOf("小", "标准", "大", "特大"), sizes.indexOf(Options.fontSize)) {
            Options.fontSize = sizes[it]
            sizeLabel.text = "输入字号  ${sizes[it]} sp"
        }, 10)
        divider()
        add(label("圆盘连移速度", 15, ink))
        val speeds = listOf(.65f, 1f, 1.5f)
        add(segments(listOf("慢速", "标准", "快速"), speeds.indexOf(Options.padSpeed)) {
            Options.padSpeed = speeds[it]
        }, 10)
        add(label("按住可连续移动。上下每次一行，速度为左右的一半。", 13), 8)
        divider()
        toggle("触感反馈", "按住选中或推动圆盘时轻振。", Options.haptic, 0) {
            Options.haptic = it
        }
    }

    private fun LinearLayout.toggle(
        name: String, detail: String, initial: Boolean, top: Int = 10, changed: (Boolean) -> Unit
    ) {
        val control = Switch(context).apply {
            contentDescription = name
            minHeight = dp(48)
            minWidth = dp(52)
            isChecked = initial
            setOnCheckedChangeListener { _, value -> changed(value) }
        }
        add(row().apply {
            addView(label(name, 16, ink, true).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(0, FIT, 1f))
            addView(control)
            setOnClickListener { control.toggle() }
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, top)
        add(label(detail, 13))
    }

    private fun segments(items: List<String>, selected: Int, change: (Int) -> Unit) = row().apply {
        background = shape(surface, 13)
        pad(3, 3)
        var active = selected.takeIf { it in items.indices } ?: 1
        fun paintChoices() {
            for (i in items.indices) {
                val button = getChildAt(i) as Button
                button.isSelected = i == active
                button.setTextColor(if (button.isSelected) Color.WHITE else muted)
                button.background = ripple(if (button.isSelected) blue else surface)
            }
        }
        items.forEachIndexed { index, name ->
            val key = action(name) {
                if (active != index) {
                    active = index
                    paintChoices()
                    change(index)
                }
            }
            key.textSize = 14f
            key.pad(2, 7)
            addView(key, LayoutParams(0, FIT, 1f))
        }
        paintChoices()
    }

    private fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
    private fun View.pad(x: Int, y: Int) = setPadding(dp(x), dp(y), dp(x), dp(y))
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun card() = column().apply {
        background = shape(Color.WHITE, 18).apply { setStroke(dp(1), border) }
        pad(17, 17)
    }
    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }
    private fun ripple(color: Int) = RippleDrawable(
        ColorStateList.valueOf(0x231763d9), shape(color, 11), null)
    private fun LinearLayout.add(view: View, top: Int = 0) {
        addView(view, LayoutParams(FILL, FIT).apply { topMargin = dp(top) })
    }
    private fun LinearLayout.divider() {
        addView(View(context).apply { setBackgroundColor(border) }, LayoutParams(FILL, dp(1)).apply {
            topMargin = dp(15)
            bottomMargin = dp(12)
        })
    }
    private fun label(value: String, size: Int, color: Int = muted, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            setLineSpacing(0f, 1.12f)
            if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }
    private fun action(
        value: String, color: Int = blue, fill: Int = tint, click: () -> Unit
    ) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 15f
        setTextColor(color)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        background = ripple(fill)
        stateListAnimator = null
        minWidth = 0
        minHeight = dp(48)
        pad(8, 9)
        setOnClickListener { click() }
    }
    private fun TextView.show(value: String) {
        if (text != value) text = value
    }
    private fun View.enabledWhen(available: Boolean) {
        isEnabled = available
        alpha = if (available) 1f else .48f
    }
}
