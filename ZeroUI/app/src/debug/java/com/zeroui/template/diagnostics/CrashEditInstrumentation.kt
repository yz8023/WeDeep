package com.zeroui.template.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Process
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import app.wedeep.core.model.TimeAdjustment
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.*

/** Debug-only external SIGKILL test. No runtime mutation hooks or existing account data. */
class CrashEditInstrumentation : Instrumentation() {
    private var phase=""
    private var run=""
    override fun onCreate(arguments: Bundle?) { phase=arguments?.getString("phase").orEmpty(); run=arguments?.getString("run").orEmpty(); require(run.matches(Regex("[0-9]*"))); start() }
    private fun durable(file: File, text: String) { file.outputStream().use { it.write(text.toByteArray()); it.fd.sync() } }
    private fun fileHash(file: File): String {
        val md=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buf=ByteArray(65536); while(true) { val n=input.read(buf); if(n<0) break; md.update(buf,0,n) } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun tableHash(db: SQLiteDatabase, table: String, order: String): String {
        val md=MessageDigest.getInstance("SHA-256")
        db.rawQuery("SELECT * FROM $table ORDER BY $order",null).use { c -> while(c.moveToNext()) for(i in 0 until c.columnCount) {
            val t=c.getType(i); val bytes=when(t) { Cursor.FIELD_TYPE_NULL -> byteArrayOf(); Cursor.FIELD_TYPE_BLOB -> c.getBlob(i); else -> c.getString(i).toByteArray() }
            md.update("$i:$t:${bytes.size}:".toByteArray()); md.update(bytes)
        } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    override fun onStart() {
        val hub=(targetContext.applicationContext as ZeroApp).container.wechat
        val ws=hub.workspace; val repo=hub.editorRepo
        val stateFile=File(ws.base,"crash-review-state.json")
        val ready=File(ws.base,"crash-review-$run-$phase-ready.json")
        val report=File(ws.base,"crash-review-$phase.json")
        val result=Bundle()
        fun scalar(db: SQLiteDatabase,sql:String)=db.rawQuery(sql,null).use { check(it.moveToFirst()); it.getString(0) }
        fun park(point:String, checks:Int) {
            durable(ready,buildJsonObject { put("phase",phase); put("point",point); put("pid",Process.myPid()); put("guard_calls",checks); put("synthetic_only",true) }.toString())
            while(true) Thread.sleep(1000)
        }
        try {
            if(phase=="setup") {
                check(!stateFile.exists()) { "Previous crash fixture retained; inspect before a new run" }
                val old=hub.current.value
                val id="edit_crash_fixture_${java.util.UUID.randomUUID().toString().replace("-","")}"
                ws.dir(id).mkdirs()
                SQLiteDatabase.openOrCreateDatabase(ws.plain(id),null).use { d ->
                    d.execSQL("CREATE TABLE message(msgId INTEGER PRIMARY KEY,type INTEGER,createTime INTEGER,talker TEXT,content TEXT,payload BLOB)")
                    d.execSQL("CREATE TABLE rconversation(username TEXT PRIMARY KEY,conversationTime INTEGER,content TEXT,flag INTEGER)")
                    d.beginTransaction()
                    try { d.compileStatement("INSERT INTO message VALUES(?,1,?,'fixture','synthetic only',zeroblob(2400))").use { s ->
                        for(i in 1..1024) { s.bindLong(1,i.toLong()); s.bindLong(2,i*1000L); s.executeInsert() }
                    }; d.execSQL("INSERT INTO rconversation VALUES('fixture',1024000,'unchanged summary',123)"); d.setTransactionSuccessful() } finally { d.endTransaction() }
                }
                ws.writeMeta(AccountMeta(id,decryptedAt=1,messageCount=1024)); hub.select(id)
                repo.rows(id,EditScope(),1)
                val state=SQLiteDatabase.openDatabase(ws.plain(id).path,null,SQLiteDatabase.OPEN_READONLY).use { d -> buildJsonObject {
                    put("id",id); put("old",old?.let(::JsonPrimitive) ?: JsonNull); put("baseline_sha256",fileHash(ws.plain(id)))
                    put("messages",tableHash(d,"message","msgId")); put("summaries",tableHash(d,"rconversation","username"))
                } }
                durable(stateFile,state.toString()); hub.select(old)
            } else {
                val state=Json.parseToJsonElement(stateFile.readText()).jsonObject
                val id=state.getValue("id").jsonPrimitive.content
                require(id.startsWith("edit_crash_fixture_")); hub.select(id)
                val old=state["old"]?.takeUnless { it==JsonNull }?.jsonPrimitive?.content
                when(phase) {
                    "apply_mid", "apply_late", "apply_commit" -> {
                        val preview=repo.preview(id,EditScope(),TimeAdjustment(seconds=7),"UTC")
                        var calls=0
                        repo.apply(preview) {
                            calls++
                            if((phase=="apply_mid" && calls==770) || (phase=="apply_late" && calls==1026)) park("inside_apply_transaction",calls)
                            false
                        }
                        check(phase=="apply_commit"); park("after_apply_commit",calls)
                    }
                    "restore_mid", "restore_commit" -> {
                        var calls=0
                        repo.restore(id,cancelled={ calls++; if(phase=="restore_mid" && calls==770) park("inside_restore_transaction",calls); false })
                        check(phase=="restore_commit"); park("after_restore_commit",calls)
                    }
                    "baseline", "edited", "edited_after_restore_kill", "restored" -> {
                        // Repository opens read-write first: a hot rollback journal may require recovery.
                        val history=repo.history(id)
                        SQLiteDatabase.openDatabase(repo.draftFile(id).path,null,SQLiteDatabase.OPEN_READWRITE).use { d ->
                            check(scalar(d,"PRAGMA integrity_check")=="ok")
                            val restored=phase=="restored"; val edited=phase.startsWith("edited")
                            check(scalar(d,"SELECT count(*) FROM message WHERE createTime != msgId*1000 + ${if(edited) 7000 else 0}")=="0")
                            check(scalar(d,"SELECT conversationTime FROM rconversation")==if(edited) "1031000" else "1024000")
                            check(scalar(d,"SELECT revision FROM __wd_meta")==if(restored) "2" else if(edited) "1" else "0")
                            check(history.size==if(restored) 2 else if(edited) 1 else 0)
                            check(scalar(d,"SELECT count(*) FROM __wd_changes")==if(restored) "2048" else if(edited) "1024" else "0")
                            check(scalar(d,"SELECT count(*) FROM __wd_summary")==if(restored) "2" else if(edited) "1" else "0")
                            if(!edited) {
                                check(tableHash(d,"message","msgId")==state.getValue("messages").jsonPrimitive.content)
                                check(tableHash(d,"rconversation","username")==state.getValue("summaries").jsonPrimitive.content)
                            }
                            if(restored) check(scalar(d,"SELECT count(*) FROM __wd_changes WHERE reverted=1")=="1024")
                        }
                        check(fileHash(ws.plain(id))==state.getValue("baseline_sha256").jsonPrimitive.content)
                        check(hub.liveWriter.enabled); hub.select(old)
                    }
                    "cleanup" -> { hub.select(old); ws.deleteAccount(id); check(!ws.dir(id).exists()); stateFile.delete(); ready.delete() }
                    else -> error("Unknown phase:$phase")
                }
            }
            durable(report,buildJsonObject { put("status","PASS"); put("phase",phase); put("pid",Process.myPid()); put("synthetic_only",true); put("live_writeback",false) }.toString())
            result.putString("result","CRASH_PHASE_PASSED"); finish(Activity.RESULT_OK,result)
        } catch(e:Exception) {
            durable(report,buildJsonObject { put("status","FAIL"); put("phase",phase); put("error","${e.javaClass.simpleName}:${e.message}"); put("trace",e.stackTraceToString().take(3000)) }.toString())
            result.putString("error",e.toString()); finish(Activity.RESULT_CANCELED,result)
        }
    }
}
