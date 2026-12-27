package app.wedeep.core

import app.wedeep.core.crypto.*
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class CryptoTest {
    @Test fun uinVariantsAndZero() {
        assertEquals(listOf("-1", "4294967295"), CredentialDiscovery.variants("-1"))
        assertEquals(listOf("4294967295", "-1"), CredentialDiscovery.variants("4294967295"))
        assertTrue(CredentialDiscovery.variants("0").isEmpty())
    }
    @Test fun xmlAttributeOrderAndLong() {
        val hash = md5Hex("mm4294967295")
        val uins = CredentialDiscovery.parseUins("<map><int value=\"-1\" name=\"_auth_uin\"/><long name=\"default_uin\" value=\"4294967295\"/><string name=\"default_uin64\">4294967295</string></map>", "fixture", hash)
        assertEquals(2, uins.size)
        assertTrue(uins.single { it.value == "4294967295" }.accountMatched)
        assertFalse(uins.single { it.value == "-1" }.accountMatched)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectEntities() {
        CredentialDiscovery.parseUins("<!DOCTYPE a [<!ENTITY x SYSTEM 'file:///no'>]><map/>", "fixture", "")
    }
    @Test fun keyInfoEmpty() { assertTrue(CredentialDiscovery.decodeKeyInfo(byteArrayOf()).isEmpty()) }

    /** Opt-in local fixture only; never checks the live phone data paths. */
    @Test fun verifiedLocalSnapshotMatchesIndependentDecoder() {
        val root = System.getenv("WEDEEP_TEST_ROOT")?.let(::File) ?: return
        val restored = File(root, "work/restore-checks/initial-user-0")
        val db = File(restored, "MicroMsg").listFiles().orEmpty().map { File(it, "EnMicroMsg.db") }
            .filter { it.isFile }.firstOrNull { raw ->
                CredentialDiscovery.discover(File(restored, "shared_prefs"), File(restored, "files/KeyInfo.bin"), raw.parentFile.name).uins.any { it.accountMatched }
            } ?: error("Fixture has no account-bound database")
        val inputs = CredentialDiscovery.discover(File(restored, "shared_prefs"), File(restored, "files/KeyInfo.bin"), db.parentFile.name)
        val credential = DatabaseCipher.probe(db, inputs, db.parentFile.name)
        assertEquals(CipherProfile.COMPAT1, credential.profile)
        assertEquals(1024, credential.pageSize)
        val tag = MessageDigest.getInstance("SHA-256").digest(db.parentFile.name.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)
        val expected = File(root, "work/decrypted-initial/$tag/plain.db")
        val out = File(root, "work/kotlin-crypto-check/plain.db").apply { parentFile.mkdirs(); delete() }
        val report = DatabaseCipher.decrypt(db, File(db.parentFile, "EnMicroMsg.db-wal"), out, credential)
        assertTrue(report.wal.ignoredTail)
        fun hash(file: File): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
            }
            return md.digest()
        }
        assertArrayEquals(hash(expected), hash(out))
    }
}
