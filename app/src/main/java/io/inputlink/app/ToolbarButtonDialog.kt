package io.inputlink.app

import android.app.AlertDialog
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT as FILL
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT as FIT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.Spinner

/** Pick a complete command locally. The position list also allows reordering without dragging. */
internal class ToolbarButtonDialog(
    private val host: SettingsActivity, private val platform: String,
    private val expanded: Boolean, private val index: Int, layout: ToolbarLayout, saved: Bundle?,
    private val applyEdit: (List<ToolButton>, Int) -> Unit, closed: () -> Unit
) {
    private val items = if (expanded) layout.row else layout.slots
    private val original = items.getOrNull(index)
    private val chord = original?.chord
    private val categories = buildList {
        if (!expanded) add("功能")
        add("单键")
        add("组合")
        if (platform == "android") add("操作")
    }
    private var category = saved?.getString("category") ?: when (original?.kind) {
        "smart", "action" -> "操作"
        "shortcut" -> if (chord?.mods == 0) "单键" else "组合"
        else -> categories.first()
    }
    private val functions = listOf("paste", "image", "attachment", "keys")
    private val functionNames = listOf("粘贴", "图片", "附件",
        if (platform == "windows") "Windows 功能键" else "安卓功能键")
    private val actions = listOf("") + receiverActions.values
    private val keys = ToolbarDefaults.keys(platform)
    private val primary = keys.filter { KeyChord(it).modifier == 0 }
    private var mods = saved?.getInt("mods") ?: chord?.mods ?: 0
    private var useCharacter = saved?.getBoolean("character") ?: (chord?.key?.length == 1)
    private val func = select(functionNames, saved?.getInt("func") ?: functions.indexOf(original?.kind), "功能")
    private val command = select(actions.map { ToolbarDefaults.actionLabel(it) },
        saved?.getInt("command") ?: actions.indexOf(original?.label), "输入框操作")
    private val single = select(keys.map(::keyName),
        saved?.getInt("single") ?: keys.indexOf(chord?.key ?: "Enter"), "单键")
    private val main = select(primary.map(::keyName),
        saved?.getInt("main") ?: primary.indexOf(chord?.key), "主键")
    private val letter = EditText(host).apply {
        hint = "一个字符，如 C"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine()
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
        setText(saved?.getString("letter") ?: chord?.key?.takeIf { it.length == 1 }.orEmpty())
        minHeight = host.dp(48)
        setSelectAllOnFocus(true)
    }
    private val caption = EditText(host).apply {
        hint = "名称（选填）"
        setSingleLine()
        filters = arrayOf(InputFilter.LengthFilter(12))
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
        setText(saved?.getString("caption") ?: original?.label?.takeIf { chord != null }.orEmpty())
        minHeight = host.dp(48)
    }
    private val offset = if (expanded || !layout.paired) 1 else 2
    private val position = select((0..maxOf(items.lastIndex, index)).map {
        if (expanded) "第 ${it + 1} 个" else "第 ${it + offset} 格"
    }, saved?.getInt("position") ?: index, "移动到")
    private val preview = host.label("", 15, host.blue, true)
    private val combo = host.column()
    private val actionNote = host.label("智能操作跟随当前输入框。固定操作仅在输入框支持时可用。", 13)
    private val dialog: AlertDialog

    init {
        val title = when {
            original == null -> "展开行 · 添加按键"
            expanded -> "展开行 · 第 ${index + 1} 个"
            else -> "主行 · 第 ${index + offset} 格"
        }
        val form = with(host) {
            column().apply {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                setPadding(dp(18), dp(10), dp(18), dp(8))
                add(segments(categories, categories.indexOf(category)) {
                    category = categories[it]
                    refresh()
                })
                add(func, 8)
                add(command, 8)
                add(actionNote, 6)
                add(single, 8)
                combo.add(label("先选修饰键，可多选", 14, ink))
                combo.add(row().apply {
                    keys.filter { KeyChord(it).modifier != 0 }.forEachIndexed { i, key ->
                        val bit = KeyChord(key).modifier
                        val button = action(key).apply {
                            setPadding(dp(2), 0, dp(2), 0)
                            maxLines = 1
                            setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, TypedValue.COMPLEX_UNIT_SP)
                            markChoice(mods and bit != 0)
                            setOnClickListener {
                                mods = mods xor bit
                                markChoice(mods and bit != 0)
                                refresh()
                            }
                        }
                        addView(button, LayoutParams(0, FIT, 1f).apply { if (i > 0) marginStart = dp(3) })
                    }
                }, 6)
                combo.add(segments(listOf("功能键", "输入字符"), if (useCharacter) 1 else 0) {
                    useCharacter = it == 1
                    refresh()
                    if (useCharacter && mods != 0) {
                        letter.requestFocus()
                        letter.post {
                            if (letter.hasFocus() && letter.isShown) {
                                getSystemService(InputMethodManager::class.java)
                                    ?.showSoftInput(letter, InputMethodManager.SHOW_IMPLICIT)
                            }
                        }
                    }
                }, 12)
                combo.add(main, 4)
                combo.add(letter, 4)
                add(combo, 12)
                add(caption, 6)
                add(preview.apply {
                    gravity = Gravity.CENTER
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }, 10)
                add(row().apply {
                    addView(label("移动到", 14, ink))
                    addView(position, LayoutParams(0, FIT, 1f).apply { marginStart = dp(8) })
                }, 12)
            }
        }
        val scroll = ScrollView(host).apply { addView(form, FILL, FIT) }
        val builder = AlertDialog.Builder(host).setTitle(title).setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val item = button() ?: return@setPositiveButton
                val at = position.selectedItemPosition
                val next = items.toMutableList()
                if (original != null) next.removeAt(index)
                next.add(at, item)
                applyEdit(next, at)
            }
        if (expanded && original != null && items.size > 1) {
            builder.setNeutralButton("移除") { _, _ ->
                val next = items.toMutableList().apply { removeAt(index) }
                applyEdit(next, minOf(index, next.lastIndex))
            }
        } else if (!expanded && original?.kind != "empty") {
            builder.setNeutralButton("清空") { _, _ ->
                applyEdit(items.toMutableList().apply { this[index] = ToolButton("empty") }, index)
            }
        }
        dialog = builder.create()
        dialog.setOnDismissListener { closed() }
        dialog.show()
        val watcher = object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refresh()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        }
        letter.addTextChangedListener(watcher)
        caption.addTextChangedListener(watcher)
        refresh()
    }

    private fun select(names: List<String>, initial: Int, title: String) = Spinner(host).apply {
        contentDescription = title
        minimumHeight = host.dp(48)
        adapter = ArrayAdapter(host, android.R.layout.simple_spinner_item, names).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        setSelection(initial.coerceIn(names.indices))
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = refresh()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun keyName(key: String) = when (key) {
        "Enter" -> "Enter　回车"
        "Backspace" -> "Backspace　退格"
        "Delete" -> "Delete　删除"
        "Space" -> "Space　空格"
        "Insert" -> "Insert　插入"
        "Left", "Right", "Up", "Down" -> "$key　${KeyChord(key).compact()}"
        "Home" -> "Home　行首"
        "End" -> "End　行尾"
        "PageUp" -> "Page Up　上翻页"
        "PageDown" -> "Page Down　下翻页"
        else -> key
    }

    private fun button(): ToolButton? {
        val item = when (category) {
            "功能" -> ToolButton(functions[func.selectedItemPosition])
            "操作" -> if (command.selectedItemPosition == 0) ToolButton("smart")
                else ToolButton("action", label = actions[command.selectedItemPosition])
            else -> {
                val key = if (category == "单键") KeyChord(keys[single.selectedItemPosition])
                else {
                    if (mods == 0) return null
                    val name = if (useCharacter) {
                        shortcutCharacter(letter.text) ?: return null
                    } else primary[main.selectedItemPosition]
                    KeyChord(name, mods)
                }
                ToolButton("shortcut", key, caption.text.toString().trim())
            }
        }
        return item.takeIf { it.valid(platform, expanded) }
    }

    private fun refresh() {
        fun View.show(on: Boolean) { visibility = if (on) View.VISIBLE else View.GONE }
        func.show(category == "功能")
        command.show(category == "操作")
        actionNote.show(category == "操作")
        single.show(category == "单键")
        combo.show(category == "组合")
        caption.show(category == "组合" || category == "单键")
        main.show(!useCharacter)
        letter.show(useCharacter)
        letter.isEnabled = mods != 0
        val item = button()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = item != null
        preview.text = when {
            item == null && mods == 0 && category == "组合" -> "请选择至少一个修饰键"
            item == null && useCharacter && category == "组合" -> "请输入一个英文字母、数字或英文符号"
            item == null -> "请检查按键和名称"
            item.chord != null -> item.chord.display() + if (item.label.isBlank()) "" else "　" + item.label
            item.kind in functions -> functionNames[functions.indexOf(item.kind)]
            else -> ToolbarDefaults.actionLabel(item.label)
        }
    }

    fun saveState() = Bundle().apply {
        putBoolean("expanded", expanded)
        putInt("index", index)
        putString("category", category)
        putInt("func", func.selectedItemPosition)
        putInt("command", command.selectedItemPosition)
        putInt("single", single.selectedItemPosition)
        putInt("main", main.selectedItemPosition)
        putInt("mods", mods)
        putBoolean("character", useCharacter)
        putString("letter", letter.text.singleOrNull()?.toString().orEmpty())
        putString("caption", caption.text.toString())
        putInt("position", position.selectedItemPosition)
    }

    fun dismiss() = dialog.dismiss()
}
