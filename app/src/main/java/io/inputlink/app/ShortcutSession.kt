package io.inputlink.app

/** One direction per subscription. Text changes have their own independent counter. */
internal class ShortcutSession {
    var platform = ""
        private set
    var ticket = ""
        private set
    private var sequence = 0L

    fun clear() {
        platform = ""
        ticket = ""
        sequence = 0
    }

    fun bind(system: String, target: String) {
        if (system != "windows" && system != "android" || target.length > 64) return clear()
        if (system != platform || target != ticket) sequence = 0
        platform = system
        ticket = target
    }

    fun next(id: String, chord: KeyChord): Long? {
        if (ticket.isEmpty() || id != ticket || !chord.valid(platform)) return null
        return ++sequence
    }

    fun receive(id: String, number: Long, chord: KeyChord): Boolean {
        if (platform != "android" || ticket.isEmpty() || id != ticket || number != sequence + 1) return false
        sequence = number
        return chord.valid(platform)
    }
}
