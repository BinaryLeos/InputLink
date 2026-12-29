package io.inputlink.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.Executors

class InputLinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Options.init(this)
        Updates.init(this)
        Link.init(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Link.trimDetails(level)
    }
}

internal fun savedRole(role: String?) = role?.takeIf { it == "send" || it == "receive" }.orEmpty()

/** Main-thread owner of the activity, IME and the authenticated link. */
object Link : Lan.Listener {
    private lateinit var prefs: SharedPreferences
    private lateinit var lan: Lan
    internal val desktopNetwork get() = lan
    private lateinit var files: FileTransfer
    val fileBusy get() = files.busy || previews.verifying
    val fileStatus get() = if (previews.verifying) "正在核对新图片" else files.status
    val fileMessage get() = files.message
    fun dismissFileMessage() = files.dismiss()
    private val main = Handler(Looper.getMainLooper())
    private var foreground = WeakReference<MainActivity>(null)
    private var ui: MainActivity?
        get() = foreground.get()
        set(value) { foreground = WeakReference(value) }
    private var port: ReceiverPort? = null
    internal val imeWindowClass get() = port?.imeWindowClass
    private var running = false
    private var lease = ""
    private var local: Target? = null
    private var offered: Target? = null
    private var requestedMirror = false
    private var requestedRelay = false
    private var requestedKeys = false
    private var requestedSecretKeys = false
    private val shortcuts = ShortcutSession()
    private val mouse = MouseSession()
    private var mouseService: MouseReceiver? = null
    internal val mouseServiceEnabled get() = mouseService != null
    private val mouseInput = MouseInput()
    private var requestedMouse = false
    private var requestedMouseMap = false
    private var requestedWindows = false
    private var requestedIcons = false
    private var layoutService: WindowMapService? = null
    internal val layoutServiceEnabled get() = layoutService != null
    private var lastWindows: List<MouseWindow> = emptyList()
    private val expireMouse = Runnable { if (mouseInput.held) refreshMouse(interrupt = true) }
    internal val keyPlatform get() = if (isReceiver) "" else shortcuts.platform
    internal val keyTicket get() = if (isReceiver) "" else shortcuts.ticket
    internal val mouseTicket get() = if (role == "send" && ui != null && connected != null &&
        lease.isNotEmpty() && !paused && !peerPaused && remote == null && !fileBusy)
        mouse.available(keyPlatform) else ""
    internal val mousePosition get() = if (mouseTicket.isEmpty()) null else mouse.position
    internal val mouseWindows get() = if (mouseTicket.isEmpty()) emptyList() else mouse.windows
    private val sync = MirrorState()
    private val reread = Runnable { checkReceiver() }
    private var failedReads = 0
    val mirror: Mirror? get() = if (isReceiver) null else sync.value
    internal var liveCompositionEpoch: String? = null
        private set
    val mirroring: Boolean get() = isReceiver && requestedMirror && Options.mirror &&
        lease.isNotEmpty() && offered?.secret == false && connected != null && !paused
    val sharingText: Boolean get() = mirroring && sync.value != null
    val editing get() = remote != null || local != null || pairing != null || dialing != null
    val updatingBlocked get() = editing || files.active || SettingsActivity.editingToolbar ||
        keyTicket.isNotEmpty() || mouseTicket.isNotEmpty() || mouseInput.ticket.isNotEmpty()
    internal var mixed: MixedDraft? = null
        private set
    private var stripScope: String? = null
    private val previewWorker = Executors.newSingleThreadExecutor()
    private val archiveWorker = Executors.newSingleThreadExecutor()
    private var appTask: Int? = null
    private val previews = DraftPreviews(::previewTicket, { previewWorker.execute(it) }, { main.post(it) },
        ::decodePreview, ::changed, minOf(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8),
        minOf(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 6)) {
        it.allocationByteCount
    }
    internal val pictureActions = PictureActions(main, { previewWorker.execute(it) },
        ::previewTicket, previews::access, previews::remember, previews::forgetDetail, previews::reserve) { lan.send(it) }
    private var pickerReturn: PickerReturn? = null
    private val pickerExpiry = Runnable { endPicker() }
    private val fieldExpiry = Runnable { previews.originals.bind(null, null) }
    private val verifyExpiry = Runnable { if (previews.cancelVerification()) changed() }

    private fun uploaded(id: String, bitmap: Bitmap?, digest: String, echo: Any?, diskId: String?) {
        main.removeCallbacks(verifyExpiry)
        val ticket = previewTicket()
        val archive = previews.archive
        val placed = if (diskId != null && bitmap != null && ticket?.pinnedScope != null && archive != null) {
            archive.sent(ticket.peer, diskId, digest, id, bitmap)
            !archive.blocked(ticket.peer, diskId)
        } else false
        previews.uploaded(id, bitmap, digest, echo, placed)
        if (previews.verifying) main.postDelayed(verifyExpiry, 8_000L)
    }

    private fun endPicker(confirmed: Boolean = false) {
        if (pickerReturn == null) return
        main.removeCallbacks(pickerExpiry)
        pickerReturn = null
        if (!confirmed) previews.clearDetails()
    }

    @Suppress("DEPRECATION") // Older devices can also report running low/critical memory.
    internal fun trimDetails(level: Int) {
        // UI_HIDDEN is sent for the system picker as well as Home. Normal
        // backgrounding already revoked all details synchronously in leave().
        if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            previews.trimBitmaps()
        } else {
            val verifying = previews.verifying
            endPicker()
            previews.clearDetails()
            if (verifying) changed()
        }
    }
    internal fun cachedPicture(position: Int?, index: Int) = previews.encoded(position, index)
    internal fun restorePicture(index: Int, access: ImageAccess, done: (Bitmap?) -> Unit) =
        previews.restore(index, access, done)
    internal fun canRestorePicture(index: Int): Boolean {
        val ticket = previewTicket() ?: return false
        val access = previews.access(null, index) ?: return false
        return cachedPicture(null, index) != null || detailPicture(null, index) != null ||
            ticket.pinnedScope != null && previews.archive?.available(ticket.peer, access) == true
    }
    internal fun hasPinnedImage(index: Int) = previews.access(null, index) != null
    internal fun pictureAccess(position: Int?, index: Int) = previews.access(position, index) ?: ImageAccess()
    internal fun detailPicture(position: Int?, index: Int): Bitmap? =
        localPicture(position, index) ?: previews.detail(position, index)
    private fun localPicture(position: Int?, index: Int): Bitmap? =
        previews.original(position, index, position?.let { mixed?.objects?.get(it) })
    internal fun thumbnail(position: Int): Bitmap? = localPicture(position, -1) ?: previews.inline(position)
    internal val pinnedImages: List<Bitmap> get() = previews.pinned
    internal val pinnedPage get() = previews.pinnedPage

    internal fun requestPage(slot: StripSlot): Boolean {
        val t = previewTicket() ?: return false
        if (t.pinnedScope == null || mixed != null || files.active) return false
        val page = pinnedPage ?: return false
        if (!page.canRequest(slot) || page.indices.indices.any {
                previews.access(null, it)?.strip != page.slot(it)
            }) return false
        return lan.send(frame("pinnedPage").put("lease", t.lease).put("id", t.id)
            .put("epoch", t.epoch).put("revision", t.revision).put("pinnedScope", t.pinnedScope)
            .put("stripId", slot.id).put("index", slot.index).put("request", token()))
    }
    private var sequence = 0L
    private var connected: Peer? = null
    private var dialing: Peer? = null
    private val retry = Runnable { autoConnect() }
    val name = LanWire.name(Build.MODEL)
    var role = ""
        private set
    val isReceiver get() = role == "receive"
    val paused get() = prefs.getBoolean("paused.$role", false)
    val connectedName get() = connected?.name
    val last get() = prefs.getString("last.$role", "").orEmpty()
    val devices get() = prefs.getStringSet("devices", emptySet()).orEmpty()
    fun label(id: String) = prefs.getString("name.$id", null) ?: "已绑定设备"
    val id get() = lan.selfId
    val number get() = lan.port
    var peerPaused = false
        private set
    var pairing: Pair<Peer, String>? = null
        private set
    var visible = emptyList<Peer>()
        private set
    var remote: Target? = null
        private set
    private var notice = ""
    val status get() = when {
        paused -> "已手动断开"
        pairing != null -> "请核对配对数字"
        connected != null -> "已连接"
        dialing != null -> "正在连接 " + dialing!!.name
        notice.isNotBlank() -> notice
        peerPaused -> "等待对端重新连接"
        isReceiver -> "等待输入端连接"
        else -> "正在查找接收端"
    }

    fun init(context: Application) {
        previews.archive = PictureArchive(
            open = { PictureStore(File(context.noBackupFilesDir, "hd-pictures")) },
            io = { archiveWorker.execute(it) },
            post = { main.post(it) },
            encode = { image ->
                ByteArrayOutputStream().use { output ->
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            },
            decode = { decodeStoredDetail(it.bytes, it.original) }
        )
        prefs = context.getSharedPreferences("inputlink", Context.MODE_PRIVATE)
        role = savedRole(prefs.getString("role", ""))
        lan = Lan(context, this)
        AndroidDesktop.init(context) { ui?.refresh() }
        files = FileTransfer(context, lan::send, ::changed, ::uploaded) { file, name, mime, relay ->
            val result = port?.insertFile(file, name, mime, relay) ?: FileResult.REFUSED
            if (result == FileResult.INSERTED) receiverChanged()
            result
        }
    }

    private fun changed() {
        port?.refreshBar()
        ui?.refresh()
    }

    internal fun requestFile(ticket: String?, image: Boolean): PickRequest? {
        val current = remote ?: return null
        val peer = connected ?: return null
        if (ticket != current.id || fileBusy || ui == null || !current.canPick(image))
            return null
        files.dismiss()
        return PickRequest(peer.id, current.fileKey, image)
    }

    internal fun enter(activity: MainActivity, scanned: Peer? = null, picked: PickedFile? = null,
                       returnedPicker: PickRequest? = null) {
        // An IME may keep the process alive after the foreground task was
        // removed. A genuinely new task must not inherit that run's cache.
        if (appTask != null && appTask != activity.taskId) clearPictures()
        appTask = activity.taskId
        ui = activity
        if (role.isEmpty()) role = savedRole(prefs.getString("role", ""))
        start()
        if (role == "send") {
            if (connected != null) subscribe(returnedPicker)
            else if (scanned != null) connect(scanned)
            else autoConnect()
        }
        if (picked != null) files.selected(picked, connected?.id ?: dialing?.id)
        changed()
    }

    private fun clearPictures() {
        pictureActions.cancel()
        previews.clear()
        previews.archive?.clear()
    }

    internal fun finishTask(task: Int, explicit: Boolean = false) {
        if (task != appTask) return
        appTask = null
        if (explicit) stop()
        clearPictures()
    }

    internal fun leave(activity: MainActivity, picking: PickRequest?) {
        if (ui !== activity) return
        DesktopStream.reset()
        endPicker()
        val ticket = previewTicket()
        val keepPhotos = picking?.matches(connected?.id, remote) == true && ticket != null
        val idle = frame("idle")
        if (keepPhotos) main.postDelayed(fieldExpiry, PickerReturn.LIMIT_MS)
        if (keepPhotos && ticket.pinnedScope != null && remote?.desktopDraft == true) {
            val now = SystemClock.elapsedRealtime()
            if (previews.parkPicker(ticket)) {
                val pending = PickerReturn(picking, now)
                pickerReturn = pending
                main.postDelayed(pickerExpiry, PickerReturn.LIMIT_MS)
                idle.put("picker", pending.nonce).put("lease", lease).put("fileKey", picking.field)
            }
        }
        ui = null
        if (pairing != null) confirm(false)
        if (!isReceiver) files.cancel("已离开遥控页，传输已取消", notifyPeer = false)
        if (!isReceiver && connected != null) {
            lease = ""
            shortcuts.clear()
            mouse.clear()
            remote = null
            clearMirror(keepPhotos, focusChange = pickerReturn != null)
            lan.send(idle)
        }
        if (!isReceiver && connected == null) stop()
    }

    fun attach(receiver: ReceiverPort) {
        port = receiver
        if (isReceiver) start()
        changed()
        refreshMouse()
    }

    fun detach(receiver: ReceiverPort) {
        if (port !== receiver) return
        port = null
        target(null)
        refreshMouse()
    }

    fun choose(next: String) {
        if (next == role) return
        stop()
        files.dismiss()
        role = savedRole(next)
        // Opening the role picker is not a change of role.
        if (role.isNotEmpty()) prefs.edit().putString("role", role).apply()
        peerPaused = false
        notice = ""
        start()
        changed()
    }

    private fun start() {
        if (running || role.isEmpty() || (paused && isReceiver)) return
        running = true
        lan.start(isReceiver, name)
    }

    private fun stop() {
        main.removeCallbacks(retry)
        running = false
        lan.stop()
        visible = emptyList()
        reset()
    }

    private fun reset(waitForPickerTarget: Boolean = false) {
        AndroidDesktop.disconnect()
        DesktopStream.reset()
        requestedMouse = false
        requestedMouseMap = false
        requestedWindows = false
        requestedIcons = false
        stopMouse()
        if (!waitForPickerTarget) files.disconnected()
        clearMirror()
        requestedMirror = false
        requestedRelay = false
        requestedKeys = false
        requestedSecretKeys = false
        shortcuts.clear()
        mouse.clear()
        lease = ""
        offered = null
        remote = null
        connected = null
        dialing = null
        pairing = null
        port?.connectionReset()
    }

    private fun saved(): Peer? {
        if (last.isEmpty()) return null
        visible.firstOrNull { it.id == last }?.let { return it }
        val host = prefs.getString("host.$last", null) ?: return null
        return Peer(last, label(last), host, prefs.getInt("port.$last", 0))
    }

    private fun autoConnect() {
        if (!Options.reconnect || role != "send" || !running || ui == null || connected != null ||
            dialing != null || paused || last.isEmpty() || !lan.isTrusted(last)) return
        saved()?.let { dial(it) }
    }

    fun resume() {
        prefs.edit().putBoolean("paused.$role", false).apply()
        peerPaused = false
        notice = ""
        start()
        if (!isReceiver) saved()?.let { dial(it) }
        changed()
    }

    fun connect(peer: Peer) {
        if (role != "send" || ui == null || connected != null) return
        prefs.edit().putBoolean("paused.$role", false).apply()
        peerPaused = false
        start()
        dial(peer)
    }

    private fun dial(peer: Peer) {
        main.removeCallbacks(retry)
        dialing = peer
        notice = ""
        lan.connect(peer)
        changed()
    }

    fun disconnect() {
        prefs.edit().putBoolean("paused.$role", true).apply()
        peerPaused = false
        if (connected != null) lan.send(frame("pause"))
        lan.disconnect()
        stop()
        files.dismiss()
        start()
        changed()
    }

    fun forget(id: String) {
        previews.archive?.forget(id)
        val editor = prefs.edit().putStringSet("devices", devices - id)
            .remove("name.$id").remove("host.$id").remove("port.$id")
        for (r in listOf("send", "receive")) {
            if (prefs.getString("last.$r", "") == id)
                editor.remove("last.$r").remove("paused.$r")
        }
        editor.apply()
        lan.forget(id)
        peerPaused = false
        notice = ""
        start()
        changed()
    }

    override fun onDevices(devices: List<Peer>) {
        visible = devices
        autoConnect()
        ui?.refresh()
    }

    override fun onPair(peer: Peer, code: String) {
        if (ui == null || paused) {
            lan.confirm(false)
            return
        }
        pairing = peer to code
        changed()
    }

    fun confirm(yes: Boolean) {
        pairing = null
        notice = if (yes) "等待对端确认" else ""
        if (!yes) main.removeCallbacks(retry)
        lan.confirm(yes)
        changed()
    }

    override fun onConnected(peer: Peer) {
        if (paused) {
            lan.disconnect()
            return
        }
        main.removeCallbacks(retry)
        connected = peer
        dialing = null
        pairing = null
        peerPaused = false
        notice = ""
        prefs.edit().putString("last.$role", peer.id).putString("name." + peer.id, peer.name)
            .putStringSet("devices", devices + peer.id).apply {
                if (!isReceiver) putString("host." + peer.id, peer.host).putInt("port." + peer.id, peer.port)
            }.apply()
        if (!isReceiver && ui != null) subscribe()
        changed()
    }

    override fun onDisconnected(reason: String) {
        val dropped = connected != null
        val refused = pairing != null || reason == "已取消配对"
        // A stale connection may close just after returning from the system picker.
        // Before the first target reply no file has been opened or sent yet.
        val verifyPicker = files.awaitingTarget && dropped && ui != null && !refused &&
            !isReceiver && Options.reconnect && !paused && !peerPaused
        reset(verifyPicker)
        notice = when {
            paused || peerPaused -> ""
            dropped -> "连接中断，已暂停输入"
            else -> reason
        }
        changed()
        main.removeCallbacks(retry)
        if (!isReceiver && ui != null && !paused && !refused)
            main.postDelayed(retry, if (verifyPicker) 250 else 4200)
    }

    override fun onError(reason: String) {
        notice = reason
        changed()
    }

    private fun frame(type: String) = JSONObject().put("type", type)
    private fun token() = UUID.randomUUID().toString()

    private fun subscribe(result: PickRequest? = null) {
        DesktopStream.reset()
        val handoff = pickerReturn?.takeIf {
            Options.mirror && remote == null && it.returning(result, connected?.id, SystemClock.elapsedRealtime())
        }
        clearMirror(keepPhotos = Options.mirror && remote == null, focusChange = handoff != null)
        lease = token()
        shortcuts.clear()
        mouse.clear()
        remote = null
        val ready = frame("ready").put("lease", lease).put("mirror", Options.mirror).put("relay", true)
            .put("desktopDraft", true).put("mixed", true).put("shortcuts", true)
            .put("secretKeys", true).put("mouse", true).put("mouseMap", true).put("mouseWindows", true)
            .put("mouseIcons", true).put("desktopVideo", true).put("androidDesktop", true)
            .put("desktopResync", true)
        if (Options.mirror) ready.put("draftImages", true).put("imageActions", true).put("pinnedImages", true)
            .put("pinnedCache", true).put("sourceCache", true).put("sourceIdentity", true)
            .put("diskCache", true).put("pinnedStrip", true)
        if (handoff != null) ready.put("picker", handoff.nonce)
        lan.send(ready)
    }

    fun preferenceChanged() {
        if (isReceiver && lease.isNotEmpty()) {
            port?.connectionReset()
            publish()
        }
        changed()
    }

    fun target(next: Target?) {
        if (local == next) return
        if (next != null) AndroidDesktop.cancelStream()
        val same = next != null && next.id == local?.id
        local = next
        if (isReceiver && lease.isNotEmpty()) publish(same)
    }

    // The wire ticket changes on resume, reconnect and every actual field change.
    private fun publish(same: Boolean = false) {
        val ticket = if (same) offered?.id ?: token() else token()
        if (!same) sequence = 0
        val msg = frame("target").put("lease", lease)
        offered = local?.let { it.copy(id = ticket, relay = requestedRelay && it.canRelay,
            secretKeys = requestedSecretKeys && it.acceptsSecretKeys) }
        files.target(offered, connected?.id)
        if (!same) clearMirror()
        if (mirroring) {
            val current = port?.readMirror()
            if (current != sync.value) sync.reset(current, token())
            includeMirror(msg)
        }
        offered?.let {
            msg.put("id", it.id).put("kind", it.kind).put("action", it.action)
                .put("multiline", it.multiline).put("preview", it.preview && !it.secret)
            if (it.acceptsSecretKeys) msg.put("secretKeys", true)
            if (it.canPick(true) || it.canPick(false)) {
                msg.put("fileKey", it.fileKey)
                if (it.canRelay) msg.put("relay", true)
                if (it.contentTypes == null) msg.put("tryFiles", true)
                else msg.put("accept", JSONArray(it.contentTypes))
            }
        }
        if (lan.send(msg)) {
            renewKeys()
            refreshMouse()
        }
    }

    internal fun attachMouse(service: MouseReceiver) {
        stopMouse()
        mouseService = service
        refreshMouse()
        ui?.refresh()
    }

    internal fun detachMouse(service: MouseReceiver) {
        if (mouseService !== service) return
        stopMouse()
        mouseService = null
        if (requestedMouse && lease.isNotEmpty()) announceMouse()
        ui?.refresh()
    }

    private fun announceMouse() {
        lastWindows = emptyList()
        if (!lan.send(frame("mouseTarget").put("lease", lease).put("platform", "android")
                .put("id", mouseInput.ticket))) return
        reportPosition()
        layoutService?.watch(requestedWindows && mouseInput.ticket.isNotEmpty(), requestedIcons)
    }

    internal fun attachLayout(service: WindowMapService) {
        layoutService = service
        service.watch(requestedWindows && mouseInput.ticket.isNotEmpty(), requestedIcons)
    }

    internal fun detachLayout(service: WindowMapService) {
        if (layoutService !== service) return
        layoutService = null
        reportWindows()
    }

    internal fun reportWindows() {
        if (!requestedWindows || !isReceiver || lease.isEmpty() || mouseInput.ticket.isEmpty()) return
        val id = mouseInput.ticket
        // Validate the same grant used for input before sampling any window geometry.
        refreshMouse()
        if (id != mouseInput.ticket) return
        val screen = mouseService?.position ?: return
        val boxes = layoutService?.snapshot(screen).orEmpty()
        if (boxes == lastWindows) return
        val entries = JSONArray()
        for (box in boxes) entries.put(box.json())
        val message = frame("mouseWindows").put("lease", lease).put("id", id)
            .put("width", screen.width).put("height", screen.height).put("windows", entries)
        val fresh = boxes.newIcons(lastWindows)
        if (fresh.isNotEmpty()) message.put("icons", JSONArray(fresh))
        if (lan.send(message)) lastWindows = boxes
    }

    private fun reportPosition() {
        if (!requestedMouseMap || mouseInput.ticket.isEmpty()) return
        val point = mouseService?.position ?: return
        if (point.valid) lan.send(frame("mousePosition").put("lease", lease).put("id", mouseInput.ticket)
            .put("width", point.width).put("height", point.height).put("x", point.x).put("y", point.y))
    }

    private fun stopMouse() {
        AndroidDesktop.cancelStream()
        layoutService?.watch(false)
        lastWindows = emptyList()
        main.removeCallbacks(expireMouse)
        mouseInput.reset()
        mouseService?.deactivate()
    }

    internal fun refreshMouse(interrupt: Boolean = false) {
        if (!requestedMouse || !isReceiver || lease.isEmpty()) return
        val previous = mouseInput.ticket
        val service = mouseService
        val receiver = port
        if (local == null && offered == null && receiver != null && connected != null &&
            !paused && !peerPaused && !fileBusy && service?.activate(receiver.imeWindowVisible) == true) {
            if (interrupt || previous.isEmpty()) {
                AndroidDesktop.cancelStream()
                main.removeCallbacks(expireMouse)
                service.cancel()
                mouseInput.reset(token())
            }
        } else stopMouse()
        if (previous != mouseInput.ticket) announceMouse()
    }

    internal fun desktopPosition(subscription: String, ticket: String): MousePosition? {
        if (!isReceiver || !requestedMouseMap || lease.isEmpty() || subscription != lease ||
            ticket.isEmpty() || ticket != mouseInput.ticket) return null
        refreshMouse()
        return mouseService?.position?.takeIf { ticket == mouseInput.ticket && it.valid }
    }

    private fun receiveMouse(message: JSONObject, receivedAt: Long) {
        if (!requestedMouse || lease.isEmpty() || message.opt("lease") != lease ||
            mouseInput.ticket.isEmpty() || message.opt("id") != mouseInput.ticket) return
        if (SystemClock.elapsedRealtime() - receivedAt !in 0L..500L) return refreshMouse(interrupt = true)
        refreshMouse()
        val kind = message.opt("kind") as? String ?: ""
        val x = message.opt("x") as? Int ?: Int.MIN_VALUE
        val y = message.opt("y") as? Int ?: Int.MIN_VALUE
        val before = if (requestedMouseMap && (kind == "position" || kind == "move"))
            mouseService?.position else null
        if (!mouseInput.accept(message.opt("id") as? String, message.opt("seq") as? Int,
                if (message.length() == 7) kind else "", x, y, before)) return
        if (!mouseInput.held || kind == "hold" || kind.endsWith("Down")) {
            main.removeCallbacks(expireMouse)
            if (mouseInput.held) main.postDelayed(expireMouse, 1600)
        }
        mouseService?.applyMouse(kind, x, y)
        if (before != null && before != mouseService?.position) reportPosition()
    }

    internal fun renewKeys() {
        if (!isReceiver || !requestedKeys || lease.isEmpty()) return
        val id = if (offered?.secret == false && !local?.fileKey.isNullOrEmpty()) token() else ""
        shortcuts.bind("android", id)
        lan.send(frame("keyTarget").put("lease", lease).put("platform", "android").put("id", id))
    }

    private fun clearMirror(keepPhotos: Boolean = false, focusChange: Boolean = false) {
        liveCompositionEpoch = null
        main.removeCallbacks(reread)
        main.removeCallbacks(verifyExpiry)
        failedReads = 0
        mixed = null
        stripScope = null
        if (focusChange && Options.mirror) previews.detach() else {
            endPicker()
            previews.clear(keepField = keepPhotos)
        }
        pictureActions.cancel()
        if (!keepPhotos) {
            main.removeCallbacks(fieldExpiry)
            previews.originals.bind(null, null)
        }
        sync.reset()
    }

    private fun includeMirror(frame: JSONObject) {
        val value = sync.value ?: return
        frame.put("mirror", JSONObject().put("text", value.text).put("anchor", value.anchor)
            .put("head", value.head).put("epoch", sync.epoch).put("revision", sync.revision))
    }

    private fun receiveMirror(msg: JSONObject) {
        val m = msg.optJSONObject("mirror")
        val epoch = m?.optString("epoch").orEmpty()
        // A receiver may report no target, or an ordinary input that
        // doesn't expose a full mirror, between two visits to a composer.
        if (m == null && !msg.has("mirror") && remote?.secret != true) {
            clearMirror(focusChange = true)
            return
        }
        if (!Options.mirror || remote?.secret != false || m == null ||
            epoch.length !in 1..64 || m.opt("text") !is String) {
            clearMirror()
            return
        }
        val value = Mirror(m.getString("text"), m.optInt("anchor", -1), m.optInt("head", -1))
        if (!value.valid()) return clearMirror()
        val pictures = m.optBoolean("mixed") && remote?.kind == "text"
        if (pictures && !MixedDraft.supports(value.text)) return clearMirror()
        main.removeCallbacks(fieldExpiry)
        previews.originals.bind(connected?.id, remote?.takeIf { it.desktopDraft }?.fileKey)
        val next = if (!pictures) null else {
            val objects = m.optJSONArray("objects")
            val positions = buildList {
                if (objects != null && objects.length() <= MixedDraft.LIMIT) {
                    for (i in 0 until objects.length()) {
                        val item = objects.optJSONObject(i) ?: continue
                        add(item.optInt("pos", -1) to item.optString("transfer"))
                    }
                }
            }
            MixedDraft.read(epoch, value.text, positions)
        }
        val scope = pinnedScope(m.opt("pinnedScope"), pictures)
        if (remote?.kind != "text" || scope != stripScope ||
            scope == null && !previews.canKeep(sync.value, value, sync.epoch != epoch, mixed, next)) {
            previews.detach()
            pictureActions.cancel()
        }
        stripScope = scope
        mixed = next
        liveCompositionEpoch = epoch.takeIf {
            keyPlatform == "windows" && remote?.kind == "text" && !pictures &&
                m.opt("liveComposition") == true
        }
        next?.let { previews.originals.observeMixed(it.objects.values) }
        sync.reset(value, epoch, m.optLong("revision", 0L))
    }

    private fun previewTicket(): PreviewTicket? {
        val field = remote ?: return null
        if (role != "send" || ui == null || connected == null || paused || peerPaused ||
            !Options.mirror || field.kind != "text" || lease.isEmpty() || sync.value == null ||
            sync.epoch.isEmpty()) return null
        return PreviewTicket(lease, field.id, sync.epoch, sync.revision, stripScope, connected?.id ?: return null)
    }

    private fun receivePreviews(msg: JSONObject) {
        val ticket = previewTicket() ?: return
        if (!ticket.acceptsPreview(msg.opt("lease"), msg.opt("id"), msg.opt("epoch"), msg.opt("revision"),
                msg.opt("pinned"), msg.opt("pinnedScope"))) return
        val rows = msg.previewSources()
        val empty = if (rows?.isEmpty() == true && msg.opt("pinnedStrip") == true)
            StripPage.parse(msg.opt("stripId"), msg.opt("pinnedTotal"), emptyList()) else null
        previews.receive(ticket, sync.value?.text ?: return, mixed != null, rows,
            msg.opt("composerId"), msg.opt("pinnedPartial"), empty)
    }

    fun receiverChanged() {
        if (mirroring) {
            main.removeCallbacks(reread)
            main.postDelayed(reread, 18)
        }
    }

    private fun checkReceiver() {
        if (!mirroring) return
        val actual = port?.readMirror()
        if (actual == null && sync.value != null && ++failedReads < 3) {
            main.postDelayed(reread, 90)
            return
        }
        failedReads = 0
        if (actual != sync.value) correct(actual)
    }

    private fun correct(actual: Mirror?) {
        if (!mirroring) return
        val wasSharing = sharingText
        sync.reset(actual, token())
        val msg = frame("state").put("id", offered?.id).put("lease", lease)
        includeMirror(msg)
        lan.send(msg)
        if (wasSharing != sharingText) port?.refreshBar()
    }

    internal fun lineReady(target: Target, key: String) = remote == target &&
        target.usesShiftEnter(keyPlatform) && activeKey(key)

    fun patch(ticket: String, before: Mirror, patch: Patch, lineKey: String? = null,
              paste: Boolean = false): Boolean {
        if (ui == null || connected == null || !Options.mirror || remote?.secret != false ||
            remote?.id != ticket || sync.value != before) return false
        val after = before.after(patch) ?: return false
        if (patch.composingStart >= 0 && remote?.preview != true && liveCompositionEpoch != sync.epoch)
            return false
        if (mixed != null && !before.permitsMixed(patch)) return false
        if (lineKey != null && (!lineReady(remote ?: return false, lineKey) ||
                !before.isLineBreak(patch))) return false
        if (paste && (keyPlatform != "windows" || lineKey != null || patch.text.isEmpty() ||
                patch.text.singleBreak() || patch.composingStart != -1 || patch.composingEnd != -1)) return false
        val msg = frame("patch").put("id", ticket).put("seq", ++sequence)
            .put("epoch", sync.epoch).put("revision", sync.revision)
            .put("start", patch.start).put("end", patch.end).put("text", patch.text)
            .put("anchor", patch.anchor).put("head", patch.head)
            .put("cs", patch.composingStart).put("ce", patch.composingEnd)
        if (lineKey != null) msg.put("lineKey", lineKey)
        if (paste) msg.put("paste", true)
        if (!lan.send(msg)) return false
        mixed = mixed?.after(patch)
        mixed?.let { previews.originals.observeMixed(it.objects.values) }
        previews.after(patch)
        sync.advance(after)
        return true
    }

    private fun applyPatch(msg: JSONObject) {
        if (!mirroring || !sync.accepts(msg.optString("epoch"), msg.optLong("revision", -1))) return
        val before = sync.value ?: return
        val captured = offered
        val delta = Patch(msg.optInt("start", -1), msg.optInt("end", -1), msg.optString("text"),
            msg.optInt("anchor", -1), msg.optInt("head", -1), msg.optInt("cs", -1), msg.optInt("ce", -1))
        val expected = if (msg.opt("text") is String) before.after(delta) else null
        if (expected == null) return correct(port?.readMirror())
        port?.applyPatch(before, delta)
        if (!mirroring || offered != captured) return
        val actual = port?.readMirror()
        if (expected == actual) sync.advance(expected) else correct(actual)
    }

    fun send(ticket: String?, edit: Edit, lineKey: String? = null): Boolean {
        val t = remote ?: return false
        // A frame can arrive between the target notification and the UI's next
        // layout. A callback from the previous view must never inherit a new id.
        if (t.id != ticket || ui == null || connected == null || !t.permits(edit)) return false
        if (edit.secretControl && (role != "send" || lease.isEmpty() || paused || peerPaused || fileBusy)) return false
        if (lineKey != null && (mirror != null || !lineReady(t, lineKey) ||
                edit != Edit("commit", "\n"))) return false
        val frame = frame("edit").put("id", t.id).put("seq", ++sequence)
            .put("kind", edit.kind).put("text", edit.text)
            .put("count", edit.count).put("select", edit.select)
        if (lineKey != null) frame.put("lineKey", lineKey)
        return lan.send(frame)
    }

    fun moved() {
        val t = offered ?: return
        if (sharingText) return receiverChanged()
        lan.send(frame("moved").put("id", t.id))
    }

    private fun activeKey(ticket: String) = ticket.isNotEmpty() && ticket == keyTicket &&
        role == "send" && ui != null && connected != null && lease.isNotEmpty() &&
        !paused && !peerPaused && remote?.secret != true && !fileBusy

    internal fun requestDesktop(ticket: String, token: String, start: Boolean, low: Boolean): Boolean {
        if (lease.isEmpty() || role != "send") return false
        if (start && (ticket != mouseTicket || !desktopPlatform || mousePosition == null ||
                ui?.mouseLandscape != true || ui?.hasWindowFocus() != true)) return false
        return lan.send(frame("desktop").put("lease", lease).put("id", ticket).put("token", token)
            .put("start", start).put("low", low))
    }

    internal fun desktopChannel() = lan.desktopChannel()
    internal val desktopPlatform get() = keyPlatform == "windows" || keyPlatform == "android"

    internal fun desktopHint(text: String) {
        val activity = ui ?: return
        if (activity.mouseLandscape && activity.hasWindowFocus())
            android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_LONG).show()
    }

    internal fun sendMouse(ticket: String, kind: String, x: Int, y: Int): Boolean {
        if (ticket != mouseTicket || kind != "release" && ui?.hasWindowFocus() != true) return false
        if (kind == "position" && mouse.position?.contains(x, y) != true) return false
        val seq = mouse.next(ticket) ?: return false
        return lan.send(frame("mouse").put("lease", lease).put("id", ticket)
            .put("seq", seq).put("kind", kind).put("x", x).put("y", y))
    }

    internal fun shortcut(ticket: String, key: KeyChord): Boolean {
        if (!activeKey(ticket) || keyPlatform == "android" && remote == null) return false
        val seq = shortcuts.next(ticket, key) ?: return false
        val sent = lan.send(frame("shortcut").put("lease", lease).put("id", ticket)
            .put("seq", seq).put("key", key.key).put("mods", key.mods))
        if (sent && mirror == null && remote != null && (key.modifier == 0 || key.key == "Win")) ui?.moved()
        return sent
    }

    internal fun editorAction(ticket: String, action: String): Boolean {
        val t = remote ?: return false
        if (!activeKey(ticket) || keyPlatform != "android" ||
            t.action != action || action !in receiverActions.values) return false
        send(t.id, Edit("action", action))
        return true
    }

    private fun receiveShortcut(msg: JSONObject) {
        if (!requestedKeys || lease.isEmpty() || msg.opt("lease") != lease || paused || peerPaused ||
            offered?.secret != false) return
        val id = msg.opt("id") as? String ?: return
        val n = when (val value = msg.opt("seq")) {
            is Int -> value.toLong()
            is Long -> value
            else -> return
        }
        val key = msg.opt("key") as? String ?: return
        val mods = msg.opt("mods") as? Int ?: return
        if (!shortcuts.receive(id, n, KeyChord(key, mods)) || files.busy) return
        port?.applyShortcut(key, mods)
        receiverChanged()
    }

    override fun onData(message: JSONObject, receivedAt: Long) {
        if (connected == null) return
        val type = message.optString("type")
        val key = message.optString("id")
        if (type == "pause") {
            peerPaused = true
            AndroidDesktop.disconnect()
            lan.disconnect()
            return
        }
        if (type.startsWith("file")) {
            if (lease.isNotEmpty() && (isReceiver || ui != null))
                files.receive(message, if (isReceiver) offered else remote, isReceiver)
            return
        }
        if (isReceiver) when (type) {
            "ready", "idle" -> {
                stopMouse()
                requestedMouse = type == "ready" && message.opt("mouse") == true
                requestedMouseMap = requestedMouse && message.opt("mouseMap") == true
                requestedWindows = requestedMouseMap && message.opt("mouseWindows") == true
                requestedIcons = requestedWindows && message.opt("mouseIcons") == true
                files.cancel(notifyPeer = false)
                offered = null
                clearMirror()
                requestedMirror = type == "ready" && message.optBoolean("mirror")
                requestedRelay = type == "ready" && message.optBoolean("relay")
                requestedKeys = type == "ready" && message.opt("shortcuts") == true
                requestedSecretKeys = type == "ready" && message.opt("secretKeys") == true
                shortcuts.clear()
                port?.connectionReset()
                lease = if (type == "ready") message.optString("lease").take(64) else ""
                AndroidDesktop.subscribe(lease, requestedMouseMap && message.opt("desktopVideo") == true &&
                    message.opt("androidDesktop") == true, message.opt("desktopResync") == true)
                if (lease.isNotEmpty()) publish()
                port?.refreshBar()
            }
            "shortcut" -> receiveShortcut(message)
            "desktop" -> AndroidDesktop.receive(message, receivedAt)
            "mouse" -> receiveMouse(message, receivedAt)
            "edit", "patch" -> {
                val t = offered ?: return
                if (t.id != key || lease.isEmpty() || message.optLong("seq") != sequence + 1) return
                sequence++
                if (type == "patch") return applyPatch(message)
                val edit = Edit(message.optString("kind"), message.optString("text"),
                    message.optInt("count", 1), message.optBoolean("select"))
                // Spend the sequence even when the control was delayed or malformed.
                if (edit.secretControl && (paused || peerPaused || fileBusy ||
                        !validSecretFrame(message, SystemClock.elapsedRealtime() - receivedAt))) return
                if (t.permits(edit)) {
                    port?.applyEdit(edit)
                    receiverChanged()
                }
            }
        } else if (ui != null && lease.isNotEmpty()) when (type) {
            "pasteUnconfirmed" -> {
                val activity = ui ?: return
                val field = remote ?: return
                val seq = when (val value = message.opt("seq")) {
                    is Int -> value.toLong()
                    is Long -> value
                    else -> return
                }
                if (message.length() != 4 || message.opt("lease") != lease || message.opt("id") != field.id ||
                    seq <= 0 || seq != sequence || keyPlatform != "windows" || field.secret ||
                    paused || peerPaused || !activity.hasWindowFocus()) return
                android.widget.Toast.makeText(activity, "未能确认粘贴结果，请先检查电脑输入框",
                    android.widget.Toast.LENGTH_SHORT).show()
            }
            "desktopAccess" -> {
                if (message.opt("lease") == lease && message.length() == 3) {
                    DesktopStream.access(message.opt("allowed") == true)
                    ui?.refresh()
                }
            }
            "desktopStatus" -> {
                if (message.opt("lease") == lease && message.length() == 5)
                    DesktopStream.status(message.optString("id"), message.optString("token"), message.optString("state"))
            }
            "mouseTarget" -> {
                if (message.opt("lease") != lease) return
                if (message.opt("id") != mouseTicket) DesktopStream.hide()
                mouse.bind(message.opt("platform") as? String, message.opt("id") as? String)
                ui?.refresh()
            }
            "mousePosition" -> {
                if (message.opt("lease") != lease || message.length() != 7) return
                val position = MousePosition(message.opt("width") as? Int ?: return,
                    message.opt("height") as? Int ?: return, message.opt("x") as? Int ?: return,
                    message.opt("y") as? Int ?: return)
                if (mouse.locate(message.opt("id") as? String, position)) ui?.cursorMoved()
            }
            "mouseWindows" -> {
                if (message.opt("lease") != lease) return
                val id = message.opt("id") as? String ?: return
                val width = message.opt("width") as? Int ?: return
                val height = message.opt("height") as? Int ?: return
                if (!mouse.matches(id, width, height)) return
                val icons = if (message.has("icons")) message.optJSONArray("icons") ?: return else null
                if (message.length() != (if (icons == null) 6 else 7)) return
                val windows = MouseWindow.read(message.optJSONArray("windows") ?: return, icons, mouse.windows) ?: return
                if (mouse.layout(id, width, height, windows)) ui?.cursorMoved()
            }
            "keyTarget" -> {
                if (message.opt("lease") != lease) return
                shortcuts.bind(message.opt("platform") as? String ?: "", message.opt("id") as? String ?: "")
                ui?.refresh()
            }
            "draftImages" -> receivePreviews(message)
            "imageResult" -> pictureActions.receive(message)
            "target" -> {
                if (message.optString("lease") != lease) return
                if (message.has("id") && message.opt("id") != "") DesktopStream.hide()
                mouse.editor(!message.has("id") || message.opt("id") == "")
                if (keyPlatform == "android") shortcuts.bind("android", "")
                if (key != remote?.id || message.optString("fileKey") != remote?.fileKey) {
                    if (key != remote?.id) sequence = 0
                    clearMirror(keepPhotos = remote == null && key.isNotEmpty(), focusChange = true)
                }
                val types = message.optJSONArray("accept")
                val accepted = when {
                    message.optBoolean("tryFiles") -> null
                    types == null || types.length() !in 1..64 -> emptyList()
                    else -> fileTypes(Array(types.length()) { types.optString(it) })
                }
                remote = if (key.length !in 1..64) null else Target(key,
                    message.optString("kind"), message.optString("action"),
                    message.optBoolean("multiline"), message.optBoolean("preview"),
                    message.optString("fileKey"), accepted, message.optBoolean("relay"),
                    message.optString("desktopFiles").takeIf { it == "draft" || it == "save" }.orEmpty(),
                    message.optString("resumePreview").takeIf { it.length == 32 }.orEmpty(),
                    message.opt("shiftEnter") == true, message.opt("secretKeys") == true)
                files.target(remote, connected?.id)
                receiveMirror(message)
                pickerReturn?.let { pending ->
                    val now = SystemClock.elapsedRealtime()
                    val ticket = previewTicket()
                    endPicker(pending.confirm(connected?.id, remote, message.opt("picker"), now) &&
                        ticket != null && previews.resumePicker(ticket))
                }
                ui?.refresh()
            }
            "state" -> {
                if (message.optString("lease") != lease || remote?.id != key) return
                receiveMirror(message)
                ui?.refresh()
            }
            "moved" -> if (remote?.id == key) ui?.moved()
        }
    }
}
