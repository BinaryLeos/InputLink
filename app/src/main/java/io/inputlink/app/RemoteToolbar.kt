package io.inputlink.app

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class RemoteToolbar(
    context: Context,
    private val paste: () -> Unit,
    private val pick: (Boolean) -> Unit,
    private val move: (String, Boolean) -> Unit,
    private val ready: () -> Boolean
) : LinearLayout(context) {
    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
    private val tools = LinearLayout(context).apply {
        isMotionEventSplittingEnabled = true
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
    }
    private val row = LinearLayout(context).apply {
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
    }
    private val strip = HorizontalScrollView(context).apply {
        visibility = GONE
        isFocusable = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        addView(row, WRAP_CONTENT, MATCH_PARENT)
    }
    private var platform = ""
    private var ticket = ""
    private var field: Target? = null
    private var profile: ToolbarLayout? = null
    private val buttons = mutableListOf<ToolKey>()
    private val gesture = ToolbarGesture()
    private val select = ToolKey(context, ToolButton("select"), "")
    private var selectionPointer = -1
    private val pad = DirectionPad(context) { direction ->
        if (current() && field != null) {
            clearModifiers()
            move(direction, select.isPressed || select.isSelected)
        }
    }
    var compact = false
    val expanded get() = strip.visibility == VISIBLE
    var sizes = ToolbarHeights(dp(68), 0, 0)
    val hasShortcuts get() = profile?.slots?.any { it.kind == "keys" || it.kind == "shortcut" } == true

    init {
        orientation = VERTICAL
        layoutDirection = LAYOUT_DIRECTION_LTR
        visibility = GONE
        addView(strip, LayoutParams(MATCH_PARENT, dp(52)))
        addView(tools, LayoutParams(MATCH_PARENT, dp(68)))
        select.setOnTouchListener { key, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (current()) {
                    clearModifiers()
                    selectionPointer = event.getPointerId(0)
                    key.isSelected = false
                    key.isPressed = true
                    if (Options.haptic) key.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == selectionPointer)
                    releaseSelection()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> releaseSelection()
            }
            true
        }
        // Accessibility and keyboard users can toggle selection instead of holding two fingers.
        select.setOnClickListener { if (current()) it.isSelected = !it.isSelected }
    }

    private fun releaseSelection() {
        selectionPointer = -1
        select.isPressed = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val gap = dp(if (width < dp(340)) 2 else 3)
        fun fit(view: View, height: Int) {
            if (view == pad) return
            view.layoutParams.height = minOf(dp(48), (height - dp(2)).coerceAtLeast(0))
            if (view is ToolKey) view.condensed = height < dp(48)
        }
        // Margins scale by the same weight, so the pad, including its padding, spans two slots.
        for (index in 0 until tools.childCount) {
            val lp = tools.getChildAt(index).layoutParams as LayoutParams
            lp.leftMargin = (lp.weight * gap).roundToInt()
            lp.rightMargin = lp.leftMargin
            fit(tools.getChildAt(index), sizes.main)
        }
        strip.layoutParams.height = sizes.strip
        if (expanded) for (index in 0 until row.childCount) fit(row.getChildAt(index), sizes.strip)
        pad.gestureWidth = minOf(dp(if (compact) 68 else 96), (width * .265f).roundToInt())
        tools.layoutParams.height = sizes.main
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun current() = isShown && hasWindowFocus() && platform == Link.keyPlatform &&
        field == Link.remote && ticket == Link.keyTicket

    private fun highlight() {
        for (key in buttons) key.isSelected = when {
            key.button.kind == "keys" -> strip.visibility == VISIBLE
            key.inRow -> key.button.chord?.let(gesture::selected) == true
            else -> false
        }
    }

    private fun clearModifiers() {
        if (gesture.modifiers == 0) return
        gesture.clear()
        highlight()
    }

    fun stopTouches() {
        releaseSelection()
        select.cancelTouch()
        select.isSelected = false
        pad.stop()
        for (view in buttons) view.cancelTouch()
        clearModifiers()
    }

    private fun activate(view: ToolKey) {
        if (!view.isEnabled || !view.isShown || !current()) return
        val item = view.button
        val pressedTicket = ticket
        if (item.kind != "shortcut") clearModifiers()
        when (item.kind) {
            "keys" -> {
                stopTouches()
                strip.visibility = if (strip.visibility == VISIBLE) GONE else VISIBLE
                highlight()
            }
            "paste" -> paste()
            "image", "attachment" -> pick(item.kind == "image")
            "smart", "action" -> {
                val action = item.editorAction(field) ?: return
                if (ready()) Link.editorAction(pressedTicket, action)
            }
            "shortcut" -> {
                val key = gesture.tap(item.chord ?: return, view.inRow)
                highlight()
                val target = field
                if (key == null || !ready() || !current()) return
                if (target?.secret == true) {
                    val control = key.secretEdit() ?: return
                    Link.send(target.id, control)
                } else Link.shortcut(pressedTicket, key)
            }
        }
    }

    private fun button(item: ToolButton, inRow: Boolean): View {
        if (item.kind == "empty") return View(context)
        return ToolKey(context, item, platform, inRow).apply {
            setOnClickListener { activate(this) }
            val key = item.chord
            if (inRow && key != null && key.modifier != 0) {
                setOnLongClickListener {
                    if (isEnabled && isShown && current()) {
                        gesture.hold(key)
                        highlight()
                    }
                    true
                }
            }
            buttons.add(this)
        }
    }

    private fun install(layout: ToolbarLayout) {
        profile = layout
        tools.removeAllViews()
        row.removeAllViews()
        buttons.clear()
        strip.visibility = GONE
        strip.scrollTo(0, 0)
        if (layout.paired) tools.addView(select, LayoutParams(0, dp(48), 1f))
        for (item in layout.slots) tools.addView(button(item, false), LayoutParams(0, dp(48), 1f))
        if (layout.paired) tools.addView(pad, LayoutParams(0, MATCH_PARENT, 2f))
        if (layout.slots.none { it.kind == "keys" }) return
        for (item in layout.row) {
            row.addView(button(item, true), LayoutParams(WRAP_CONTENT, dp(48)).apply {
                setMargins(dp(3), 0, dp(3), 0)
            })
        }
    }

    fun bind(target: Target?) {
        val next = Link.keyPlatform
        val saved = if (next.isEmpty()) legacy else Options.toolbar(next)
        val layout = if (target?.acceptsSecretKeys == true) saved.forSecretField() else saved
        val rebuild = next != platform || layout != profile
        if (rebuild || field != target || ticket != Link.keyTicket) stopTouches()
        platform = next
        ticket = Link.keyTicket
        field = target
        if (rebuild) install(layout)

        // A Windows key target exists independently from the (possibly absent) text field.
        val visible = target != null || platform == "windows" && Link.remote == null || Link.mouseTicket.isNotEmpty()
        visibility = if (visible) VISIBLE else GONE
        val canPress = visible && ticket.isNotEmpty() && target?.secret != true && !Link.fileBusy
        if (!canPress) clearModifiers()
        select.available(target != null)
        pad.isEnabled = target != null
        pad.alpha = if (pad.isEnabled) 1f else .42f
        for (key in buttons) {
            val item = key.button
            val enabled = when (item.kind) {
                "paste" -> target != null
                "image", "attachment" -> {
                    val image = item.kind == "image"
                    val relay = target != null && target.canRelay && !target.desktopDraft && !target.directPicker(image)
                    val label = if (image) (if (relay) "传图片" else "图片") else (if (relay) "传文件" else "附件")
                    if (key.text.toString() != label) key.text = label
                    target?.canPick(image) == true && !Link.fileBusy
                }
                "keys" -> layout.row.isNotEmpty()
                "smart", "action" -> {
                    val action = item.editorAction(target)
                    if (item.kind == "smart") {
                        val label = ToolbarDefaults.actionLabel(action.orEmpty())
                        if (key.text.toString() != label) key.text = label
                    }
                    canPress && action != null
                }
                "shortcut" -> canPress || (target?.acceptsSecretKeys == true &&
                    item.chord?.secretEdit() != null && !Link.fileBusy)
                else -> false
            }
            key.available(enabled)
        }
    }

    private companion object {
        val legacy = ToolbarDefaults.layout("")
    }
}
