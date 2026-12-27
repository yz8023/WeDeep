package app.wedeep.core.crypto

import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/** Candidates retain provenance; only key validation establishes a credential. */
data class UinCandidate(val value: String, val source: String, val accountMatched: Boolean)
data class CredentialCandidates(val uins: List<UinCandidate>, val devices: List<String>)

object CredentialDiscovery {
    // Aligned with the reference build: only the four auth keys below are
    // accepted, and only when stored as int/long (see parseUins).
    private val names = setOf("_auth_uin", "default_uin", "_auth_uin64", "default_uin64")
    fun variants(text: String): List<String> {
        val n = text.trim().toLongOrNull() ?: return emptyList()
        if (n == 0L) return emptyList()
        return buildList {
            add(n.toString())
            if (n in Int.MIN_VALUE.toLong()..-1L) add((n and 0xffffffffL).toString())
            if (n in 0x80000000L..0xffffffffL) add(n.toInt().toString())
        }.distinct()
    }

    /**
     * XML parser accepts int/long nodes (any attribute order) with DTD/entity
     * processing disabled. String-typed values are ignored, matching the
     * reference build, which reads the same files with an int/long pattern.
     */
    fun parseUins(xml: String, source: String, accountHash: String): List<UinCandidate> {
        require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true)) { "DTD is not accepted" }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        val nodes = doc.documentElement.childNodes
        return buildList {
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                val name = node.attributes?.getNamedItem("name")?.nodeValue ?: continue
                if (name !in names || node.nodeName !in setOf("int", "long")) continue
                val raw = node.attributes.getNamedItem("value")?.nodeValue ?: node.textContent.orEmpty()
                for (v in variants(raw)) add(UinCandidate(v, "$source:$name", md5Hex("mm$v") == accountHash))
            }
        }.distinctBy { it.value }
    }

    fun decodeKeyInfo(bytes: ByteArray): List<String> {
        if (bytes.isEmpty()) return emptyList()
        val key = "_wEcHAT_".toByteArray(Charsets.US_ASCII)
        val state = IntArray(256) { it }; var j = 0
        for (i in state.indices) {
            j = (j + state[i] + (key[i % key.size].toInt() and 255)) and 255
            val t = state[i]; state[i] = state[j]; state[j] = t
        }
        var i = 0; j = 0
        val decoded = ByteArray(bytes.size)
        for (n in bytes.indices) {
            i = (i + 1) and 255; j = (j + state[i]) and 255
            val t = state[i]; state[i] = state[j]; state[j] = t
            decoded[n] = (bytes[n].toInt() xor state[(state[i] + state[j]) and 255]).toByte()
        }
        return decoded.toString(Charsets.UTF_8).split(Regex("[^0-9A-Za-z]+"))
            .filter { it.length in 8..32 }.distinct()
    }

    fun discover(prefs: File, keyInfo: File, accountHash: String, manualUin: String? = null, manualDevice: String? = null): CredentialCandidates {
        val candidates = buildList {
            // Support prior snapshot layout without removing the profile used by the UI.
            val files=(prefs.listFiles().orEmpty().toList()+File(prefs.parentFile,"profile.xml")).distinctBy { it.path }
            for (p in files.filter { it.isFile && it.extension == "xml" && it.length() <= 2 * 1024 * 1024 }) {
                addAll(runCatching { parseUins(p.readText(), p.name, accountHash) }.getOrDefault(emptyList()))
            }
            for (v in variants(manualUin.orEmpty())) add(UinCandidate(v, "manual", md5Hex("mm$v") == accountHash))
        }.distinctBy { it.value }
        val devices = buildList {
            manualDevice?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            if (keyInfo.isFile && keyInfo.length() <= 65536) addAll(decodeKeyInfo(keyInfo.readBytes()))
            add("1234567890ABCDEF")
        }.distinct()
        return CredentialCandidates(candidates, devices)
    }
}
