package app.wedeep.core

import app.wedeep.core.crypto.*
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class EncryptionTest {
    private fun fixture(size: Int,profile: CipherProfile): Pair<ByteArray,ValidatedCredential> {
        val bytes=ByteArray(size*3)
        DatabaseCipher.sqliteHeader.copyInto(bytes)
        bytes[16]=(size ushr 8).toByte(); bytes[17]=size.toByte()
        bytes[18]=1; bytes[19]=1; bytes[20]=profile.reserve.toByte(); bytes[21]=64; bytes[22]=32; bytes[23]=32
        for(p in 0..2) for(i in (if(p==0) 100 else 0) until size-profile.reserve) bytes[p*size+i]=((i+p*31)%251).toByte()
        val salt=ByteArray(16) { (it+1).toByte() }
        return bytes to ValidatedCredential("synthetic","synthetic",profile,size,ByteArray(32) { (it*3).toByte() },if(profile.authenticated) ByteArray(32) { (it*7).toByte() } else null,1,salt)
    }
    @Test fun allProfilesAndPageSizesRoundTripWithFreshIvs() {
        for(profile in CipherProfile.entries) for(size in listOf(1024,4096)) {
            val root=Files.createTempDirectory("wedeep-encrypt").toFile()
            try {
                val (bytes,key)=fixture(size,profile)
                val plain=File(root,"plain.db").apply { writeBytes(bytes) }
                val encrypted=File(root,"encrypted.db"); val second=File(root,"second.db"); val restored=File(root,"restored.db")
                assertEquals(3L,DatabaseCipher.encrypt(plain,encrypted,key,key.sourceSalt))
                DatabaseCipher.encrypt(plain,second,key,key.sourceSalt)
                assertFalse(encrypted.readBytes().contentEquals(second.readBytes()))
                assertArrayEquals(key.sourceSalt,encrypted.readBytes().copyOf(16))
                DatabaseCipher.decrypt(encrypted,null,restored,key)
                assertArrayEquals(bytes,restored.readBytes()); assertArrayEquals(bytes,plain.readBytes())
                if(profile.authenticated) {
                    val bad=encrypted.readBytes(); bad[size+5]=(bad[size+5].toInt() xor 1).toByte(); encrypted.writeBytes(bad)
                    val rejected=File(root,"rejected.db")
                    assertTrue(runCatching { DatabaseCipher.decrypt(encrypted,null,rejected,key) }.isFailure)
                    assertFalse(rejected.exists())
                }
            } finally { root.deleteRecursively() }
        }
    }
    @Test fun rejectExistingOutputWrongSaltReserveAndWal() {
        val root=Files.createTempDirectory("wedeep-encrypt-errors").toFile()
        try {
            val (bytes,key)=fixture(1024,CipherProfile.COMPAT1)
            val plain=File(root,"plain.db").apply { writeBytes(bytes) }
            val out=File(root,"out.db").apply { writeText("keep") }
            assertTrue(runCatching { DatabaseCipher.encrypt(plain,out,key,key.sourceSalt) }.isFailure); assertEquals("keep",out.readText())
            out.delete()
            assertTrue(runCatching { DatabaseCipher.encrypt(plain,out,key,ByteArray(16)) }.isFailure); assertFalse(out.exists())
            val bad=bytes.copyOf(); bad[20]=0; plain.writeBytes(bad)
            assertTrue(runCatching { DatabaseCipher.encrypt(plain,out,key,key.sourceSalt) }.isFailure); assertFalse(out.exists())
            plain.writeBytes(bytes); File(plain.path+"-wal").writeBytes(byteArrayOf(1))
            assertTrue(runCatching { DatabaseCipher.encrypt(plain,out,key,key.sourceSalt) }.isFailure); assertFalse(out.exists())
        } finally { root.deleteRecursively() }
    }
    @Test fun cancellationDeletesPartialArtifact() {
        val root=Files.createTempDirectory("wedeep-encrypt-cancel").toFile()
        try {
            val (bytes,key)=fixture(1024,CipherProfile.COMPAT1)
            val plain=File(root,"plain.db").apply { writeBytes(bytes) }; val out=File(root,"out.db"); var calls=0
            assertTrue(runCatching { DatabaseCipher.encrypt(plain,out,key,key.sourceSalt,cancelled={ ++calls>=2 }) }.isFailure)
            assertFalse(out.exists()); assertArrayEquals(bytes,plain.readBytes())
        } finally { root.deleteRecursively() }
    }
    @Test fun verifiedSnapshotEncryptsAndDecryptsWithoutByteChanges() {
        val root=System.getenv("WEDEEP_TEST_ROOT")?.let(::File) ?: return
        val restored=File(root,"work/restore-checks/initial-user-0")
        val raw=File(restored,"MicroMsg").listFiles().orEmpty().map { File(it,"EnMicroMsg.db") }.first { it.isFile && CredentialDiscovery.discover(File(restored,"shared_prefs"),File(restored,"files/KeyInfo.bin"),it.parentFile.name).uins.any { u -> u.accountMatched } }
        val candidates=CredentialDiscovery.discover(File(restored,"shared_prefs"),File(restored,"files/KeyInfo.bin"),raw.parentFile.name)
        val key=DatabaseCipher.probe(raw,candidates,raw.parentFile.name)
        val work=File(root,"work/encryption-roundtrip").apply { mkdirs() }
        val plain=File(work,"source-plain.db"); val encrypted=File(work,"encrypted.db"); val decoded=File(work,"decoded.db")
        listOf(plain,encrypted,decoded).forEach { it.delete() }
        DatabaseCipher.decrypt(raw,File(raw.path+"-wal"),plain,key)
        DatabaseCipher.encrypt(plain,encrypted,key,key.sourceSalt)
        DatabaseCipher.decrypt(encrypted,null,decoded,key)
        fun hash(f:File)=java.security.MessageDigest.getInstance("SHA-256").let { md -> f.inputStream().use { input -> val b=ByteArray(65536); while(true) { val n=input.read(b); if(n<0) break; md.update(b,0,n) } }; md.digest() }
        assertArrayEquals(hash(plain),hash(decoded))
    }
}
