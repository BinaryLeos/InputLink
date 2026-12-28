package io.inputlink.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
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
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.roundToInt

@Suppress("DEPRECATION")
class SettingsActivity : Activity() {
    companion object {
        const val EXTRA_UPDATES = "io.inputlink.app.updates"
        const val EXTRA_PLATFORM = "io.inputlink.app.platform"
        private const val TOOLBAR = 2
        private const val ABOUT = 4
        internal var editingToolbar = false
            private set
    }

    internal val blue = 0xff1763d9.toInt()
    internal val ink = 0xff15283f.toInt()
    private val muted = 0xff596f89.toInt()
    internal val surface = 0xfff5f7fa.toInt()
    internal val border = 0xffdce5ef.toInt()
    internal val tint = 0xffe6efff.toInt()
    private val green = 0xff007868.toInt()
    private lateinit var current: TextView
    private lateinit var latest: TextView
    private lateinit var status: TextView
    private lateinit var check: Button
    private var visible = false
    private var tab = 0
    private val pages = mutableListOf<ScrollView>()
    private lateinit var toolbarEditor: ToolbarSettings
    private lateinit var mouse: MouseSettings
    private lateinit var saveBar: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyInputOrientation()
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
            addView(action("返回", blue, Color.WHITE) { leaveSettings() }, dp(70), FIT)
            addView(label("设置", 19, ink, true).apply { gravity = Gravity.CENTER },
                LayoutParams(0, FIT, 1f))
            addView(View(context), dp(70), 1)
        })
        tab = savedInstanceState?.getInt("tab") ?:
            if (intent.getBooleanExtra(EXTRA_UPDATES, false)) ABOUT else 0
        val tabs = segments(listOf("常规", "输入", "功能栏", "鼠标", "关于"), tab, ::selectTab)
        root.add(row().apply {
            setBackgroundColor(Color.WHITE)
            pad(12, 4)
            add(tabs)
        })
        val wide = resources.configuration.screenWidthDp >= 760
        fun page(first: View, second: View? = null) {
            val twin = wide && second != null
            val content = if (twin) row().apply { gravity = Gravity.TOP } else column()
            content.pad(if (wide) 20 else 12, 14)
            if (twin) {
                content.addView(first, LayoutParams(0, FIT, 1f))
                content.addView(second, LayoutParams(0, FIT, 1f).apply { marginStart = dp(16) })
            } else {
                content.add(first)
                if (second != null) content.add(second, 14)
            }
            val host = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
            host.addView(content, FILL, FIT)
            host.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
                val width = minOf(dp(if (twin) 1024 else 620), r - l)
                if (width > 0 && content.layoutParams.width != width)
                    content.layoutParams = content.layoutParams.apply { this.width = width }
            }
            val scroll = ScrollView(this).apply {
                isFillViewport = true
                addView(host, FILL, FIT)
            }
            val y = savedInstanceState?.getInt("scroll." + pages.size) ?: 0
            if (y > 0) scroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int,
                                            ol: Int, ot: Int, oldRight: Int, ob: Int) {
                    if (b <= t) return
                    v.removeOnLayoutChangeListener(this)
                    v.scrollTo(0, y)
                }
            })
            pages += scroll
            root.addView(scroll, LayoutParams(FILL, 0, 1f))
        }
        page(connectionCard(), exitCard())
        page(inputCard(), controlsCard())
        toolbarEditor = ToolbarSettings(this, savedInstanceState, ::updateSaveBar)
        page(toolbarEditor.view)
        mouse = MouseSettings(this)
        if (Link.isReceiver) page(mouse.receiver, mouse.layouts) else page(mouse.layouts, mouse.receiver)
        page(updateCard(), aboutCard())
        saveBar = row().apply {
            setBackgroundColor(Color.WHITE)
            pad(12, 6)
            addView(action("取消") { toolbarEditor.cancel() }, LayoutParams(0, FIT, 1f))
            addView(action("完成", Color.WHITE, blue) { toolbarEditor.save() },
                LayoutParams(0, FIT, 1f).apply { marginStart = dp(10) })
        }
        root.add(saveBar)
        selectTab(tab)
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::leaveSettings)
        }
        refresh()
    }

    private fun selectTab(next: Int) {
        tab = next
        pages.forEachIndexed { index, page ->
            page.visibility = if (index == tab) View.VISIBLE else View.GONE
        }
        updateSaveBar()
    }

    private fun updateSaveBar() {
        editingToolbar = visible && (tab == TOOLBAR || toolbarEditor.dirty)
        saveBar.visibility = if (tab == TOOLBAR && toolbarEditor.dirty) View.VISIBLE else View.GONE
    }

    // API 33+ uses the platform dispatcher registered in onCreate. Older
    // releases still need this Activity hook for both gestures and back keys.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Fallback for Android 9–12")
    override fun onBackPressed() = leaveSettings()

    private fun leaveSettings() {
        if (!toolbarEditor.dirty) return finish()
        AlertDialog.Builder(this)
            .setTitle("保存功能栏更改？")
            .setMessage("将保存这次修改的所有布局。")
            .setPositiveButton("保存") { _, _ -> toolbarEditor.save(); finish() }
            .setNegativeButton("放弃更改") { _, _ -> finish() }
            .setNeutralButton("继续编辑", null)
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab)
        pages.forEachIndexed { index, page -> outState.putInt("scroll.$index", page.scrollY) }
        toolbarEditor.saveState(outState)
    }

    override fun onDestroy() {
        toolbarEditor.close()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        visible = true
        mouse.refreshService(Link.mouseServiceEnabled)
        updateSaveBar()
        Updates.foreground(this) { runOnUiThread { if (visible) refresh() } }
        refresh()
    }

    override fun onPause() {
        visible = false
        editingToolbar = false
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
        add(status, 12)
        check = action("检查更新", Color.WHITE, blue) {
            Updates.manual(this@SettingsActivity)
            refresh()
        }
        add(check, 14)
    }

    // Change just the live fields. Keep the scroll position and focused switch.
    private fun refresh() {
        current.show(Updates.current)
        latest.show(Updates.latest.ifBlank { "待检查" })
        latest.setTextColor(if (Updates.hasUpdate) green else ink)
        status.show(Updates.status.ifBlank { "自动检查并更新" })
        check.show(Updates.action)
        check.enabledWhen(!Updates.busy)
    }

    private fun connectionCard() = card().apply {
        add(label("连接与隐私", 18, ink, true))
        toggle("同步编辑", "两端共享正文、光标、选区和草稿中可见的图片预览。任一端关闭此功能，或遇到已识别的密码框、超过 256 KiB 或无法读取全文的输入框时，仅显示本段输入。",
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
        add(label("输入显示", 18, ink, true))
        val sizes = listOf(16, 19, 23, 27)
        val sizeLabel = label("输入字号  ${Options.fontSize} sp", 15, ink)
        val samples = mutableListOf<() -> Unit>()
        add(sizeLabel, 18)
        add(segments(listOf("小", "标准", "大", "特大"), sizes.indexOf(Options.fontSize)) {
            Options.fontSize = sizes[it]
            sizeLabel.text = "输入字号  ${sizes[it]} sp"
            samples.forEach { refresh -> refresh() }
        }, 10)
        add(label("只改变本机输入框的显示。正文中有行内图片时，自动使用图文混排行距。", 13), 10)
        divider()
        samples += spacingControl(false)
        divider()
        samples += spacingControl(true)
    }

    private fun LinearLayout.spacingControl(withPictures: Boolean): () -> Unit {
        val name = if (withPictures) "图文混排行距" else "纯文字行距"
        val heading = label("", 15, ink, true)
        val slider = SeekBar(context).apply {
            max = RemoteSpacing.range.last
            min = RemoteSpacing.range.first
            progress = Options.lineSpacing.percent(withPictures)
            keyProgressIncrement = 1
            progressTintList = ColorStateList.valueOf(blue)
            thumbTintList = ColorStateList.valueOf(blue)
            contentDescription = name
        }
        val default = RemoteSpacing.defaults.percent(withPictures)
        val reset = action("恢复默认", blue, Color.WHITE) { slider.progress = default }.apply {
            textSize = 14f
            contentDescription = "恢复默认$name"
        }
        add(row().apply {
            addView(heading, LayoutParams(0, FIT, 1f))
            addView(reset)
        })
        fun step(text: String, description: String, amount: Int) = action(text) {
            slider.incrementProgressBy(amount)
        }.apply {
            pad(0, 0)
            textSize = 22f
            contentDescription = description + name
        }
        val minus = step("−", "减小", -1)
        val plus = step("+", "增大", 1)
        add(row().apply {
            addView(minus, dp(48), dp(48))
            addView(slider, LayoutParams(0, dp(48), 1f))
            addView(plus, dp(48), dp(48))
        })
        val preview = label("", Options.fontSize, ink).apply {
            background = shape(surface, 12)
            pad(12, 8)
            contentDescription = name + "预览"
        }
        add(preview, 10)
        fun showFont() {
            preview.textSize = Options.fontSize.toFloat()
            val sample = SpannableString(if (withPictures) "周六见 \uFFFC\n下午三点" else "周六见\n下午三点")
            if (withPictures) {
                // Use the editor's baseline and line metrics, but only a local sample.
                val side = (preview.textSize * 2.2f).roundToInt()
                val icon = requireNotNull(context.getDrawable(android.R.drawable.ic_menu_gallery)).mutate()
                icon.setTint(blue)
                icon.setBounds(0, 0, side, side)
                val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                icon.draw(Canvas(bitmap))
                val start = sample.indexOf(PICTURE)
                sample.setSpan(PictureSpan(bitmap), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            preview.text = sample
        }
        fun showSpacing(percent: Int) {
            val value = String.format(Locale.ROOT, "%.2f 倍", percent / 100f)
            heading.text = SpannableString("$name  $value").apply {
                setSpan(ForegroundColorSpan(blue), length - value.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (Build.VERSION.SDK_INT >= 30) slider.stateDescription = value
            else slider.contentDescription = "$name $value"
            minus.enabledWhen(percent > slider.min)
            plus.enabledWhen(percent < slider.max)
            reset.enabledWhen(percent != default)
            preview.setLineSpacing(0f, percent / 100f)
        }
        showFont()
        showSpacing(slider.progress)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            private fun save() = Options.saveLineSpacing(Options.lineSpacing.changed(withPictures, slider.progress))
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                showSpacing(progress)
                if (!dragging) save()
            }
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                save()
            }
        })
        return ::showFont
    }

    private fun controlsCard() = card().apply {
        add(label("操控", 18, ink, true))
        add(label("圆盘连移速度", 15, ink), 18)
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

    private fun exitCard() = card().apply {
        add(label("高清图片缓存", 18, ink, true))
        add(label("Codex 清晰图加密保存在本机。切到后台、断线或移除图片后仍可复用。退出时清空，不影响相册和配对。", 14), 10)
        add(action("退出 InputLink 并清空缓存") {
            if (!toolbarEditor.dirty) exitApp()
            else AlertDialog.Builder(this@SettingsActivity)
                .setTitle("退出前保存功能栏更改？")
                .setPositiveButton("保存并退出") { _, _ -> toolbarEditor.save(); exitApp() }
                .setNegativeButton("放弃并退出") { _, _ -> exitApp() }
                .setNeutralButton("取消", null).show()
        }, 12)
    }

    private fun exitApp() {
        setResult(RESULT_OK)
        finish()
    }

    private fun aboutCard() = card().apply {
        add(label("关于 InputLink", 18, ink, true))
        val project = "https://github.com/BinaryLeos/InputLink"
        add(label("GitHub 项目", 14), 16)
        add(label(project, 14, blue).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
            background = ripple(Color.WHITE)
            isFocusable = true
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(project)))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, "未找到能打开此链接的应用", Toast.LENGTH_SHORT).show()
                } catch (_: SecurityException) {
                    Toast.makeText(context, "系统不允许打开此链接", Toast.LENGTH_SHORT).show()
                }
            }
        })
        add(action("第三方开源许可") {
            val notices = resources.openRawResource(R.raw.third_party_notices).bufferedReader().use { it.readText() }
            AlertDialog.Builder(this@SettingsActivity)
                .setTitle("第三方开源许可")
                .setMessage(notices)
                .setPositiveButton("关闭", null)
                .show()
        }, 6)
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

    internal fun segments(items: List<String>, selected: Int, change: (Int) -> Unit) = row().apply {
        background = shape(surface, 13)
        pad(3, 3)
        var active = selected.takeIf { it in items.indices } ?: 1
        fun paintChoices() {
            for (i in items.indices) {
                val button = getChildAt(i) as Button
                button.markChoice(i == active)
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
            key.maxLines = 1
            key.setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            addView(key, LayoutParams(0, FIT, 1f))
        }
        paintChoices()
    }

    internal fun Button.markChoice(selected: Boolean) {
        isSelected = selected
        setTextColor(if (selected) Color.WHITE else muted)
        background = ripple(if (selected) blue else surface)
    }

    internal fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
    private fun View.pad(x: Int, y: Int) = setPadding(dp(x), dp(y), dp(x), dp(y))
    internal fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    internal fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    internal fun card() = column().apply {
        background = shape(Color.WHITE, 18).apply { setStroke(dp(1), border) }
        pad(17, 17)
    }
    internal fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }
    private fun ripple(color: Int) = RippleDrawable(
        ColorStateList.valueOf(0x231763d9), shape(color, 11), null)
    internal fun LinearLayout.add(view: View, top: Int = 0) {
        addView(view, LayoutParams(FILL, FIT).apply { topMargin = dp(top) })
    }
    private fun LinearLayout.divider() {
        addView(View(context).apply { setBackgroundColor(border) }, LayoutParams(FILL, dp(1)).apply {
            topMargin = dp(15)
            bottomMargin = dp(12)
        })
    }
    internal fun label(value: String, size: Int, color: Int = muted, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            setLineSpacing(0f, 1.12f)
            if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }
    internal fun action(
        value: String, color: Int = blue, fill: Int = tint, click: (() -> Unit)? = null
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
        if (click != null) setOnClickListener { click() }
    }
    private fun TextView.show(value: String) {
        if (text != value) text = value
    }
    internal fun View.enabledWhen(available: Boolean) {
        isEnabled = available
        alpha = if (available) 1f else .48f
    }
}
