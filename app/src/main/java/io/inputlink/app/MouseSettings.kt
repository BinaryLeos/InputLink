package io.inputlink.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT as FILL
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT as FIT
import android.widget.LinearLayout.LayoutParams
import android.widget.RadioButton
import android.widget.Toast

/** Both cards belong to the same single-choice group, including in the wide layout. */
internal class MouseSettings(private val host: SettingsActivity) {
    private val choices = mutableMapOf<MouseLayout, RadioButton>()
    val layouts = with(host) {
        column().apply {
            add(section("单手模式", MouseLayout.SINGLE, MouseLayout.SINGLE_SWAPPED,
                "在遥控页点手掌图标换手，整组按键移到另一侧，左右键顺序不变。点模拟屏上方的「横屏」可放大操控，进入输入框时自动回到竖屏。"))
            add(section("双手模式", MouseLayout.BUTTONS_LEFT, MouseLayout.BUTTONS_RIGHT,
                "竖屏时点左键上方的手掌图标，按键栏会移到另一侧。按住左键，另一只手滑动可拖拽。上下拨动滚轮，拨得越远滚得越快，松手即停。横屏时直接滑动模拟屏，点按只定位。"), 14)
        }
    }
    private val serviceStatus = host.label("", 14, host.blue, true)
    private val layoutStatus = host.label("", 14, host.blue, true)
    val receiver = with(host) {
        card().apply {
            add(row().apply {
                addView(label("安卓接收端", 18, ink, true), LayoutParams(0, FIT, 1f))
                addView(serviceStatus)
            })
            add(label("只需在被控制的手机或平板上开启。选择「接收端」，保持「InputLink 远程输入」为当前键盘，再到系统无障碍设置中开启「InputLink 鼠标」。", 14), 12)
            add(label("鼠标服务无需读取窗口内容。左键点按，右键长按，滚轮上下滑动。遇到已识别的系统敏感页面会暂停。", 14), 10)
            add(row().apply {
                addView(label("窗口布局（可选）", 16, ink, true), LayoutParams(0, FIT, 1f))
                addView(layoutStatus)
            }, 16)
            add(label("要显示安卓窗口和应用图标，请另行开启「InputLink 窗口布局」。系统要求授予读取窗口内容权限。应用在本机用窗口所属包名和启动器任务栏按钮说明匹配图标，仅同步布局、活动状态和图标。对方可据此识别应用。关闭后仍可使用鼠标。", 14), 10)
            add(label("仅当已配对设备的遥控页在前台时，对方才能操作本机，包括点击发送或删除。请只配对可信设备，不用时关闭服务。", 14, ink, true), 10)
            add(action("打开系统无障碍设置") {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, "请在系统设置中查找「无障碍」", Toast.LENGTH_LONG).show()
                } catch (_: SecurityException) {
                    Toast.makeText(context, "系统不允许打开无障碍设置", Toast.LENGTH_LONG).show()
                }
            }, 14)
        }
    }

    fun refreshService(enabled: Boolean) {
        serviceStatus.text = if (enabled) "服务已开启" else "服务未开启"
        layoutStatus.text = if (Link.layoutServiceEnabled) "已开启" else "未开启"
    }

    private fun section(title: String, first: MouseLayout, second: MouseLayout, hint: String) = with(host) {
        card().apply {
            add(label(title, 18, ink, true))
            add(row().apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                addView(choice(title, first), LayoutParams(0, FIT, 1f))
                addView(choice(title, second), LayoutParams(0, FIT, 1f).apply { marginStart = dp(10) })
            }, 12)
            add(label(hint, 13), 10)
        }
    }

    private fun choice(mode: String, layout: MouseLayout) = with(host) {
        val caption = when (layout) {
            MouseLayout.SINGLE -> "左键在左"
            MouseLayout.SINGLE_SWAPPED -> "左键在右"
            MouseLayout.BUTTONS_LEFT -> "左手按键"
            MouseLayout.BUTTONS_RIGHT -> "右手按键"
        }
        column().apply {
            val outline = shape(Color.WHITE, 13)
            background = outline
            setPadding(dp(6), dp(6), dp(6), 0)
            val radio = RadioButton(context).apply {
                text = caption
                contentDescription = "$mode，$caption"
                minHeight = dp(48)
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, TypedValue.COMPLEX_UNIT_SP)
                fun highlight(active: Boolean) {
                    setTextColor(if (active) blue else ink)
                    outline.setStroke(dp(if (active) 2 else 1), if (active) blue else border)
                }
                isChecked = layout == Options.mouseLayout
                highlight(isChecked)
                setOnCheckedChangeListener { _, active -> highlight(active) }
                setOnClickListener {
                    Options.mouseLayout = layout
                    choices.forEach { (id, button) -> button.isChecked = id == layout }
                }
            }
            choices[layout] = radio
            addView(preview(layout).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }, FILL, dp(88))
            addView(radio, LayoutParams(FIT, FIT).apply { gravity = Gravity.CENTER_HORIZONTAL })
            setOnClickListener { radio.performClick() }
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    private fun preview(layout: MouseLayout) = with(host) {
        fun cell(text: String, pad: Boolean = false) = label(text, 12, if (pad) blue else ink, true).apply {
            gravity = Gravity.CENTER
            background = shape(if (pad) tint else surface, 6)
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(8, 12, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        val pad = cell("单指滑动", true)
        val single = layout.single
        val keys = if (single) row() else column()
        val hand = object : View(host) {
            private val icon = HandSwitchIcon()

            override fun onDraw(canvas: Canvas) {
                val diameter = minOf(17f * resources.displayMetrics.density, width.toFloat(), height.toFloat())
                icon.draw(canvas, width / 2f, height / 2f, diameter)
            }
        }
        if (!single) keys.addView(hand, LayoutParams(FILL, dp(19)).apply { bottomMargin = dp(4) })
        val labels = listOf("左键", "滚轮", "右键")
        for (text in if (layout == MouseLayout.SINGLE_SWAPPED) labels.reversed() else labels) {
            val size = if (single) LayoutParams(0, FILL, 1f) else LayoutParams(FILL, 0, 1f)
            val gap = dp(1)
            size.setMargins(gap, gap, gap, gap)
            keys.addView(cell(text), size)
        }
        if (single) column().apply {
            addView(pad, LayoutParams(FILL, 0, 1f).apply { bottomMargin = dp(2) })
            addView(row().apply {
                addView(keys, LayoutParams(0, FILL, 2f))
                addView(hand, if (Options.mouseLeftHand) 1 else 0, LayoutParams(0, FILL, 1f))
            }, FILL, dp(21))
        } else row().apply {
            val left = layout == MouseLayout.BUTTONS_LEFT
            addView(pad, LayoutParams(0, FILL, 1f))
            addView(keys, if (left) 0 else 1, LayoutParams(dp(36), FILL).apply {
                if (left) marginEnd = dp(2) else marginStart = dp(2)
            })
        }
    }
}
