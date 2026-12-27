package io.inputlink.app

// Mirror PictureSpan's eligibility. A mixed-capable field may be all text, and an
// inline object may still be awaiting its thumbnail or have no transfer ID at all.
internal fun remoteLineSpacing(mixed: MixedDraft?, body: String): Float =
    if (mixed != null && PICTURE in body) 1.22f else 1f
