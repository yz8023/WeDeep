package com.zeroui.template.wechat

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import app.wedeep.core.crypto.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.*

data class DraftArtifact(val directory: File, val plain: File, val encrypted: File, val manifest: File,
    val revision: Long, val messages: Long)

/** Offline artifact only. No live source path, RootChannel, or writeback action is reachable here. */
internal class DraftArtifactBuilder(private val hub: WeChatHub) {
    private val ws get()=hub.workspace
    private val audit=setOf("__wd_meta","__wd_ops","__wd_changes","__wd_summary")
    private fun scalar(db:SQLiteDatabase,sql:String)=db.rawQuery(sql,null).use { check(it.moveToFirst()); it.getString(0) }
    private fun hash(file:File, guard:()->Unit):String {
        val md=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val b=ByteArray(1024*1024); while(true) { guard(); val n=input.read(b); if(n<0) break; md.update(b,0,n) } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun schema(db:SQLiteDatabase):List<String> = db.rawQuery("SELECT type,name,tbl_name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name",null).use { c ->
        buildList { while(c.moveToNext()) if(c.getString(2) !in audit) add((0..3).joinToString("\u0000") { if(c.isNull(it)) "<NULL>" else c.getString(it) }) }
    }
    private fun tables(db:SQLiteDatabase):List<String> = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name",null).use { c -> buildList { while(c.moveToNext()) if(c.getString(0) !in audit) add(c.getString(0)) } }
    private fun quote(name:String)="\""+name.replace("\"","\"\"")+"\""
    private fun tableHash(db:SQLiteDatabase,table:String,order:String,guard:()->Unit):String {
        val md=MessageDigest.getInstance("SHA-256"); var rows=0
        db.rawQuery("SELECT * FROM ${quote(table)} ORDER BY ${quote(order)}",null).use { c -> while(c.moveToNext()) {
            if(rows++%128==0) guard()
            for(i in 0 until c.columnCount) {
                val type=c.getType(i); val data=when(type) { Cursor.FIELD_TYPE_NULL -> byteArrayOf(); Cursor.FIELD_TYPE_BLOB -> c.getBlob(i); else -> c.getString(i).toByteArray(Charsets.UTF_8) }
                md.update("$i:$type:${data.size}:".toByteArray()); md.update(data)
            }
        } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    /** Includes implicit rowid where accessible, otherwise orders WITHOUT ROWID by the full row. */
    private fun fullTableHash(db:SQLiteDatabase,table:String,guard:()->Unit):String {
        val columns=db.rawQuery("PRAGMA table_info(${quote(table)})",null).use { c -> buildList { while(c.moveToNext()) add(c.getString(1)) } }
        val definition=db.rawQuery("SELECT sql FROM sqlite_master WHERE name=?",arrayOf(table)).use { c -> check(c.moveToFirst()); c.getString(0).orEmpty() }
        val rowid=if(definition.contains("WITHOUT ROWID",true)) null else listOf("rowid","_rowid_","oid").firstOrNull { candidate -> columns.none { it.equals(candidate,true) } }
        val select=if(rowid!=null) "${quote(rowid)},*" else "*"
        val order=if(rowid!=null) quote(rowid) else columns.joinToString(",",transform=::quote)
        val md=MessageDigest.getInstance("SHA-256"); var rows=0L
        db.rawQuery("SELECT $select FROM ${quote(table)} ORDER BY $order",null).use { c -> while(c.moveToNext()) {
            if(rows++%128==0L) guard()
            md.update("ROW:".toByteArray())
            for(i in 0 until c.columnCount) {
                val type=c.getType(i); val bytes=when(type) { Cursor.FIELD_TYPE_NULL -> byteArrayOf(); Cursor.FIELD_TYPE_BLOB -> c.getBlob(i); else -> c.getString(i).toByteArray(Charsets.UTF_8) }
                md.update("$i:$type:${bytes.size}:".toByteArray()); md.update(bytes)
            }
        } }
        md.update("ROWS:$rows".toByteArray())
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun durable(file:File,text:String) { file.outputStream().use { it.write(text.toByteArray()); it.fd.sync() } }
    fun build(account:String,draftDb:SQLiteDatabase,draft:File,cancelled:()->Boolean,progress:(String,Long,Long)->Unit):DraftArtifact {
        val epoch=hub.revision.value
        fun guard() {
            if(cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("Artifact cancelled")
            check(hub.current.value==account && hub.revision.value==epoch && !hub.prepareState.value.running) { "Account context changed" }
        }
        guard()
        val meta=checkNotNull(ws.readMeta(account)) { "Account metadata missing" }
        val raw=ws.rawDb(account); check(raw.isFile) { "Verified encrypted snapshot required" }
        val accountHash=meta.accountHash.ifBlank { account }
        val candidates=CredentialDiscovery.discover(ws.prefsDir(account),ws.keyInfo(account),accountHash,
            meta.uin.takeIf { it.isNotEmpty() },meta.imei.takeIf { it.isNotEmpty() })
        progress("KEY_VALIDATION",0,1)
        val credential=DatabaseCipher.probe(raw,candidates,accountHash) { guard(); false }
        check(credential.pageSize==meta.pageSize && credential.profile.name.equals(meta.profile,true)) { "Snapshot profile mismatch" }
        val salt=raw.inputStream().use { input -> ByteArray(16).also { check(input.read(it)==16) } }
        check(salt.joinToString("") { "%02x".format(it.toInt() and 255) }==meta.salt) { "Snapshot salt changed" }
        check(scalar(draftDb,"PRAGMA journal_mode=DELETE").equals("delete",true)) { "Standalone draft required" }
        check(!File(draft.path+"-wal").let { it.isFile && it.length()>0 }) { "Draft WAL present" }
        val revision=scalar(draftDb,"SELECT revision FROM __wd_meta").toLong()
        check(ws.dir(account).usableSpace>draft.length()*5+64L*1024*1024) { "Insufficient artifact space" }
        val parent=File(ws.dir(account),"editing/artifacts").apply { check(mkdirs() || isDirectory) }
        val token=UUID.randomUUID().toString(); val pending=File(parent,".$token.pending")
        val ready=File(parent,token); check(pending.mkdir() && !ready.exists())
        val clean=File(pending,"clean.db"); val encrypted=File(pending,"encrypted.db"); val decoded=File(pending,"roundtrip.db")
        var published=false
        try {
            durable(File(pending,"STATE"),"COPYING\n")
            val draftHash=hash(draft,::guard); val baselineHash=hash(ws.plain(account),::guard)
            val rawHash=hash(raw,::guard)
            val draftSchema=schema(draftDb)
            val draftTables=tables(draftDb).filter { it!="sqlite_sequence" }
            val counts=draftTables.associateWith { scalar(draftDb,"SELECT count(*) FROM ${quote(it)}").toLong() }
            check(scalar(draftDb,"SELECT count(*) FROM sqlite_master WHERE sql LIKE 'CREATE VIRTUAL TABLE%'")=="0") { "Virtual-table artifact export pending compatibility review" }
            val allHashes=draftTables.associateWith { name -> progress("SOURCE_TABLES",draftTables.indexOf(name).toLong(),draftTables.size.toLong()); fullTableHash(draftDb,name,::guard) }
            val messageHash=tableHash(draftDb,"message","msgId",::guard)
            val hasSummary="rconversation" in draftTables
            val summaryHash=if(hasSummary) tableHash(draftDb,"rconversation","username",::guard) else ""
            progress("COPYING",0,draft.length())
            draft.inputStream().use { input -> clean.outputStream().use { out ->
                val b=ByteArray(1024*1024); var done=0L
                while(true) { guard(); val n=input.read(b); if(n<0) break; out.write(b,0,n); done+=n; progress("COPYING",done,draft.length()) }; out.fd.sync()
            } }
            check(hash(clean,::guard)==draftHash && hash(draft,::guard)==draftHash) { "Draft changed during capture" }
            durable(File(pending,"STATE"),"SANITIZING\n"); progress("SANITIZING",0,1)
            SQLiteDatabase.openDatabase(ws.plain(account).path,null,SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { baseline ->
                check(schema(baseline)==draftSchema) { "Draft application schema differs from baseline" }
                val baselineSequence=scalar(baseline,"SELECT count(*) FROM sqlite_master WHERE name='sqlite_sequence'")=="1"
                SQLiteDatabase.openDatabase(clean.path,null,SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
                    check(scalar(db,"PRAGMA journal_mode=DELETE").equals("delete",true))
                    db.execSQL("PRAGMA synchronous=FULL"); check(scalar(db,"PRAGMA secure_delete=ON")=="1")
                    db.beginTransaction()
                    try { for(name in audit) { guard(); db.execSQL("DROP TABLE ${quote(name)}") }; db.setTransactionSuccessful() } finally { db.endTransaction() }
                    guard(); db.execSQL("PRAGMA page_size=${credential.pageSize}"); db.execSQL("VACUUM"); guard()
                    check(scalar(db,"PRAGMA page_size").toInt()==credential.pageSize) { "Sanitized page size changed" }
                    check(scalar(db,"PRAGMA integrity_check")=="ok") { "Sanitized integrity failure" }
                    check(schema(db)==schema(baseline)) { "Sanitized schema mismatch" }
                    val cleanTables=tables(db)
                    check(cleanTables.toSet()==tables(baseline).toSet()) { "Sanitized table set mismatch" }
                    check(baselineSequence || "sqlite_sequence" !in cleanTables) { "Audit sequence residue" }
                    check(scalar(db,"PRAGMA freelist_count")=="0") { "Sanitized free pages remain" }
                    for((name,count) in counts) { guard(); check(scalar(db,"SELECT count(*) FROM ${quote(name)}").toLong()==count) { "Table count mismatch" } }
                    for((name,expected) in allHashes) {
                        progress("VERIFY_TABLES",draftTables.indexOf(name).toLong(),draftTables.size.toLong())
                        check(fullTableHash(db,name,::guard)==expected) { "Application values or implicit rowid changed in sanitized table" }
                    }
                    check(tableHash(db,"message","msgId",::guard)==messageHash) { "Message values changed" }
                    if(hasSummary) check(tableHash(db,"rconversation","username",::guard)==summaryHash) { "Summary values changed" }
                    check(scalar(db,"PRAGMA user_version")==scalar(baseline,"PRAGMA user_version") && scalar(db,"PRAGMA application_id")==scalar(baseline,"PRAGMA application_id")) { "Database metadata mismatch" }
                }
            }
            clean.inputStream().use { input -> val h=ByteArray(24); check(input.read(h)==24); check((h[20].toInt() and 255)==credential.profile.reserve) { "Reserved-byte layout changed" } }
            val cleanHash=hash(clean,::guard)
            durable(File(pending,"STATE"),"ENCRYPTING\n"); progress("ENCRYPTING",0,clean.length()/credential.pageSize)
            val pages=DatabaseCipher.encrypt(clean,encrypted,credential,salt,{ guard(); false }) { a,b -> progress("ENCRYPTING",a,b) }
            durable(File(pending,"STATE"),"ROUNDTRIP\n"); progress("ROUNDTRIP",0,pages)
            DatabaseCipher.decrypt(encrypted,null,decoded,credential,{ guard(); false }) { a,b -> progress("ROUNDTRIP",a,b) }
            check(hash(decoded,::guard)==cleanHash) { "Encrypted roundtrip mismatch" }
            check(hash(draft,::guard)==draftHash && hash(ws.plain(account),::guard)==baselineHash && hash(raw,::guard)==rawHash && scalar(draftDb,"SELECT revision FROM __wd_meta").toLong()==revision) { "Source changed during export" }
            check(decoded.delete())
            val manifest=buildJsonObject {
                put("status","READY_OFFLINE"); put("revision",revision); put("profile",credential.profile.name.lowercase()); put("page_size",credential.pageSize); put("reserved_bytes",credential.profile.reserve)
                put("pages",pages); put("messages",counts["message"] ?: 0); put("application_tables",draftTables.size)
                put("draft_sha256",draftHash); put("clean_sha256",cleanHash); put("encrypted_sha256",hash(encrypted,::guard))
                put("message_values_sha256",messageHash); put("summary_values_sha256",summaryHash)
                put("all_tables_values_and_rowids_verified",true); put("audit_removed",true); put("freelist_pages",0); put("roundtrip_equal",true); put("live_writeback",false)
            }
            durable(File(pending,"manifest.json"),manifest.toString()+"\n"); guard()
            durable(File(pending,"STATE"),"READY_OFFLINE\n")
            check(pending.renameTo(ready)) { "Artifact promotion failed" }; published=true
            return DraftArtifact(ready,File(ready,"clean.db"),File(ready,"encrypted.db"),File(ready,"manifest.json"),revision,counts["message"] ?: 0)
        } finally { if(!published) pending.deleteRecursively() }
    }
}
