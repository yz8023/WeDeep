package app.wedeep.core.media

import app.wedeep.core.crypto.md5Hex

/** Candidate relative paths of media files below the account directory. */
object MediaPaths {
    private const val ThumbPrefix = "THUMBNAIL_DIRPATH://"

    /** Strips the storage scheme from a stored media name. */
    fun cleanName(stored: String): String = stored.removePrefix(ThumbPrefix).substringAfterLast('/')

    /** Image candidates for a stored name, best first. */
    fun image(stored: String?, preferThumb: Boolean = true): List<String> {
        val name = cleanName(stored.orEmpty())
        if (name.isBlank()) return emptyList()
        val core = name.removePrefix("th_")
        if (core.length < 4) return emptyList()
        val dir = "image2/${core.substring(0, 2)}/${core.substring(2, 4)}/"
        val names = if (preferThumb) listOf("th_$core", core, "$core.jpg", "${core}hd") else listOf(core, "$core.jpg", "${core}hd", "th_$core")
        return names.distinct().map { dir + it }
    }

    /** Voice candidates for a stored name. */
    fun voice(stored: String?): List<String> {
        val name = stored.orEmpty()
        if (name.isBlank()) return emptyList()
        val h = md5Hex(name)
        return listOf("voice2/${h.substring(0, 2)}/${h.substring(2, 4)}/msg_$name.amr")
    }

    /** Video and thumbnail candidates for a stored name. */
    private fun videoStem(stored: String?): String {
        var name = cleanName(stored.orEmpty()).trim()
        val suffixes = listOf(".mp4.thumb", ".mp4.jpg", ".thumb", ".mp4", ".jpeg", ".jpg", ".png", ".webp")
        val suffix = suffixes.firstOrNull { name.endsWith(it, ignoreCase = true) }
        if (suffix != null) name = name.dropLast(suffix.length)
        return name.takeIf { it.isNotBlank() && it.any { ch -> ch != '.' } }.orEmpty()
    }

    fun video(stored: String?): List<String> {
        val stem = videoStem(stored)
        if (stem.isEmpty()) return emptyList()
        val name = cleanName(stored.orEmpty()).trim()
        val extension = if (name.endsWith(".mp4", ignoreCase = true)) name.takeLast(4) else ".mp4"
        return listOf("video/$stem$extension", "video/$stem")
    }

    fun videoThumb(stored: String?): List<String> {
        val stem = videoStem(stored)
        if (stem.isEmpty()) return emptyList()
        val name = cleanName(stored.orEmpty()).trim()
        val candidates = mutableListOf("video/$stem.jpg", "video/$stem.mp4.thumb", "video/$stem.thumb")
        if (listOf(".jpg", ".jpeg", ".png", ".webp", ".mp4.thumb", ".thumb").any { name.endsWith(it, ignoreCase = true) }) {
            candidates += "video/$name"
        }
        return candidates.distinct()
    }

    /** Directory holding the avatar files of [username]. */
    fun avatarDir(username: String): String {
        val h = md5Hex(username)
        return "avatar/${h.substring(0, 2)}/${h.substring(2, 4)}/$h"
    }

    /** Picks the avatar file from a directory listing, preferring a downloaded picture over the placeholder. */
    fun pickAvatar(names: List<String>): String? {
        val pictures=names.filter { it.matches(Regex("[A-Za-z0-9_.-]+")) && it !in setOf("small_avatar_no_url","hd_avatar_no_url") }
        return pictures.firstOrNull { it.startsWith("hd_") } ?: pictures.firstOrNull { it.startsWith("small_") }
            ?: pictures.firstOrNull { it.startsWith("user_hd_") } ?: pictures.firstOrNull { it.startsWith("user_") }
            ?: names.firstOrNull { it=="small_avatar_no_url" }
    }

    /** True when the audio bytes are a SILK stream the platform cannot play. */
    fun isSilk(head: ByteArray): Boolean {
        val s = String(head, 0, minOf(head.size, 12), Charsets.ISO_8859_1)
        return s.contains("#!SILK_V3")
    }
}

/** File names a picture record uses below the account directory. */
object ImageFiles {
    /** Value of `imgPath` and `thumbImgPath` for a picture with [md5]. */
    fun thumbRef(md5: String): String = "THUMBNAIL_DIRPATH://th_$md5"

    /** Value of `bigImgPath`. */
    fun fullName(md5: String): String = "$md5.jpg"

    /** Directory of the picture files, relative to the account directory. */
    fun dir(md5: String): String = "image2/${md5.substring(0, 2)}/${md5.substring(2, 4)}"

    fun thumbPath(md5: String): String = "${dir(md5)}/th_$md5"

    fun fullPath(md5: String): String = "${dir(md5)}/${fullName(md5)}"
}
