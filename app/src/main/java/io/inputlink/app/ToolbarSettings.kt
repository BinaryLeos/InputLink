package io.inputlink.app

import android.graphics.Color
import android.os.Bundle
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT as FIT
import android.widget.HorizontalScrollView
import android.widget.LinearLayout.LayoutParams
import android.widget.Switch
import android.widget.Toast

/** The editor owns a draft. It never sends input, even when the phone is paired. */
@Suppress("DEPRECATION")
internal class ToolbarSettings(
    private val host: SettingsActivity, state: Bundle?, private val changed: () -> Unit
) {
    private val systems = listOf("android", "windows")
    private var platform = (state?.getString("platform")
        ?: host.intent.getStringExtra(SettingsActivity.EXTRA_PLATFORM) ?: Link.keyPlatform)
        .takeIf { it in systems } ?: "android"
    private val drafts = systems.associateWith { system ->
        state?.getString("draft.$system")?.let { ToolbarProfile.decode(system, it) }
            ?: Options.toolbarProfile(system)
    }.toMutableMap()
    private val profile get() = drafts.getValue(platform)
    private val active get() = profile.current
    private var dialog: ToolbarButtonDialog? = null
    private var strip: HorizontalScrollView? = null
    private val offsets = systems.associateWith { state?.getInt("offset.$it") ?: 0 }.toMutableMap()
    val view = host.column()
    val dirty get() = drafts.any { (system, value) -> value != Options.toolbarProfile(system) }

    init {
        render()
        state?.getBundle("button")?.let { edit(it.getBoolean("expanded"), it.getInt("index"), it) }
    }

    fun saveState(out: Bundle) {
        out.putString("platform", platform)
        rememberScroll()
        for ((system, draft) in drafts) {
            out.putString("draft.$system", draft.encode(system))
            out.putInt("offset.$system", offsets.getValue(system))
        }
        dialog?.saveState()?.let { out.putBundle("button", it) }
    }

    fun close() {
        dialog?.dismiss()
    }

    fun save() {
        Options.saveToolbars(drafts.filter { (system, value) -> value != Options.toolbarProfile(system) })
        changed()
        Toast.makeText(host, "功能栏已保存", Toast.LENGTH_SHORT).show()
    }

    fun cancel() {
        systems.forEach { drafts[it] = Options.toolbarProfile(it) }
        rememberScroll()
        render()
        changed()
    }

    private fun rememberScroll() {
        strip?.let { offsets[platform] = it.scrollX }
    }

    private fun update(next: ToolbarProfile, reveal: Int? = null) {
        rememberScroll()
        drafts[platform] = next
        render(reveal)
        changed()
    }

    private fun render(reveal: Int? = null): Unit = with(host) {
        view.removeAllViews()
        view.add(card().apply {
            add(label("接收端系统", 17, ink, true))
            add(segments(listOf("安卓", "Windows"), systems.indexOf(platform)) {
                rememberScroll()
                platform = systems[it]
                render()
            }, 10)
            add(label("可离线设置。连接后按接收端系统自动切换。", 13), 8)
        })
        view.add(card().apply {
            add(heading("主行", false))
            val pair = Switch(host).apply {
                isChecked = active.paired
                minHeight = dp(48)
                contentDescription = "按住选中和摇杆"
                setOnCheckedChangeListener { _, value ->
                    if (active.paired != value) update(profile.switchMode())
                }
            }
            add(row().apply {
                addView(label("按住选中和摇杆", 15, ink), LayoutParams(0, FIT, 1f))
                addView(pair)
                setOnClickListener { pair.toggle() }
            })
            add(row().apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                fun slot(button: ToolButton, index: Int) {
                    val key = toolbarPreview(host, platform, button)
                    if (index >= 0) configure(key, false, index)
                    addView(key, LayoutParams(0, dp(48), 1f).apply { setMargins(dp(1), 0, dp(1), 0) })
                }
                if (active.paired) slot(ToolButton("select"), -1)
                active.slots.forEachIndexed { i, button -> slot(button, i) }
                if (active.paired) {
                    addView(label("◉  摇杆", 14, blue, true).apply {
                        gravity = Gravity.CENTER
                        contentDescription = "摇杆，固定占两格"
                    }, LayoutParams(0, dp(48), 2f).apply { setMargins(dp(2), 0, dp(2), 0) })
                }
            }, 6)
            add(label("点按格子编辑，长按拖动可排序。开关摇杆时，两套主行分别保留。", 13), 12)
        }, 12)
        view.add(card().apply {
            add(heading("展开行", true))
            val buttons = row().apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                active.row.forEachIndexed { index, button ->
                    val key = action(button.caption()).apply {
                        minWidth = dp(54)
                        configure(this, true, index)
                    }
                    addView(key, LayoutParams(FIT, FIT).apply { marginEnd = dp(6) })
                }
            }
            val scroll = HorizontalScrollView(host).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                addView(buttons, FIT, FIT)
            }
            strip = scroll
            add(scroll, 6)
            scroll.post {
                if (strip !== scroll) return@post
                scroll.scrollTo(offsets.getValue(platform), 0)
                val key = reveal?.let { buttons.getChildAt(it) } ?: return@post
                if (key.left < scroll.scrollX) scroll.scrollTo(key.left, 0)
                if (key.right > scroll.scrollX + scroll.width) scroll.scrollTo(key.right - scroll.width, 0)
            }
            val hasKeys = active.slots.any { it.kind == "keys" }
            val system = if (platform == "windows") "Windows" else "安卓"
            add(label(if (hasKeys) "左右滑动查看更多。两套主行共用此行，点「$system 功能键」展开或收起。"
                else "在主行添加「$system 功能键」才能展开。移除入口仍会保留这里的按键。", 13), 10)
            val room = active.row.size < ToolbarProfile.MAX_KEYS
            add(action(if (room) "＋ 添加按键" else "已达 ${ToolbarProfile.MAX_KEYS} 个按键") {
                edit(true, active.row.size)
            }.apply { enabledWhen(room) }, 10)
        }, 12)
        view.add(label("这里只预览布局。点「完成」保存所有更改，点「取消」放弃本次修改。", 13), 14)
    }

    private fun heading(title: String, expanded: Boolean) = with(host) {
        row().apply {
            addView(label(title, 17, ink, true), LayoutParams(0, FIT, 1f))
            addView(action("恢复默认", blue, Color.WHITE) {
                update(profile.reset(platform, expanded), if (expanded) 0 else null)
            }.apply { contentDescription = "恢复${title}默认布局" })
        }
    }

    private fun ToolButton.caption(): String = when (kind) {
        "shortcut" -> chord!!.display() + if (label.isEmpty()) "" else "\n$label"
        else -> ToolbarDefaults.actionLabel(label)
    }

    private fun items(expanded: Boolean) = if (expanded) active.row else active.slots

    private fun edit(expanded: Boolean, index: Int, saved: Bundle? = null) {
        if (dialog != null) return
        val list = items(expanded)
        if (index !in list.indices && !(expanded && index == list.size && index < ToolbarProfile.MAX_KEYS)) return
        dialog = ToolbarButtonDialog(host, platform, expanded, index, active, saved, { result, at ->
            update(profile.replace(expanded, result), if (expanded) at else null)
        }, { dialog = null })
    }

    private data class Drag(val expanded: Boolean, val index: Int, val source: ToolbarProfile)

    private fun configure(key: View, expanded: Boolean, index: Int) {
        key.setOnClickListener { edit(expanded, index) }
        key.setOnLongClickListener {
            it.startDragAndDrop(null, View.DragShadowBuilder(it), Drag(expanded, index, profile), 0)
        }
        key.setOnDragListener { target, event ->
            val drag = event.localState as? Drag ?: return@setOnDragListener false
            if (drag.expanded != expanded || drag.source !== profile) return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_ENTERED -> target.alpha = .5f
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> target.alpha = 1f
                DragEvent.ACTION_DROP -> {
                    target.alpha = 1f
                    if (drag.index != index) {
                        val reordered = items(expanded).toMutableList()
                        reordered.add(index, reordered.removeAt(drag.index))
                        update(profile.replace(expanded, reordered), if (expanded) index else null)
                    }
                }
            }
            true
        }
    }
}
