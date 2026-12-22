package io.github.dshpet.coursestv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NowTest {

    private fun lecture(number: Int) = Lecture(number, "ZV1001-L0$number", "Lecture $number", "", seconds = 1800, image = "", video = "")

    private fun at(left: Long, next: Lecture? = lecture(6), duration: Long = 1_799_730) =
        Now(lecture(5), next, PlaybackTime(duration - left, duration, duration))

    @Test
    fun `the next lecture's card shows for the last 7 seconds and counts down to 1`() {
        assertNull(at(left = 7_001).upNext(1f))
        assertEquals(UpNext(lecture(6), 7), at(left = 7_000).upNext(1f))
        assertEquals(UpNext(lecture(6), 1), at(left = 30).upNext(1f))
        assertNull(at(left = 0).upNext(1f))
    }

    @Test
    fun `faster playback counts the seconds the viewer waits`() {
        assertNull(at(left = 14_002).upNext(2f))
        assertEquals(UpNext(lecture(6), 7), at(left = 14_000).upNext(2f))
    }

    @Test
    fun `no card on the last lecture, nor before the length is known`() {
        assertNull(at(left = 3_000, next = null).upNext(1f))
        assertNull(Now(lecture(5), lecture(6), PlaybackTime(0, 0, 0)).upNext(1f))
    }
}
