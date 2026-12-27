package app.wedeep.core.crypto

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class CipherProfile(val iterations: Int, val authenticated: Boolean) {
    COMPAT1(4000, false), COMPAT3(64000, true);
    val reserve: Int get() = if (authenticated) 48 else 16
}

/** Credentials deliberately have no generated data-class toString. */
class ValidatedCredential internal constructor(
    val uin: String, val device: String, val profile: CipherProfile, val pageSize: Int,
    internal val encryptionKey: ByteArray, internal val authenticationKey: ByteArray?,
    val attempts: Int, internal val sourceSalt: ByteArray,
) {
    override fun toString() = "ValidatedCredential(profile=$profile,pageSize=$pageSize)"
}
data class WalResult(val validFrames: Int, val committedTransactions: Int, val appliedPages: Int, val ignoredTail: Boolean)
data class DecryptResult(val pages: Long, val wal: WalResult)
class CipherValidationException(message: String) : Exception(message)

object DatabaseCipher {
    val sqliteHeader: ByteArray get() = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private fun checkCancelled(cancelled: () -> Boolean) { if (cancelled()) throw CancellationException("cancelled") }
    private fun intBE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 255) shl 24) or ((bytes[offset + 1].toInt() and 255) shl 16) or
            ((bytes[offset + 2].toInt() and 255) shl 8) or (bytes[offset + 3].toInt() and 255)
    private fun longU(bytes: ByteArray, offset: Int, little: Boolean): Long {
        var value = 0L
        for (i in 0..3) value = value or ((bytes[offset + i].toLong() and 255) shl (if (little) 8 * i else 8 * (3 - i)))
        return value
    }
    private fun pbkdf(password: ByteArray, salt: ByteArray, count: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(password, "HmacSHA1")) }
        val out = ByteArray(32)
        for (block in 1..2) {
            mac.update(salt)
            var u = mac.doFinal(byteArrayOf(0, 0, 0, block.toByte()))
            val t = u.copyOf()
            repeat(count - 1) {
                u = mac.doFinal(u)
                for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
            }
            t.copyInto(out, (block - 1) * 20, 0, minOf(20, 32 - (block - 1) * 20))
        }
        return out
    }
    private fun keys(password: String, salt: ByteArray, profile: CipherProfile): Pair<ByteArray, ByteArray?> {
        val spec = PBEKeySpec(password.toCharArray(), salt, profile.iterations, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded } finally { spec.clearPassword() }
        val hk = if (profile.authenticated) pbkdf(key, ByteArray(salt.size) { (salt[it].toInt() xor 0x3a).toByte() }, 2) else null
        return key to hk
    }
    private fun decodePage(raw: ByteArray, number: Int, credential: ValidatedCredential): ByteArray {
        val size = credential.pageSize
        if (raw.size != size || number <= 0) throw CipherValidationException("Invalid page framing")
        if (raw.all { it == 0.toByte() } && number != 1) return raw.copyOf()
        val end = size - credential.profile.reserve
        val start = if (number == 1) 16 else 0
        credential.authenticationKey?.let { hk ->
            val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(hk, "HmacSHA1")) }
            mac.update(raw, start, end + 16 - start)
            val expected = mac.doFinal(byteArrayOf(number.toByte(), (number ushr 8).toByte(), (number ushr 16).toByte(), (number ushr 24).toByte()))
            if (!MessageDigest.isEqual(expected, raw.copyOfRange(end + 16, end + 36))) throw CipherValidationException("Page HMAC mismatch")
        }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(credential.encryptionKey, "AES"), IvParameterSpec(raw, end, 16))
        }
        val out = ByteArray(size)
        cipher.doFinal(raw, start, end - start).copyInto(out, start)
        if (number == 1) {
            sqliteHeader.copyInto(out)
            val declared = ((out[16].toInt() and 255) shl 8) or (out[17].toInt() and 255)
            if ((if (declared == 1) 65536 else declared) != size || out[20].toInt() != credential.profile.reserve ||
                out[21] != 64.toByte() || out[22] != 32.toByte() || out[23] != 32.toByte() ||
                out[18].toInt() !in 1..2 || out[19].toInt() !in 1..2) throw CipherValidationException("SQLite header mismatch")
        }
        return out
    }

    fun probe(database: File, candidates: CredentialCandidates, accountHash: String, cancelled: () -> Boolean = { false }): ValidatedCredential {
        if (database.length() < 1024) throw CipherValidationException("Database too small")
        val head = database.inputStream().use { it.readNBytesCompat(4096) }
        val knownHash = accountHash.matches(Regex("[0-9a-f]{32}"))
        val uins = candidates.uins.filter { !knownHash || it.accountMatched }
        if (uins.isEmpty()) throw CipherValidationException("No account-bound UIN")
        var attempts = 0
        for (uin in uins) for (device in candidates.devices) for (profile in CipherProfile.entries) {
            checkCancelled(cancelled)
            val password = md5Hex(device + uin.value).take(7)
            val (key, hk) = keys(password, head.copyOfRange(0, 16), profile)
            for (size in listOf(1024, 4096)) {
                checkCancelled(cancelled)
                if (head.size < size || database.length() % size != 0L) continue
                attempts++
                val credential = ValidatedCredential(uin.value, device, profile, size, key, hk, attempts, head.copyOfRange(0,16))
                try { decodePage(head.copyOf(size), 1, credential); return credential } catch (_: CipherValidationException) { }
            }
        }
        throw CipherValidationException("No validated key/profile match")
    }

    /** Only creates a new output. Caller validates SQLite before promoting it to the active copy. */
    fun decrypt(database: File, wal: File?, output: File, credential: ValidatedCredential,
                cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit = { _, _ -> }): DecryptResult {
        require(!output.exists()) { "Output must be new" }
        val size = credential.pageSize
        require(database.length() % size == 0L) { "Unaligned database" }
        val pages = database.length() / size
        output.parentFile?.mkdirs()
        try {
            database.inputStream().buffered(1024 * 1024).use { source ->
                output.outputStream().buffered(1024 * 1024).use { target ->
                    for (page in 1..pages) {
                        checkCancelled(cancelled)
                        if (page > Int.MAX_VALUE) throw CipherValidationException("Database exceeds page limit")
                        val raw = source.readNBytesCompat(size)
                        target.write(decodePage(raw, page.toInt(), credential))
                        if (page % 512 == 0L || page == pages) progress(page, pages)
                    }
                }
            }
            val result = if (wal?.isFile == true && wal.length() > 0) applyWal(wal, output, credential, cancelled) else WalResult(0, 0, 0, false)
            RandomAccessFile(output, "rw").use { f -> f.seek(18); f.write(byteArrayOf(1, 1)); f.fd.sync() }
            return DecryptResult(pages, result)
        } catch (e: Exception) { output.delete(); throw e }
    }

    /** Produces a fresh standalone artifact only; never overwrites any input or existing file.
     * Page size and reserved bytes must already match the validated profile. No repaging occurs.
     */
    fun encrypt(plain: File, output: File, credential: ValidatedCredential, salt: ByteArray,
                cancelled: () -> Boolean = { false }, progress: (Long, Long) -> Unit = { _, _ -> }): Long {
        require(salt.size == 16 && MessageDigest.isEqual(salt,credential.sourceSalt)) { "Salt must contain 16 bytes" }
        require(plain.canonicalFile != output.canonicalFile && !output.exists()) { "Output must be new" }
        require(!File(plain.path+"-wal").let { it.isFile && it.length() > 0 }) { "Checkpoint the draft before encryption" }
        val size=credential.pageSize
        val reserve=credential.profile.reserve
        require(plain.isFile && plain.length() >= size && plain.length()%size == 0L) { "Unaligned plaintext" }
        val pages=plain.length()/size
        require(pages <= Int.MAX_VALUE) { "Database exceeds page limit" }
        val random=java.security.SecureRandom()
        output.parentFile?.mkdirs()
        require(output.createNewFile()) { "Output must be new" }
        try {
            plain.inputStream().buffered(1024*1024).use { input ->
                java.io.FileOutputStream(output).use { file ->
                    val target=file.buffered(1024*1024)
                    for(number in 1..pages) {
                        checkCancelled(cancelled)
                        val page=input.readNBytesCompat(size)
                        require(page.size == size) { "Plaintext changed while reading" }
                        if(number == 1L) {
                            require(page.copyOf(16).contentEquals(sqliteHeader)) { "Invalid SQLite header" }
                            val declared=((page[16].toInt() and 255) shl 8) or (page[17].toInt() and 255)
                            require((if(declared==1) 65536 else declared)==size && (page[20].toInt() and 255)==reserve) { "Plaintext page layout mismatch" }
                            require(page[18] == 1.toByte() && page[19] == 1.toByte()) { "Standalone rollback-journal database required" }
                            require(page[21]==64.toByte() && page[22]==32.toByte() && page[23]==32.toByte()) { "SQLite payload layout mismatch" }
                        }
                        val end=size-reserve
                        require((end until size).all { page[it] == 0.toByte() }) { "Reserved plaintext bytes are in use" }
                        val start=if(number == 1L) 16 else 0
                        val encoded=ByteArray(size)
                        if(number == 1L) salt.copyInto(encoded)
                        val iv=ByteArray(16).also(random::nextBytes)
                        iv.copyInto(encoded,end)
                        val cipher=Cipher.getInstance("AES/CBC/NoPadding").apply {
                            init(Cipher.ENCRYPT_MODE,SecretKeySpec(credential.encryptionKey,"AES"),IvParameterSpec(iv))
                        }
                        cipher.doFinal(page,start,end-start).copyInto(encoded,start)
                        credential.authenticationKey?.let { key ->
                            val mac=Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key,"HmacSHA1")) }
                            mac.update(encoded,start,end+16-start)
                            val n=number.toInt()
                            mac.doFinal(byteArrayOf(n.toByte(),(n ushr 8).toByte(),(n ushr 16).toByte(),(n ushr 24).toByte())).copyInto(encoded,end+16)
                        }
                        target.write(encoded)
                        if(number%512 == 0L || number == pages) progress(number,pages)
                    }
                    require(input.read() == -1) { "Plaintext grew during encryption" }
                    checkCancelled(cancelled)
                    target.flush(); file.fd.sync()
                }
            }
            return pages
        } catch(e: Exception) { output.delete(); throw e }
    }

    private fun checksum(bytes: ByteArray, little: Boolean, initial: Pair<Long, Long> = 0L to 0L): Pair<Long, Long> {
        require(bytes.size % 8 == 0)
        var (a, b) = initial
        for (offset in bytes.indices step 8) {
            a = (a + longU(bytes, offset, little) + b) and 0xffffffffL
            b = (b + longU(bytes, offset + 4, little) + a) and 0xffffffffL
        }
        return a to b
    }
    private fun applyWal(wal: File, output: File, credential: ValidatedCredential, cancelled: () -> Boolean): WalResult {
        val size = credential.pageSize
        // Keep frame offsets, not page buffers; bounded memory for long sessions.
        val pending = linkedMapOf<Int, Long>(); val committed = linkedMapOf<Int, Long>()
        var frames = 0; var commits = 0; var lastSize = 0; var tail = false
        RandomAccessFile(wal, "r").use { source ->
            if (source.length() < 32) throw CipherValidationException("Truncated WAL header")
            val head = ByteArray(32).also(source::readFully)
            val magic = intBE(head, 0)
            if (magic !in listOf(0x377f0682, 0x377f0683) || intBE(head, 4) != 3007000 || intBE(head, 8) != size)
                throw CipherValidationException("Invalid WAL header")
            val little = magic == 0x377f0682
            var state = checksum(head.copyOf(24), little)
            if (state != (longU(head, 24, false) to longU(head, 28, false))) throw CipherValidationException("WAL header checksum mismatch")
            val salt = head.copyOfRange(16, 24)
            while (source.filePointer < source.length()) {
                checkCancelled(cancelled)
                if (source.length() - source.filePointer < 24L + size) { tail = true; break }
                val fh = ByteArray(24).also(source::readFully)
                val offset = source.filePointer
                val raw = ByteArray(size).also(source::readFully)
                val number = intBE(fh, 0); val dbSize = intBE(fh, 4)
                if (!salt.contentEquals(fh.copyOfRange(8, 16)) || number <= 0 || dbSize < 0) { tail = true; break }
                val next = checksum(fh.copyOf(8) + raw, little, state)
                if (next != (longU(fh, 16, false) to longU(fh, 20, false))) { tail = true; break }
                decodePage(raw, number, credential)
                state = next; pending[number] = offset; frames++
                if (dbSize > 0) { committed.putAll(pending); pending.clear(); lastSize = dbSize; commits++ }
            }
            if (pending.isNotEmpty()) tail = true
            RandomAccessFile(output, "rw").use { target ->
                for ((number, offset) in committed) {
                    checkCancelled(cancelled)
                    if (number > lastSize) continue
                    source.seek(offset)
                    val raw = ByteArray(size).also(source::readFully)
                    target.seek((number - 1L) * size); target.write(decodePage(raw, number, credential))
                }
                if (lastSize > 0) target.setLength(lastSize.toLong() * size)
            }
        }
        return WalResult(frames, commits, committed.size, tail)
    }
    private fun java.io.InputStream.readNBytesCompat(size: Int): ByteArray {
        val out = ByteArray(size); var offset = 0
        while (offset < size) { val n = read(out, offset, size - offset); if (n < 0) break; offset += n }
        return if (offset == size) out else out.copyOf(offset)
    }
}
