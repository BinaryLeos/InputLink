package io.inputlink.app

internal const val PICTURE = '\uFFFC'

// Raw drafts always use one UTF-16 unit per object. Position hints are optional:
// a missing or ambiguous hint must never attach a different picture.
internal data class MixedDraft(
    val epoch: String, val objects: Map<Int, String>
) {
    companion object {
        const val LIMIT = 256

        fun supports(text: String) = text.count { it == PICTURE } <= LIMIT

        fun read(epoch: String, text: String, hints: List<Pair<Int, String>>): MixedDraft {
            val positions = mutableMapOf<Int, String>()
            val seen = mutableSetOf<String>()
            for ((pos, id) in hints) {
                if (text.getOrNull(pos) != PICTURE || id.length !in 1..64 ||
                    positions.put(pos, id) != null || !seen.add(id)) return MixedDraft(epoch, emptyMap())
            }
            return MixedDraft(epoch, positions)
        }
    }

    fun after(patch: Patch): MixedDraft {
        if (objects.isEmpty() || patch.start == patch.end && patch.text.isEmpty()) return this
        val shift = patch.text.length - (patch.end - patch.start)
        return copy(objects = buildMap {
            for ((pos, id) in objects) {
                if (pos < patch.start) put(pos, id)
                else if (pos >= patch.end) put(pos + shift, id)
            }
        })
    }
}

// Never manufacture an object by typing/pasting an object replacement character.
// The receiver must already have the exact selection before a deletion can go out.
internal fun Mirror.permitsMixed(patch: Patch): Boolean {
    if (PICTURE in patch.text) return false
    if (patch.start !in 0..patch.end || patch.end > text.length) return false
    val image = if (patch.start < patch.end) text.indexOf(PICTURE, patch.start) else -1
    if (image !in patch.start until patch.end) return true
    return patch.start == minOf(anchor, head) && patch.end == maxOf(anchor, head) &&
        patch.composingStart < 0 && patch.composingEnd < 0
}

internal enum class Backspace { SELECT, HOLD, ERASE }

// LatinIME collapses a selection to its upper end, then asks to delete that
// many units before the cursor in the same batch. Preserve the original range
// only for this exact pair; the first call on its own is ordinary navigation.
internal class FoldedPictures private constructor(
    val original: Mirror, private val epoch: String, val guarded: Boolean
) {
    companion object {
        fun capture(value: Mirror, epoch: String, start: Int, end: Int, guarded: Boolean): FoldedPictures? {
            val lo = minOf(value.anchor, value.head)
            val hi = maxOf(value.anchor, value.head)
            if (lo < 0 || hi > value.text.length || lo == hi || start != hi || end != hi ||
                value.text.indexOf(PICTURE, lo) !in lo until hi) return null
            return FoldedPictures(value, epoch, guarded)
        }
    }

    fun matches(now: Mirror, currentEpoch: String?, before: Int, after: Int, codePoints: Boolean): Boolean {
        val lo = minOf(original.anchor, original.head)
        val hi = maxOf(original.anchor, original.head)
        return currentEpoch == epoch && after == 0 && now.anchor == hi && now.head == hi &&
            now.text == original.text && before == if (codePoints) original.text.codePointCount(lo, hi) else hi - lo
    }
}

internal class PictureGuard {
    private var armed = -1
    private var last = 0L

    fun reset() { armed = -1 }

    fun restore(fold: FoldedPictures) {
        // Retain the last repeat time. A long press can fold the same image many times.
        armed = if (fold.guarded) minOf(fold.original.anchor, fold.original.head) else -1
    }

    fun selected(low: Int, high: Int) = armed >= 0 && low == armed && high == low + 1

    fun selectionChanged(low: Int, high: Int) {
        if (!selected(low, high)) reset()
    }

    // Some soft keyboards emit repeated deleteSurroundingText calls without
    // key-up events. Require a pause in that stream before confirming deletion.
    fun backspace(value: Mirror, now: Long, repeat: Boolean, physical: Boolean): Backspace {
        val low = minOf(value.anchor, value.head)
        val high = maxOf(value.anchor, value.head)
        if (selected(low, high) && value.text.getOrNull(low) == PICTURE) {
            val held = repeat || (!physical && now - last < 165)
            last = now
            if (held) return Backspace.HOLD
        }
        reset()
        if (low == high && value.text.getOrNull(low - 1) == PICTURE) {
            armed = low - 1
            last = now
            return Backspace.SELECT
        }
        return Backspace.ERASE
    }
}
