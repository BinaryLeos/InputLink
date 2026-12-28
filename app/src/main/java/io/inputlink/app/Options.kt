package io.inputlink.app

import android.content.Context
import android.content.SharedPreferences

internal object Options {
    private lateinit var store: SharedPreferences
    private val toolbars = mutableMapOf<String, ToolbarProfile>()
    var lineSpacing = RemoteSpacing.defaults
        private set

    fun init(context: Context) {
        store = context.getSharedPreferences("preferences", Context.MODE_PRIVATE)
        toolbars.clear()
        lineSpacing = RemoteSpacing.read(store::getInt)
    }

    fun saveLineSpacing(next: RemoteSpacing) {
        if (next == lineSpacing) return
        val editor = store.edit()
        next.write { key, percent -> editor.putInt(key, percent) }
        editor.apply()
        lineSpacing = next
    }

    fun toolbar(platform: String): ToolbarLayout =
        if (platform == "android" || platform == "windows") toolbarProfile(platform).current
        else ToolbarDefaults.layout("android")

    fun toolbarProfile(platform: String) = toolbars.getOrPut(platform) {
        val saved = try {
            store.getString("toolbar.$platform", null)
        } catch (_: ClassCastException) {
            null
        }
        ToolbarProfile.decode(platform, saved)
    }

    fun saveToolbars(changed: Map<String, ToolbarProfile>) {
        if (changed.isEmpty()) return
        val editor = store.edit()
        for ((platform, profile) in changed) {
            require(platform == "android" || platform == "windows")
            editor.putString("toolbar.$platform", profile.encode(platform))
        }
        editor.apply()
        toolbars.putAll(changed)
    }

    var mirror: Boolean
        get() = store.getBoolean("mirror", true)
        set(value) { store.edit().putBoolean("mirror", value).apply() }
    var reconnect: Boolean
        get() = store.getBoolean("reconnect", true)
        set(value) { store.edit().putBoolean("reconnect", value).apply() }
    var relayOthers: Boolean
        get() = store.getBoolean("relayOthers", false)
        set(value) { store.edit().putBoolean("relayOthers", value).apply() }
    var keepAwake: Boolean
        get() = store.getBoolean("keepAwake", false)
        set(value) { store.edit().putBoolean("keepAwake", value).apply() }
    var haptic: Boolean
        get() = store.getBoolean("haptic", true)
        set(value) { store.edit().putBoolean("haptic", value).apply() }
    var fontSize: Int
        get() = store.getInt("fontSize", 19)
        set(value) { store.edit().putInt("fontSize", value).apply() }
    var padSpeed: Float
        get() = store.getFloat("padSpeed", 1f)
        set(value) { store.edit().putFloat("padSpeed", value).apply() }
    var mouseLayout: MouseLayout
        get() = MouseLayout.read { store.getString("mouseLayout", null) }
        set(value) { store.edit().putString("mouseLayout", value.code).apply() }
    var mouseLeftHand: Boolean
        get() = store.getBoolean("mouseLeftHand", false)
        set(value) { store.edit().putBoolean("mouseLeftHand", value).apply() }
}
