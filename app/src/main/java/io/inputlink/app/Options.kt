package io.inputlink.app

import android.content.Context
import android.content.SharedPreferences

internal object Options {
    private lateinit var store: SharedPreferences
    fun init(context: Context) {
        store = context.getSharedPreferences("preferences", Context.MODE_PRIVATE)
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
    var updateMode: Int
        get() = store.getInt("updates", 1)
        set(value) { store.edit().putInt("updates", value).apply() }
}
