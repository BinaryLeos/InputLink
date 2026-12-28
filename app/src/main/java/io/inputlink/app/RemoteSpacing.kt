package io.inputlink.app

// Use hundredths throughout, including slider steps and the persisted values.
internal data class RemoteSpacing(val plain: Int = 100, val mixed: Int = 122) {
    init {
        require(plain in range && mixed in range)
    }

    fun percent(withPictures: Boolean) = if (withPictures) mixed else plain

    fun changed(withPictures: Boolean, percent: Int) =
        if (withPictures) copy(mixed = percent) else copy(plain = percent)

    fun write(putInt: (String, Int) -> Unit) {
        putInt(PLAIN, plain)
        putInt(MIXED, mixed)
    }

    companion object {
        private const val PLAIN = "lineSpacing.plain"
        private const val MIXED = "lineSpacing.mixed"
        val range = 100..200
        val defaults = RemoteSpacing()

        fun read(getInt: (String, Int) -> Int): RemoteSpacing {
            fun value(key: String, fallback: Int) = try {
                getInt(key, fallback).takeIf { it in range } ?: fallback
            } catch (_: ClassCastException) {
                fallback
            }
            return RemoteSpacing(value(PLAIN, defaults.plain), value(MIXED, defaults.mixed))
        }
    }
}

// Mirror PictureSpan's eligibility. A mixed-capable field may be all text, and an
// inline object may still be awaiting its thumbnail or have no transfer ID at all.
internal fun remoteLineSpacing(
    mixed: MixedDraft?, body: String, spacing: RemoteSpacing = RemoteSpacing.defaults
): Float = spacing.percent(mixed != null && PICTURE in body) / 100f
