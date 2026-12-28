package com.zeroui.template.wechat

import android.content.ContentResolver
import android.net.Uri
import app.wedeep.core.crypto.CredentialDiscovery
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

private val HashRegex = Regex("^[0-9a-f]{32}$")
private const val WeChatPackage = "com.tencent.mm"
private const val MaxSessionJsonBytes = 512L * 1024 * 1024

/** True when the first non-blank bytes of [head] open a JSON object (a BOM is ignored). */
fun isSessionJsonHead(head: ByteArray, n: Int): Boolean {
    val text = String(head, 0, n, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    return text.startsWith("{")
}

fun isAccountHash(name: String) = HashRegex.matches(name)

/** Reads the private WeChat directory through `su`. */
/** Shell access to the WeChat data directory. */
interface WeChatShell {
    /** Runs [script]; returns the exit code and stdout with stderr. */
    fun exec(script: String): Pair<Int, String>

    /** Copies the file at [remote] to [local]; false when it cannot be read. */
    fun copy(remote: String, local: File): Boolean

    /** Directory of account [hash]. */
    fun accountDir(hash: String): String

    /** True when the WeChat data directory is reachable. */
    fun canReachWeChat(): Boolean
}

/** One identity across discovery, backups, database and media paths. */
data class RootAccount(val androidUserId: Int, val packageName: String, val accountHash: String, val rootPath: String) {
    val id: String get() = "u${androidUserId}_${packageName}_$accountHash"
}

open class RootChannel : WeChatShell {
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    private fun output(command: String): Pair<Int, String> = runCatching {
        val argv = if (android.os.Process.myUid() == 0) listOf("sh", "-c", command) else listOf("su", "-c", command)
        val p = ProcessBuilder(argv).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor() to out
    }.getOrElse { -1 to "Root operation failed" }

    /** Package root found by the most recent discovery, keyed by account id. */
    private val discoveredRoots = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Working shell mode: 0 = nsenter init namespace, 1 = su --mount-master, 2 = plain su/sh. */
    @Volatile private var commandMode: Int = -1

    private fun runArgv(argv: List<String>): Pair<Int, String> = runCatching {
        val p = ProcessBuilder(argv).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor() to out
    }.getOrElse { -1 to "Root operation failed" }

    private fun shellArgv(script: String, mode: Int): List<String> {
        val root = android.os.Process.myUid() == 0
        return when (mode) {
            0 -> (if (root) listOf("sh") else listOf("su")) + listOf("-c", "nsenter -t 1 -m -- sh -c ${quote(script)}")
            1 -> listOf("su", "--mount-master", "-c", script)
            else -> if (root) listOf("sh", "-c", script) else listOf("su", "-c", script)
        }
    }

    private fun commandArgv(command: String, mode: Int): List<String> {
        val root = android.os.Process.myUid() == 0
        return when (mode) {
            0 -> (if (root) listOf("sh") else listOf("su")) + listOf("-c", "nsenter -t 1 -m -- $command")
            1 -> listOf("su", "--mount-master", "-c", command)
            else -> if (root) listOf("sh", "-c", command) else listOf("su", "-c", command)
        }
    }

    private fun modes(): List<Int> {
        val preferred = commandMode
        return if (preferred in 0..2) listOf(preferred, 0, 1, 2).distinct() else listOf(0, 1, 2)
    }

    /**
     * The init mount namespace is required on this ROM, so nsenter is tried
     * first. Devices without nsenter fall back to `su --mount-master` and
     * then plain su, mirroring the reference build's root candidates.
     */
    override fun exec(script: String): Pair<Int, String> {
        var last: Pair<Int, String> = -1 to "Root operation failed"
        for (mode in modes()) {
            last = runArgv(shellArgv(script, mode))
            if (last.first == 0) {
                commandMode = mode
                return last
            }
        }
        return last
    }
    fun isAvailable(): Boolean = output("id").let { it.first == 0 && it.second.contains("uid=0") }

    fun discoverInstances(): List<Pair<Int, Boolean>> {
        val users = exec("pm list users").second.let { text ->
            Regex("UserInfo\\{([0-9]+):").findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        }.distinct()
        return users.map { user ->
            user to exec("pm list packages --user $user com.tencent.mm").second.lineSequence().any { it.trim() == "package:com.tencent.mm" }
        }
    }
    fun discoverAccounts(): List<RootAccount> {
        val byInstances = discoverInstances().filter { it.second }.flatMap { (user, _) ->
            val root = "/data/user/$user/com.tencent.mm"
            val (code, text) = exec("find ${quote("$root/MicroMsg")} -mindepth 2 -maxdepth 2 -name EnMicroMsg.db -type f")
            if (code != 0) emptyList() else text.lines().mapNotNull { path ->
                val hash = path.substringBeforeLast('/').substringAfterLast('/')
                if (isAccountHash(hash)) RootAccount(user, "com.tencent.mm", hash, root) else null
            }
        }
        // When `pm list` is unavailable or empty, enumerate the package roots
        // directly, as the reference build does.
        val all = (byInstances + if (byInstances.isEmpty()) discoverAccountsDirect() else emptyList())
            .distinctBy { it.id }
        all.forEach { discoveredRoots[it.id] = it.rootPath }
        return all
    }

    /** Reference-style discovery: probe package roots and list the account databases under MicroMsg. */
    private fun discoverAccountsDirect(): List<RootAccount> {
        val candidates = listOf(
            listOf("--mount-master") to "/data/data/com.tencent.mm",
            emptyList<String>() to "/data_mirror/data_ce/null/0/com.tencent.mm",
            emptyList<String>() to "/data/data/com.tencent.mm",
            emptyList<String>() to "/data/user_de/0/com.tencent.mm",
        )
        for ((options, base) in candidates) {
            val (code, text) = suRun("cd ${quote("$base/MicroMsg")} && ls -d */EnMicroMsg.db 2>/dev/null", options)
            if (code != 0) continue
            val accounts = text.lines().mapNotNull { line ->
                val hash = line.trim().removeSuffix("/EnMicroMsg.db").substringAfterLast('/')
                if (isAccountHash(hash)) RootAccount(0, "com.tencent.mm", hash, base) else null
            }.distinctBy { it.id }
            if (accounts.isNotEmpty()) return accounts
        }
        return emptyList()
    }

    private fun suRun(command: String, options: List<String>): Pair<Int, String> = runCatching {
        val p = ProcessBuilder(listOf("su") + options + listOf("-c", command)).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor() to out
    }.getOrElse { -1 to "" }

    open fun identity(id: String): RootAccount {
        val match = Regex("^u([0-9]+)_com\\.tencent\\.mm_([0-9a-f]{32})$").matchEntire(id)
        if (match != null) {
            val user = match.groupValues[1].toInt()
            val rootPath = discoveredRoots[id] ?: "/data/user/$user/com.tencent.mm"
            return RootAccount(user, "com.tencent.mm", match.groupValues[2], rootPath)
        }
        // Legacy IDs are explicitly main-user identities, never “last account”.
        require(isAccountHash(id)) { "Invalid account identity" }
        val rootPath = discoveredRoots["u0_com.tencent.mm_$id"] ?: discoveredRoots[id] ?: "/data/user/0/com.tencent.mm"
        return RootAccount(0, "com.tencent.mm", id, rootPath)
    }
    override fun accountDir(hash: String): String = identity(hash).let { "${it.rootPath}/MicroMsg/${it.accountHash}" }
    override fun canReachWeChat(): Boolean = discoverInstances().any { it.second }
    fun listAccounts(): List<String> = discoverAccounts().map { it.id }
    /**
     * Lists every live account database directory.
     *
     * Do not use preference/UIN matching as a discovery filter: WeChat may keep
     * credentials in a different preference file or expose more than one account
     * database while only one account is currently active. Filtering here made
     * the UI silently hide valid accounts and could leave a stale 225-byte cache
     * selected. Credential matching belongs to the prepare/decrypt step, where
     * the result can be reported per account.
     */
    fun listAccountsWithDatabase(): List<String> = discoverAccounts().map { it.id }

    override fun copy(remote: String, local: File): Boolean = runCatching {
        check(local.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "Media cache directory creation failed" }
        val pending = File(local.parentFile, local.name + ".pending-" + java.util.UUID.randomUUID())
        try {
            var done = false
            for (mode in modes()) {
                if (done) break
                pending.delete()
                val p = ProcessBuilder(commandArgv("cat ${quote(remote)}", mode)).redirectErrorStream(false).start()
                try {
                    pending.outputStream().use { target -> p.inputStream.copyTo(target); target.fd.sync() }
                    p.errorStream.readBytes()
                    if (p.waitFor() == 0 && pending.length() > 0 && pending.renameTo(local)) {
                        commandMode = mode
                        done = true
                    }
                } finally { p.destroy() }
            }
            done
        } finally { pending.delete() }
    }.getOrDefault(false)

    /** Writes [local] to [remote] through root; true only when a command exits 0. */
    fun push(local: File, remote: String): Boolean {
        if (!local.isFile) return false
        for (mode in modes()) {
            val ok = runCatching {
                val p = ProcessBuilder(commandArgv("cat > ${quote(remote)}", mode)).redirectErrorStream(false).start()
                try {
                    local.inputStream().use { input -> p.outputStream.use { output -> input.copyTo(output) } }
                    p.errorStream.readBytes()
                    p.waitFor() == 0
                } finally { p.destroy() }
            }.getOrDefault(false)
            if (ok) {
                commandMode = mode
                return true
            }
        }
        return false
    }

    fun mediaRemote(hash: String, relative: String): String {
        require(relative.isNotEmpty() && !relative.startsWith('/') && relative.split('/').none { it == ".." })
        return "${accountDir(hash)}/$relative"
    }
    fun listMedia(hash: String, relativeDir: String): List<String> =
        exec("ls ${quote(mediaRemote(hash, relativeDir))}").let { if (it.first == 0) it.second.lines().filter(String::isNotBlank) else emptyList() }

    /** Metadata only. Credentials are captured together with the consistent database snapshot. */
    fun pullCredentials(hash: String, ws: Workspace) {
        val account = identity(hash)
        ws.writeMeta((ws.readMeta(hash) ?: AccountMeta(hash)).copy(accountHash = account.accountHash,
            androidUserId = account.androidUserId, packageName = account.packageName,
            sourceRoot = account.rootPath, source = Source.Root.name))
    }

    /**
     * Pulls only the small credential files into the workspace layout the
     * decrypt step reads. Failures are ignored per file, as in the reference
     * build; matching and key validation happen later.
     */
    fun pullCredentialsFiles(id: String, ws: Workspace) {
        val account = identity(id)
        val prefs = ws.prefsDir(id).apply { mkdirs() }
        for (name in listOf("system_config_prefs.xml", "auth_info_key_prefs.xml")) {
            copy("${account.rootPath}/shared_prefs/$name", File(prefs, name))
        }
        copy("${account.rootPath}/files/KeyInfo.bin", ws.keyInfo(id))
        copy("${account.rootPath}/shared_prefs/com.tencent.mm_preferences.xml", ws.profilePrefs(id))
    }

    /** True when the pulled credential files resolve to this account directory. */
    fun credentialsMatch(id: String, ws: Workspace): Boolean = runCatching {
        CredentialDiscovery.discover(ws.prefsDir(id), ws.keyInfo(id), identity(id).accountHash)
            .uins.any { it.accountMatched }
    }.getOrDefault(false)

    /**
     * Streams the live database (and WAL, best effort) out through root —
     * no force-stop, no hashes, no isolated restore; mirroring the reference
     * build's pull. The decrypt step validates the copied snapshot.
     * Meta is written only after the database copy succeeds.
     */
    fun pullDatabaseDirect(id: String, ws: Workspace): Boolean {
        val account = identity(id)
        ws.rawWal(id).delete()
        if (!copy("${accountDir(id)}/EnMicroMsg.db", ws.rawDb(id))) return false
        copy("${accountDir(id)}/EnMicroMsg.db-wal", ws.rawWal(id))
        ws.writeMeta((ws.readMeta(id) ?: AccountMeta(id)).copy(
            source = Source.Root.name, accountHash = account.accountHash,
            androidUserId = account.androidUserId, packageName = account.packageName,
            sourceRoot = account.rootPath))
        return true
    }

    @Synchronized fun pullDatabase(hash: String, ws: Workspace): Boolean {
        pullCredentialsFiles(hash, ws)
        return pullDatabaseDirect(hash, ws)
    }
    fun pull(hash: String, ws: Workspace): Boolean = pullDatabase(hash, ws)
}

/** Result of importing a package. */
data class ImportResult(val accounts: List<String>, val files: Int)

/** Each import is transactional and receives a new namespace, including bare databases.
 * Android-user/root prefixes scope credentials; identical hashes in distinct roots stay distinct.
 */
class ImportChannel(private val resolver: ContentResolver?, private val ws: Workspace) {
    fun import(uri: Uri, onFile: (String) -> Unit = {}): ImportResult =
        (resolver?.openInputStream(uri) ?: error("Input stream unavailable")).use { importStream(it, onFile) }

    /** Also used by bounded offline fixtures, never by a live WeChat writer. */
    @Synchronized fun importStream(input: InputStream, onFile: (String) -> Unit = {}): ImportResult {
        val token = java.util.UUID.randomUUID().toString().replace("-", "")
        val stage = File(ws.root, "_import-$token").apply { check(mkdirs()) }
        val published = mutableListOf<File>()
        try {
            val result = input.buffered().use { stream ->
                stream.mark(65536)
                val head = ByteArray(65536); val n = stream.read(head); stream.reset()
                val magic = head.copyOf(minOf(4, maxOf(n, 0)))
                if (isSessionJsonHead(head, maxOf(n, 0)))
                    importSessionJson(stream, stage, token)
                else if (magic.size == 4 && magic[0] == 80.toByte() && magic[1] == 75.toByte())
                    unpack(stream, stage, token, onFile)
                else {
                    val id = "import_${token}_manual"
                    val target = File(stage, "$id/raw/EnMicroMsg.db").apply { parentFile.mkdirs() }
                    copyBounded(stream, target)
                    require(target.length() >= 1024) { "Database too small" }
                    ImportResult(listOf(id), 1)
                }
            }
            require(result.accounts.isNotEmpty()) { "No database in import" }
            for (id in result.accounts) {
                val account = File(stage, id)
                val hash = id.substringAfterLast('_').takeIf(::isAccountHash).orEmpty()
                File(account, "meta.json").writeText(kotlinx.serialization.json.Json.encodeToString(AccountMeta.serializer(),
                    AccountMeta(id, source = Source.Import.name, accountHash = hash)))
                val destination = ws.dir(id)
                check(!destination.exists() && account.renameTo(destination)) { "Import promotion failed" }
                published += destination
            }
            return result
        } catch (e: Exception) {
            published.forEach { it.deleteRecursively() }
            throw e
        } finally { stage.deleteRecursively() }
    }

    /** A conversation exported by WeDeep: a plain database with no WeChat key or encryption step. */
    private fun importSessionJson(input: InputStream, stage: File, token: String): ImportResult {
        val bytes = input.readBytes()
        require(bytes.size <= MaxSessionJsonBytes) { "Conversation file too large" }
        val session = parseSessionJson(String(bytes, Charsets.UTF_8))
        val id = "import_${token}_json"
        val target = File(stage, "$id/plain.db").apply { parentFile.mkdirs() }
        writeSessionDb(target, session)
        return ImportResult(listOf(id), 1)
    }

    private fun copyBounded(input: InputStream, target: File) {
        target.parentFile.mkdirs()
        target.outputStream().use { output ->
            val buffer = ByteArray(65536); var bytes = 0L
            while (true) {
                if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
                val n = input.read(buffer); if (n < 0) break
                bytes += n
                require(bytes <= 8L * 1024 * 1024 * 1024) { "Import entry exceeds 8 GiB" }
                check(target.parentFile.usableSpace > n + 16L * 1024 * 1024) { "Insufficient space" }
                output.write(buffer, 0, n)
            }
        }
    }

    private fun unpack(input: InputStream, stage: File, token: String, onFile: (String) -> Unit): ImportResult {
        data class Account(val scope: String, val hash: String, val id: String)
        val accounts = linkedMapOf<String, Account>()
        val credentials = linkedMapOf<Pair<String, String>, File>()
        val seen = hashSetOf<String>()
        var count = 0; var entries = 0; var total = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= 100000) { "Too many ZIP entries" }
                if (entry.isDirectory) continue
                val path = entry.name.replace('\\', '/')
                require(!path.startsWith('/') && !path.contains('\u0000') && !path.contains('\n') && !path.contains('\r')) { "Invalid ZIP path" }
                val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
                require(parts.isNotEmpty() && parts.none { it == ".." }) { "ZIP path traversal" }
                val normalized = parts.joinToString("/")
                require(seen.add(normalized)) { "Duplicate ZIP entry" }
                val name = parts.last()
                val mm = parts.indexOfLast { it == "MicroMsg" }
                val hashAt = if (mm >= 0 && parts.getOrNull(mm + 1)?.let(::isAccountHash) == true) mm + 1
                    else parts.indexOfFirst(::isAccountHash)
                val target: File? = if (hashAt >= 0 && hashAt < parts.lastIndex) {
                    val scope = if (hashAt > 0 && parts[hashAt-1] == "MicroMsg") parts.take(hashAt-1).joinToString("/")
                        else parts.take(hashAt).joinToString("/")
                    val hash = parts[hashAt]
                    val key = "$scope/$hash"
                    val account = accounts.getOrPut(key) { Account(scope, hash, "import_${token}_${accounts.size}_$hash") }
                    val rel = parts.drop(hashAt+1).joinToString("/")
                    when {
                        rel in listOf("EnMicroMsg.db", "EnMicroMsg.db-wal", "EnMicroMsg.db-shm", "EnMicroMsg.db-journal") -> File(stage, "${account.id}/raw/$rel")
                        listOf("image2/", "voice2/", "video/", "avatar/").any { rel.startsWith(it) } -> File(stage, "${account.id}/media/$rel")
                        else -> null
                    }
                } else when {
                    name == "EnMicroMsg.db" || name == "EnMicroMsg.db-wal" || name == "EnMicroMsg.db-shm" || name == "EnMicroMsg.db-journal" -> {
                        val scope = parts.dropLast(1).joinToString("/")
                        val a = accounts.getOrPut("$scope/manual") { Account(scope, "", "import_${token}_${accounts.size}_manual") }
                        File(stage, "${a.id}/raw/$name")
                    }
                    (name == "KeyInfo.bin" && parts.dropLast(1).lastOrNull() == "files") ||
                        (name.endsWith(".xml") && parts.dropLast(1).lastOrNull() == "shared_prefs") -> {
                        val scope = parts.dropLast(2).joinToString("/")
                        val relative = if (name == "KeyInfo.bin") "KeyInfo.bin" else "prefs/$name"
                        File(stage, "_credentials/${credentials.size}").also { credentials[scope to relative] = it }
                    }
                    else -> null
                }
                if (target == null) continue
                copyBounded(zip, target)
                total += target.length(); require(total <= 16L * 1024 * 1024 * 1024) { "Import exceeds 16 GiB" }
                count++; onFile(entry.name)
            }
        }
        for (account in accounts.values) {
            require(File(stage, "${account.id}/raw/EnMicroMsg.db").length() >= 1024) { "Missing database for imported account" }
            credentials.filterKeys { it.first == account.scope }.forEach { (key, file) ->
                file.copyTo(File(stage, "${account.id}/raw/${key.second}").apply { parentFile.mkdirs() })
            }
        }
        return ImportResult(accounts.values.map { it.id }, count)
    }
}
