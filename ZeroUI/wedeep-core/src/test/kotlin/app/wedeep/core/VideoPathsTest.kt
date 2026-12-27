package app.wedeep.core

import app.wedeep.core.media.MediaPaths
import org.junit.Assert.*
import org.junit.Test

class VideoPathsTest {
    @Test fun coverAloneDoesNotPlay() {
        for (ref in listOf("clip.jpg", "clip.JPG", "clip.jpeg", "clip.mp4.thumb", "clip.thumb", "clip.mp4.jpg", "clip.png", "clip.webp")) {
            val files = setOf("video/$ref")
            assertNull(ref, MediaPaths.video(ref).firstOrNull { it in files })
            assertEquals(ref, "video/$ref", MediaPaths.videoThumb(ref).firstOrNull { it in files })
        }
    }

    @Test fun videoAndCoverResolveSeparately() {
        for (ref in listOf("clip", "clip.mp4", "clip.jpg", "clip.mp4.thumb", "clip.thumb", "clip.mp4.jpg", "folder/clip.JPG")) {
            assertEquals(ref, listOf("video/clip.mp4", "video/clip"), MediaPaths.video(ref))
            assertTrue(ref, "video/clip.jpg" in MediaPaths.videoThumb(ref))
            assertTrue(ref, MediaPaths.video(ref).intersect(MediaPaths.videoThumb(ref).toSet()).isEmpty())
        }
    }

    @Test fun preservesCaseAndDottedNames() {
        assertEquals("video/Trip.05.MP4", MediaPaths.video("Trip.05.MP4").first())
        assertEquals("video/Trip.05.mp4", MediaPaths.video("Trip.05.JPG").first())
        assertTrue("video/Trip.05" in MediaPaths.video("Trip.05"))
        assertTrue("video/Trip.05.mp4.thumb" in MediaPaths.videoThumb("Trip.05.mp4"))
    }

    @Test fun emptyStemsProduceNoCandidates() {
        for (ref in listOf(null, "", " ", ".jpg", ".mp4", ".thumb", ".mp4.thumb", ".", "..", "dir/")) {
            assertTrue(ref, MediaPaths.video(ref).isEmpty())
            assertTrue(ref, MediaPaths.videoThumb(ref).isEmpty())
        }
    }

    @Test fun avatarAndImageCandidatesStayStable() {
        assertEquals("hd_picture", MediaPaths.pickAvatar(listOf("small_picture", "hd_picture")))
        assertEquals("image2/ab/cd/th_abcdef01", MediaPaths.image("THUMBNAIL_DIRPATH://th_abcdef01").first())
    }
}
