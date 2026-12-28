package app.wedeep.core.media

import org.junit.Assert.assertTrue
import org.junit.Test

/** The paths written for pictures and videos sent from the composer must be found by the readers. */
class SentMediaPathsTest {
    private val md5 = "f30367b202d42ffcc6e4c2dd27ceb692"

    @Test
    fun pictureOriginalAndThumbnailAreCandidates() {
        val original = MediaPaths.image(md5, false)
        assertTrue(original.contains("image2/f3/03/$md5.jpg"))
        assertTrue(original.contains("image2/f3/03/$md5"))
        val thumb = MediaPaths.image(md5, true)
        assertTrue(thumb.contains("image2/f3/03/th_$md5"))
    }

    @Test
    fun videoFileAndCoverAreCandidates() {
        assertTrue(MediaPaths.video("$md5.mp4").contains("video/$md5.mp4"))
        assertTrue(MediaPaths.videoThumb("$md5.mp4").contains("video/$md5.jpg"))
    }
}
