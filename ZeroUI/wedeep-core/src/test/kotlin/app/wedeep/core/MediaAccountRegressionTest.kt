package app.wedeep.core
import app.wedeep.core.crypto.CredentialDiscovery
import app.wedeep.core.crypto.md5Hex
import app.wedeep.core.media.MediaPaths
import java.nio.file.Files
import java.io.File
import org.junit.Test
import org.junit.Assert.*
class MediaAccountRegressionTest {
 @Test fun videoExtensionsDoNotDuplicate() {
  assertEquals("video/clip.mp4",MediaPaths.video("clip.mp4").first())
  assertEquals("video/clip.jpg",MediaPaths.videoThumb("clip.mp4").first())
  assertEquals("video/clip.mp4",MediaPaths.video("clip").first())
 }
 @Test fun avatarPrefersHdAndRejectsTraversal() {
  assertEquals("hd_picture",MediaPaths.pickAvatar(listOf("small_picture","hd_picture")))
  assertNull(MediaPaths.pickAvatar(listOf("../hd_escape")))
  assertEquals("user_hd_a.png",MediaPaths.pickAvatar(listOf("user_hd_a.png")))
 }
 @Test fun legacyProfileUinIsStillDiscoverable() {
  val base=Files.createTempDirectory("wedeep-legacy-profile").toFile()
  try {
   val prefs=File(base,"prefs").apply {mkdirs()}
   File(base,"profile.xml").writeText("<map><long name=\"_auth_uin\" value=\"12345678\" /></map>")
   val found=CredentialDiscovery.discover(prefs,File(base,"KeyInfo.bin"),md5Hex("mm12345678"))
   assertTrue(found.uins.any {it.value=="12345678" && it.accountMatched})
  } finally {base.deleteRecursively()}
 }
}
