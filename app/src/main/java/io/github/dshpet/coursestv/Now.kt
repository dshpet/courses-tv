package io.github.dshpet.coursestv

/** Milliseconds; the duration is 0 until known. */
data class PlaybackTime(val position: Long, val buffered: Long, val duration: Long) {
    fun fraction(millis: Long): Float = if (duration > 0) (millis.toFloat() / duration).coerceIn(0f, 1f) else 0f
}

/** The lecture playing, the one after it and the position in it, read together so they always match. */
data class Now(val lecture: Lecture, val next: Lecture?, val time: PlaybackTime) {

    /** The next lecture's card, in the last seconds of this one at [speed]. */
    fun upNext(speed: Float): UpNext? {
        if (next == null || time.duration <= 0) return null
        val left = ((time.duration - time.position) / speed).toLong()
        return if (left in 1..UP_NEXT_MILLIS) UpNext(next, seconds = ((left + 999) / 1000).toInt()) else null
    }

    private companion object {
        const val UP_NEXT_MILLIS = 7_000L
    }
}

data class UpNext(val lecture: Lecture, val seconds: Int)
