package io.inputlink.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT as FILL
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT as FIT
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlin.math.roundToInt

private const val WHITE = Color.WHITE
private val blueInk = 0xff1763d9.toInt()
private val navy = 0xff15283f.toInt()
private val dim = 0xff596f89.toInt()
private val tint = 0xffe6efff.toInt()
private val jade = 0xff007868.toInt()
private val mint = 0xffddf6f0.toInt()
private val border = 0xffdce5ef.toInt()
private val danger = 0xffb43e38.toInt()

internal val Activity.phoneSender get() =
    Link.role == "send" && resources.configuration.smallestScreenWidthDp < 600

internal fun Activity.applyInputOrientation(mouseLandscape: Boolean = false) {
    // Keep the role picker stable until a role is chosen. The receiving
    // device and its foreground apps must remain free to rotate.
    if (Link.role.isEmpty()) return
    val orientation = when {
        !phoneSender -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        mouseLandscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }
    if (requestedOrientation != orientation) requestedOrientation = orientation
}

@Suppress("DEPRECATION")
class MainActivity : Activity() {
    internal var mouseLandscape = false
        private set
    private var connectionBar: View? = null
    private var unregisterBack: (() -> Unit)? = null
    private var regularBarsBehavior = 0
    private lateinit var root: LinearLayout
    // A new mouse grant can arrive just before its screen size. Older receivers
    // may never send the size, in which case the portrait touchpad is essential.
    private val checkMouseDisplay = Runnable {
        if (mouseLandscape && Link.mousePosition == null) {
            setMouseLandscape(false)
            refresh()
        }
    }
    private var panel: RemotePanel? = null
    private var boundTicket: String? = null
    private var prompt: AlertDialog? = null
    private var confirming: Pair<Peer, String>? = null
    private var active = false
    private var lastScreen = ""
    private var scanned: Peer? = null
    private var picking: PickRequest? = null
    private var returnedPicker: PickRequest? = null
    private var picked: PickedFile? = null
    private var projectionRequest = 0L
    private var notificationAsked = false
    private var peerLabel: TextView? = null
    private var fileMessage: TextView? = null
    private var code: String? = null
    private var selected = false
    private var enabled = false
    private var qrBitmap: Bitmap? = null
    private var qrValue: String? = null
    private var menuLabel: TextView? = null
    private val imm get() = getSystemService(InputMethodManager::class.java)!!
    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()
    private val watch = object : Runnable {
        override fun run() {
            if (!active) return
            if (Link.role.isNotEmpty()) {
                selected = Settings.Secure.getString(contentResolver,
                    Settings.Secure.DEFAULT_INPUT_METHOD)?.startsWith("$packageName/") == true
                enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
                code = if (Link.isReceiver && Link.connectedName == null) PairCode.create(this@MainActivity) else null
            }
            refresh()
            root.postDelayed(this, 1200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyInputOrientation()
        root = column()
        root.setBackgroundColor(0xfff5f7fa.toInt())
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val box = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                // In full screen the mouse workspace can use the corners above a side cutout.
                if (mouseLandscape) view.setPadding(0, box.top, 0, box.bottom)
                else view.setPadding(box.left, box.top, box.right, box.bottom)
                insets
            }
        } else root.fitsSystemWindows = true
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        active = true
        Link.enter(this, scanned, picked, returnedPicker)
        returnedPicker = null
        picked = null
        Updates.foreground(this, ::refresh)
        scanned = null
        watch.run()
    }

    // Keep the same subscription through rotation. Leaving the activity or entering
    // an editor always ends this temporary mode, even if Android later restores the task.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        panel?.stopTouches()
        if (panel == null) lastScreen = ""
        refresh()
    }

    internal fun toggleMouseOrientation() {
        if (!mouseLandscape && (!active || !phoneSender || Link.mousePosition == null)) return
        setMouseLandscape(!mouseLandscape)
        refresh()
    }

    private fun setMouseLandscape(wide: Boolean) {
        if (mouseLandscape == wide) return
        if (!wide) DesktopStream.hide()
        panel?.stopTouches()
        mouseLandscape = wide
        root.removeCallbacks(checkMouseDisplay)
        connectionBar?.visibility = if (wide) View.GONE else View.VISIBLE
        unregisterBack?.invoke()
        unregisterBack = null
        if (wide && Build.VERSION.SDK_INT >= 33) {
            val back = android.window.OnBackInvokedCallback { if (mouseLandscape) toggleMouseOrientation() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
            unregisterBack = { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back) }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            root.requestApplyInsets()
            window.insetsController?.apply {
                if (wide) {
                    regularBarsBehavior = systemBarsBehavior
                    systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsets.Type.systemBars())
                } else {
                    systemBarsBehavior = regularBarsBehavior
                    show(WindowInsets.Type.systemBars())
                }
            }
        } else {
            window.decorView.systemUiVisibility = if (wide) View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION else View.SYSTEM_UI_FLAG_VISIBLE
        }
        applyInputOrientation(wide)
    }

    // Newer systems dispatch back through the callback installed only while in landscape.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Legacy back handling for Android 12 and earlier")
    override fun onBackPressed() {
        if (mouseLandscape) toggleMouseOrientation() else super.onBackPressed()
    }

    override fun onPause() {
        active = false
        setMouseLandscape(false)
        Updates.background(this)
        root.removeCallbacks(watch)
        prompt?.dismiss()
        prompt = null
        Link.leave(this, picking)
        boundTicket = null
        panel?.bind(null)
        super.onPause()
    }

    override fun onDestroy() {
        if (projectionRequest != 0L) AndroidDesktop.result(projectionRequest, RESULT_CANCELED, null)
        panel?.dispose()
        if (isFinishing && !isChangingConfigurations) Link.finishTask(taskId)
        super.onDestroy()
    }

    fun pickFile(image: Boolean) {
        if (!active || picking != null) return
        val target = Link.remote ?: return
        picking = Link.requestFile(boundTicket, image) ?: return
        fun launch(gallery: Boolean) = try {
            startActivityForResult(filePicker(target, image, gallery), 82)
            true
        } catch (_: RuntimeException) { false }
        if (launch(true) || image && Build.VERSION.SDK_INT >= 33 && launch(false)) return
        picking = null
        Toast.makeText(this, "无法打开系统选择器", Toast.LENGTH_LONG).show()
    }

    private fun requestProjection() {
        if (!active || projectionRequest != 0L) return
        projectionRequest = AndroidDesktop.begin()
        if (projectionRequest == 0L) return
        if (Build.VERSION.SDK_INT >= 33 && !notificationAsked &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationAsked = true
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 85)
        } else showProjectionConsent()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>,
                                            grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Notifications provide a shortcut to stop sharing. Only the system projection
        // consent dialog below can grant access to the display.
        if (requestCode == 85) showProjectionConsent()
    }

    private fun showProjectionConsent() {
        if (!AndroidDesktop.accepts(projectionRequest)) {
            projectionRequest = 0
            return
        }
        try {
            startActivityForResult(DesktopProjectionService.consent(this), 84)
        } catch (_: RuntimeException) {
            AndroidDesktop.stopped(projectionRequest, "无法打开系统屏幕共享授权")
            projectionRequest = 0
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 84) {
            val session = projectionRequest
            projectionRequest = 0
            AndroidDesktop.result(session, resultCode, data)
            return
        }
        if (requestCode == 83 && resultCode == RESULT_OK) {
            // Only the root activity can remove the whole task. Do not
            // resume the connection while closing the settings screen.
            Link.finishTask(taskId, explicit = true)
            finishAndRemoveTask()
            return
        }
        if (requestCode == 82) {
            val original = picking
            picking = null
            // A cancelled chooser also returns to the same draft.
            returnedPicker = original
            if (resultCode != RESULT_OK) return
            val uri = data?.data
            if (original != null && uri != null && uri.scheme == "content") {
                picked = PickedFile(original, uri)
            } else Toast.makeText(this, "无法确认原输入框或所选文件，请重新选择", Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode == 81 && resultCode == RESULT_OK) {
            scanned = PairCode.parse(data?.getStringExtra("qr").orEmpty())
            if (scanned == null) Toast.makeText(this, "请扫描 InputLink 接收端的配对码", Toast.LENGTH_LONG).show()
        }
    }

    private val repaint = Runnable { if (active) render() }
    fun refresh() {
        root.removeCallbacks(repaint)
        root.post(repaint)
    }

    fun moved() { panel?.moved() }
    internal fun cursorMoved() { panel?.updateMouseMap() }

    private fun render() {
        if (mouseLandscape && (!phoneSender || Link.mouseTicket.isEmpty() || selected))
            setMouseLandscape(false)
        if (mouseLandscape && Link.mousePosition == null) {
            root.removeCallbacks(checkMouseDisplay)
            root.postDelayed(checkMouseDisplay, 500)
        }
        applyInputOrientation(mouseLandscape)
        val pairing = Link.pairing
        if (pairing !== confirming) {
            prompt?.dismiss()
            prompt = null
            confirming = pairing
        }
        if (pairing != null && prompt == null) {
            fun answer(yes: Boolean) {
                if (Link.pairing === pairing) Link.confirm(yes)
            }
            val body = column().apply {
                pad(24, 12)
                add(label("在两台设备上核对以下数字。只有两边相同时才确认配对。", 15, dim))
                add(label(pairing.second, 34, blueInk, true).apply {
                    gravity = Gravity.CENTER
                    letterSpacing = .12f
                }, 18)
            }
            prompt = AlertDialog.Builder(this).setTitle("与 " + pairing.first.name + " 配对")
                .setView(body).setPositiveButton("数字一致，配对") { _, _ -> answer(true) }
                .setNegativeButton("取消") { _, _ -> answer(false) }
                .setOnCancelListener { answer(false) }.show()
        }
        val remoteMode = Link.role == "send" && Link.connectedName != null
        if (remoteMode && Options.keepAwake)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (remoteMode && (Link.remote?.secret == true || mouseLandscape && DesktopStream.allowed))
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val state = if (remoteMode) "remote/" + Link.connectedName + selected else
            listOf(Link.role, Link.status, Link.connectedName, Link.visible, Link.devices, Link.last, Updates.hint,
                Link.peerPaused, selected, enabled, Link.mouseServiceEnabled, code,
                AndroidDesktop.supported, AndroidDesktop.pending, AndroidDesktop.allowed).toString()
        if (state != lastScreen) {
            lastScreen = state
            panel?.dispose()
            panel = null
            peerLabel = null
            connectionBar = null
            root.removeAllViews()
            fileMessage = null
            if (remoteMode) showRemote() else showSetup()
        }
        val next = if (selected) null else Link.remote
        peerLabel?.text = Link.fileStatus.ifEmpty { Link.connectedName.orEmpty() }
        fileMessage?.apply {
            val tip = Link.fileMessage
            visibility = if (!mouseLandscape && tip.isNotEmpty()) View.VISIBLE else View.GONE
            text = tip
        }
        menuLabel?.apply {
            text = if (Updates.hasUpdate) "新版本" else "设置"
            setTextColor(if (Updates.hasUpdate) jade else blueInk)
        }
        panel?.bind(next, Link.mirror)
        boundTicket = next?.id
    }

    private fun settings() {
        startActivityForResult(Intent(this, SettingsActivity::class.java)
            .putExtra(SettingsActivity.EXTRA_PLATFORM, Link.keyPlatform)
            .putExtra(SettingsActivity.EXTRA_UPDATES, Updates.hasUpdate), 83)
    }

    private fun TextView.compactAction() {
        // Keep the full 48 dp row tappable, with a smaller coloured surface inside.
        background = InsetDrawable(background, 0, dp(5), 0, dp(5))
        pad(10, 0)
        minimumWidth = dp(48)
        maxLines = 1
    }

    private fun LinearLayout.addSettings(compact: Boolean = false) {
        val action = button("设置", false, action = ::settings).apply {
            contentDescription = "设置与版本更新"
            if (compact) compactAction() else pad(12, 8)
        }
        menuLabel = action
        addView(action, LinearLayout.LayoutParams(FIT, FIT).apply { marginStart = dp(8) })
    }

    private fun LinearLayout.fileNotice() {
        fileMessage = label("", 13, navy).apply {
            setBackgroundColor(0xfffff1d9.toInt())
            pad(16, 8)
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, android.R.drawable.ic_menu_close_clear_cancel, 0)
            compoundDrawablePadding = dp(6)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setOnClickListener { Link.dismissFileMessage() }
        }.also { addView(it, FILL, FIT) }
    }

    private fun showRemote() {
        val peer = row().apply {
            addView(label("●", 13, jade))
            addView(label("", 16, navy, true).apply {
                setPaddingRelative(dp(7), 0, 0, 0)
                peerLabel = this
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setAutoSizeTextTypeUniformWithConfiguration(12, 16, 1, TypedValue.COMPLEX_UNIT_SP)
            }, LinearLayout.LayoutParams(0, FIT, 1f))
        }
        val bar = row().apply {
            connectionBar = this
            visibility = if (mouseLandscape) View.GONE else View.VISIBLE
            setBackgroundColor(WHITE)
            addView(peer, LinearLayout.LayoutParams(0, FIT, 1f))
            addSettings(compact = true)
            addView(button("断开", false, danger, 0xfffceceb.toInt(), Link::disconnect).apply { compactAction() },
                LinearLayout.LayoutParams(FIT, FIT).apply { marginStart = dp(8) })
        }
        root.fileNotice()
        if (selected) root.add(button("请切回手机常用输入法") { imm.showInputMethodPicker() }, 12)
        val remote = RemotePanel(this) { edit -> Link.send(boundTicket, edit) }
        panel = remote
        // Measure the window left by the actual IME and system insets. Keep the
        // editor attached so changing keyboard height cannot restart composition.
        val workspace = object : LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = MeasureSpec.getSize(heightMeasureSpec)
                val rail = height < dp(210) && MeasureSpec.getSize(widthMeasureSpec) >= dp(460)
                orientation = if (rail) HORIZONTAL else VERTICAL
                bar.orientation = if (rail) VERTICAL else HORIZONTAL
                bar.pad(if (rail) 5 else 12, 0)
                bar.layoutParams.apply {
                    width = if (rail) dp(96) else FILL
                    this.height = if (rail) FILL else dp(48)
                }
                peer.layoutParams.apply {
                    width = if (rail) FILL else 0
                    this.height = if (rail) 0 else FILL
                }
                remote.layoutParams.apply {
                    width = if (rail) 0 else FILL
                    this.height = if (rail) FILL else 0
                }
                for (i in 1 until bar.childCount) {
                    val lp = bar.getChildAt(i).layoutParams as LinearLayout.LayoutParams
                    lp.marginStart = if (rail) 0 else dp(8)
                    lp.width = if (rail) FILL else FIT
                    lp.height = if (rail) minOf(dp(48), height * 3 / 8) else FIT
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        workspace.addView(bar, FILL, dp(48))
        workspace.addView(remote, LinearLayout.LayoutParams(FILL, 0, 1f))
        root.addView(workspace, LinearLayout.LayoutParams(FILL, 0, 1f))
    }

    private fun showSetup() {
        val wide = resources.configuration.screenWidthDp >= 760 && Link.role.isNotEmpty()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        root.addView(scroll, FILL, FILL)
        val center = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        scroll.addView(center, FILL, FIT)
        val content = column().apply { pad(20, 20) }
        val width = if (wide) 940 else 540
        center.addView(content, minOf(dp(width), resources.displayMetrics.widthPixels), FIT)
        val header = row()
        header.addView(ImageView(this).apply {
            background = block(blueInk, 12)
            setImageResource(R.drawable.ic_inputlink)
            setPadding(0, 0, 0, 0)
        }, dp(40), dp(40))
        header.addView(label("  InputLink", 22, navy, true), LinearLayout.LayoutParams(0, FIT, 1f))
        if (Link.role.isNotEmpty()) header.addView(button("切换角色", false) { Link.choose("") }.apply {
            pad(10, 8)
        })
        header.addSettings()
        content.add(header)
        if (Link.role == "send") content.fileNotice()
        if (Updates.hasUpdate) content.add(button(Updates.hint, false, jade, mint, ::settings), 14)
        if (Link.role.isEmpty()) {
            content.add(LinkDrawing(this), 24, 172)
            content.add(label("这台设备用来做什么？", 23, navy, true), 24)
            content.add(label("两台设备连接同一局域网，分别选择一个角色。", 14, dim), 9)
            content.add(roleCard(true), 24)
            content.add(roleCard(false), 12)
            content.add(label("设备直接连接，输入内容加密传输", 13, dim).apply {
                gravity = Gravity.CENTER
            }, 28)
            return
        }
        val area = if (wide) row().apply { gravity = Gravity.TOP } else column()
        content.add(area, if (wide) 36 else 20)
        val left = column()
        val right = column()
        if (wide) {
            area.addView(left, LinearLayout.LayoutParams(0, FIT, 1f))
            area.addView(right, LinearLayout.LayoutParams(0, FIT, 1f).apply { marginStart = dp(28) })
        } else {
            area.add(left)
            area.add(right, 16)
        }
        left.add(label(if (Link.isReceiver) "接收端" else "输入端", 27, navy, true))
        left.add(label(Link.name, 14, dim), 4)
        val connected = Link.connectedName
        val box = card()
        box.add(badge(if (connected == null) Link.status else "●  已连接 " + connected), width = FIT)
        if (connected != null) {
            box.add(label(if (selected) "在任意应用中点选输入框，即可用另一台设备打字。"
                else "选择 InputLink 输入法后，在目标应用中点选输入框。", 15, dim), 14)
            box.add(button("断开", false, danger, 0xfffceceb.toInt(), Link::disconnect), 14)
        } else if (Link.paused) {
            box.add(label("自动连接已暂停。重新连接后即可继续使用。", 14, dim), 12)
            box.add(button("重新连接", action = Link::resume), 14)
        } else {
            box.add(label(if (Link.isReceiver) "在另一台设备上选择「输入端」，再点选本机名称。"
                else "请在另一台设备选择「接收端」，然后从附近设备中点选它。", 15, dim), 12)
        }
        left.add(box, 16)
        if (Link.isReceiver) {
            val setup = card()
            setup.add(label("接收键盘", 17, navy, true))
            setup.add(label(when {
                selected -> "已选中 InputLink 远程输入"
                enabled -> "已启用，请将当前键盘切换为 InputLink。"
                else -> "先在系统设置里启用「InputLink 远程输入」，再将它设为当前键盘。"
            }, 14, if (selected) jade else dim), 8)
            if (!enabled) setup.add(button("启用输入法") {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }, 14)
            else setup.add(button(if (selected) "更换键盘" else "选择输入法", !selected) {
                imm.showInputMethodPicker()
            }, 14)
            setup.add(label(if (Link.mouseServiceEnabled)
                "鼠标服务已开启。使用远程输入法时，已配对的手机可在其他应用里点按和滑动。" else
                "需要用手机控制指针时，请在「设置 → 鼠标」中开启安卓接收端服务。", 14, dim), 12)
            left.add(setup, 14)
            if (connected != null && (AndroidDesktop.supported || AndroidDesktop.allowed)) {
                val share = card()
                val ready = Link.mouseServiceEnabled && selected
                val allowed = AndroidDesktop.allowed
                share.add(label(if (allowed) "横屏实时桌面 · 已允许" else "横屏实时桌面", 17, navy, true))
                share.add(label(when {
                    allowed -> "请切到要操控的应用，再让手机进入横屏鼠标模式。回竖屏或输入文字时暂停画面，锁屏或断开后授权失效。"
                    AndroidDesktop.pending -> "正在等待系统授权…"
                    !ready -> "请先选择 InputLink 输入法并开启鼠标服务。"
                    else -> "仅本次连接有效。手机横屏操控时能看到整个屏幕和通知。请先隐藏敏感信息，授权时选择整个屏幕。"
                }, 14, dim), 8)
                if (allowed) share.add(button("停止共享", false, danger, 0xfffceceb.toInt(), AndroidDesktop::revoke), 14)
                else if (ready && !AndroidDesktop.pending)
                    share.add(button("允许共享", action = ::requestProjection), 14)
                right.add(share)
            }
            if (connected == null && !Link.paused) {
                val qr = card()
                qr.gravity = Gravity.CENTER_HORIZONTAL
                qr.add(label("扫码配对", 18, navy, true), width = FIT)
                val value = code
                if (value != null) {
                    if (qrValue != value) {
                        qrValue = value
                        qrBitmap = PairCode.render(value)
                    }
                    qr.add(ImageView(this).apply {
                        contentDescription = "InputLink 配对二维码"
                        setImageBitmap(qrBitmap)
                    }, 4, 216, 216)
                }
                qr.add(label(if (value == null) "正在获取局域网地址，请检查网络连接"
                    else "找不到本机时，用输入端扫描此码", 14, dim).apply {
                    gravity = Gravity.CENTER
                }, 8)
                right.add(qr)
            }
        } else {
            if (selected) left.add(button("切回常用输入法", false) { imm.showInputMethodPicker() }, 14)
            val nearby = card()
            nearby.add(label("附近的接收端", 17, navy, true))
            if (Link.visible.isEmpty()) nearby.add(label("暂未发现设备，请确认两台设备可以在同一网络中相互访问。", 14, dim), 14)
            for (peer in Link.visible) {
                val title = peer.name + if (peer.id in Link.devices) "  ·  已绑定" else ""
                nearby.add(button(title) { Link.connect(peer) }, 12)
            }
            nearby.add(button("扫码配对", false) {
                startActivityForResult(Intent(this, ScanActivity::class.java), 81)
            }, 14)
            right.add(nearby)
        }
        if (Link.devices.isNotEmpty()) {
            val saved = card()
            saved.add(label("已绑定设备", 17, navy, true))
            for (id in Link.devices) {
                val item = row()
                item.addView(label(Link.label(id), 15, navy), LinearLayout.LayoutParams(0, FIT, 1f))
                item.addView(button("解绑", false) {
                    AlertDialog.Builder(this).setTitle("解除与 " + Link.label(id) + " 的绑定？")
                        .setMessage("再次连接需要重新核对配对数字。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("解除绑定") { _, _ -> Link.forget(id) }.show()
                })
                saved.add(item, 12)
            }
            right.add(saved, if (right.childCount > 0) 14 else 0)
        }
    }

    private fun roleCard(send: Boolean) = row().apply {
        pad(16, 20)
        background = RippleDrawable(ColorStateList.valueOf(tint), block(WHITE, 20, border), null)
        addView(DeviceIcon(this@MainActivity, send), dp(52), dp(52))
        val text = column()
        text.add(label(if (send) "输入端" else "接收端", 19, navy, true))
        text.add(label(if (send) "用本机键盘远程打字" else "在本机应用中接收文字", 14, dim), 4)
        addView(text, LinearLayout.LayoutParams(0, FIT, 1f).apply { marginStart = dp(14) })
        addView(label("›", 28, dim))
        setOnClickListener { Link.choose(if (send) "send" else "receive") }
    }

    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setLineSpacing(dp(2).toFloat(), 1f)
    }
    private fun badge(text: String) = label(text, 13, jade, true).apply {
        pad(12, 7)
        background = block(mint, 18)
    }

    private fun button(text: String, solid: Boolean = true, fg: Int = if (solid) WHITE else blueInk,
                       bg: Int = if (solid) blueInk else tint, action: () -> Unit) =
        label(text, 15, fg, true).apply {
            pad(16, 10)
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            background = RippleDrawable(ColorStateList.valueOf(0x2515283f), block(bg, 14), null)
            setOnClickListener { action() }
            isFocusable = true
        }
    private fun block(color: Int, radius: Int, outline: Int = color) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (outline != color) setStroke(dp(1), outline)
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun card() = column().apply { background = block(WHITE, 20, border); pad(18, 18) }
    private fun View.pad(x: Int, y: Int) = setPadding(dp(x), dp(y), dp(x), dp(y))
    private fun LinearLayout.add(view: View, top: Int = 0, height: Int = FIT, width: Int = FILL) {
        addView(view, LinearLayout.LayoutParams(if (width < 0) width else dp(width),
            if (height < 0) height else dp(height)).apply { topMargin = dp(top) })
    }
}
