package com.zeroui.template.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import app.wedeep.core.model.TimeAdjustment
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.*

/** Synthetic fixtures only; edits never address an existing user's snapshot. */
class EditReviewInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { start() }
    override fun onStart() {
        val result=Bundle()
        val hub=(targetContext.applicationContext as ZeroApp).container.wechat
        val old=hub.current.value
        val id="edit_fixture_${UUID.randomUUID().toString().replace("-","")}"
        val ws=hub.workspace
        val passed=mutableListOf<String>()
        fun test(name: String, block: () -> Unit) { block(); passed += name }
        fun digest(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
        fun db(block: (SQLiteDatabase) -> Unit) { SQLiteDatabase.openDatabase(hub.editorRepo.draftFile(id).path,null,SQLiteDatabase.OPEN_READWRITE).use(block) }
        fun times() = SQLiteDatabase.openDatabase(hub.editorRepo.draftFile(id).path,null,SQLiteDatabase.OPEN_READONLY).use { d -> d.rawQuery("SELECT createTime FROM message ORDER BY msgId",null).use { c -> buildList { while(c.moveToNext()) add(c.getLong(0)) } } }
        try {
            ws.dir(id).mkdirs()
            SQLiteDatabase.openOrCreateDatabase(ws.plain(id),null).use { d ->
                d.execSQL("CREATE TABLE message(msgId INTEGER PRIMARY KEY,msgSvrId INTEGER,type INTEGER,isSend INTEGER,createTime INTEGER,talker TEXT,content TEXT,imgPath TEXT,lvbuffer BLOB)")
                d.execSQL("CREATE TABLE rconversation(username TEXT PRIMARY KEY,conversationTime INTEGER,content TEXT,digest TEXT,flag INTEGER)")
                for(i in 1..4) d.execSQL("INSERT INTO message VALUES(?,?,1,0,?,?,?,'',x'0001ff')",arrayOf<Any?>(i,100+i,i*1000L,if(i<4) "alpha" else "beta","body 2026 $i"))
                d.execSQL("INSERT INTO rconversation VALUES('alpha',3000,'keep summary','digest',123)")
                d.execSQL("INSERT INTO rconversation VALUES('beta',4000,'keep beta','digest beta',456)")
            }
            ws.writeMeta(AccountMeta(id,decryptedAt=1,messageCount=4))
            hub.select(id)
            val repo=hub.editorRepo
            val started=android.os.SystemClock.elapsedRealtime()
            val original=digest(ws.plain(id))
            val baseline=listOf(1000L,2000L,3000L,4000L)
            test("preview_no_write") {
                val p=repo.preview(id,EditScope("alpha"),TimeAdjustment(seconds=1),"UTC")
                check(p.count==3 && p.changed==3 && p.samples[0].after==2000L)
                check(times()==baseline && repo.history(id).isEmpty())
            }
            test("selected_apply_and_stable_order") {
                val p=repo.preview(id,EditScope("alpha",setOf(1,2)),TimeAdjustment(absoluteMs=5000),"UTC")
                repo.apply(p)
                check(times()==listOf(5000L,5000L,3000L,4000L))
                val rows=repo.rows(id,EditScope("alpha")); check(rows.map { it.msgId }==listOf(3L,1L,2L))
                db { d -> d.rawQuery("SELECT content,hex(lvbuffer) FROM message WHERE msgId=1",null).use { c -> check(c.moveToFirst() && c.getString(0)=="body 2026 1" && c.getString(1)=="0001FF") } }
            }
            test("persisted_history_and_full_restore") {
                val reopened=ChatEditorRepository(hub)
                check(reopened.history(id).first().count==2)
                check(reopened.restore(id)==2); check(times()==baseline)
            }
            test("stale_preview_revision") {
                val first=repo.preview(id,EditScope(messageIds=setOf(1)),TimeAdjustment(seconds=1),"UTC")
                val stale=repo.preview(id,EditScope(messageIds=setOf(2)),TimeAdjustment(seconds=2),"UTC")
                repo.apply(first)
                check(runCatching { repo.apply(stale) }.exceptionOrNull() is EditConflict)
                repo.restore(id); check(times()==baseline)
            }
            test("row_fingerprint_conflict_rolls_back") {
                val p=repo.preview(id,EditScope("alpha"),TimeAdjustment(seconds=1),"UTC")
                db { it.execSQL("UPDATE message SET content='changed' WHERE msgId=2") }
                check(runCatching { repo.apply(p) }.exceptionOrNull() is EditConflict)
                check(times()==baseline)
                db { it.execSQL("UPDATE message SET content='body 2026 2' WHERE msgId=2") }
            }
            test("cancel_mid_transaction_rolls_back_log_and_rows") {
                val p=repo.preview(id,EditScope(),TimeAdjustment(seconds=1),"UTC")
                val before=repo.history(id).size
                var calls=0
                check(runCatching { repo.apply(p) { ++calls>=4 } }.isFailure)
                check(times()==baseline && repo.history(id).size==before)
            }
            test("partial_restore_then_full_restore") {
                repo.apply(repo.preview(id,EditScope("alpha"),TimeAdjustment(seconds=10),"UTC"))
                check(repo.restore(id,ids=setOf(1))==1)
                check(times()==listOf(1000L,12000L,13000L,4000L))
                check(repo.restore(id)==2); check(times()==baseline)
            }
            test("nested_operations_restore_reverse_order") {
                repo.apply(repo.preview(id,EditScope(),TimeAdjustment(seconds=1),"UTC"))
                repo.apply(repo.preview(id,EditScope("alpha"),TimeAdjustment(seconds=2),"UTC"))
                check(repo.restore(id)==7); check(times()==baseline)
            }
            test("out_of_order_restore_conflicts") {
                val older=repo.apply(repo.preview(id,EditScope(messageIds=setOf(1)),TimeAdjustment(seconds=1),"UTC"))
                repo.apply(repo.preview(id,EditScope(messageIds=setOf(1)),TimeAdjustment(seconds=2),"UTC"))
                val before=times()
                check(runCatching { repo.restore(id,older) }.exceptionOrNull() is EditConflict)
                check(times()==before)
                repo.restore(id); check(times()==baseline)
            }
            test("restore_summary_conflict_preserves_current") {
                val op=repo.apply(repo.preview(id,EditScope("alpha"),TimeAdjustment(seconds=1),"UTC"))
                db { it.execSQL("UPDATE rconversation SET conversationTime=999 WHERE username='alpha'") }
                val before=times()
                check(runCatching { repo.restore(id,op) }.exceptionOrNull() is EditConflict)
                check(times()==before)
                db { it.execSQL("UPDATE rconversation SET conversationTime=4000 WHERE username='alpha'") }
                repo.restore(id); check(times()==baseline)
            }
            test("deleted_message_detected") {
                val p=repo.preview(id,EditScope(messageIds=setOf(4)),TimeAdjustment(seconds=1),"UTC")
                db { it.execSQL("DELETE FROM message WHERE msgId=4") }
                check(runCatching { repo.apply(p) }.exceptionOrNull() is EditConflict)
                db { it.execSQL("INSERT INTO message VALUES(4,104,1,0,4000,'beta','body 2026 4','',x'0001ff')") }
            }
            test("account_switch_blocks_stale_apply") {
                val p=repo.preview(id,EditScope(),TimeAdjustment(seconds=1),"UTC")
                hub.select(old)
                check(runCatching { repo.apply(p) }.isFailure)
                hub.select(id); check(times()==baseline)
            }
            test("account_switch_roundtrip_invalidates_preview") {
                val p=repo.preview(id,EditScope(),TimeAdjustment(seconds=1),"UTC")
                hub.select(old); hub.select(id)
                check(runCatching { repo.apply(p) }.isFailure); check(times()==baseline)
            }
            test("inserted_message_invalidates_scope_preview") {
                val p=repo.preview(id,EditScope("alpha"),TimeAdjustment(seconds=1),"UTC")
                db { it.execSQL("INSERT INTO message VALUES(5,105,1,0,5000,'alpha','added','',x'00')") }
                check(runCatching { repo.apply(p) }.exceptionOrNull() is EditConflict)
                db { it.execSQL("DELETE FROM message WHERE msgId=5") }
                check(times()==baseline)
            }
            test("batch_2000_apply_restore") {
                db { d ->
                    d.beginTransaction()
                    try {
                        d.compileStatement("INSERT INTO message VALUES(?,?,1,0,?,'scale','body','',x'00')").use { st ->
                            for(i in 100..2099) { st.bindLong(1,i.toLong()); st.bindLong(2,i.toLong()+1000); st.bindLong(3,i.toLong()*1000); st.executeInsert() }
                        }
                        d.setTransactionSuccessful()
                    } finally { d.endTransaction() }
                }
                val p=repo.preview(id,EditScope("scale"),TimeAdjustment(days=-1,hours=2),"Asia/Shanghai")
                check(p.count==2000 && p.changed==2000)
                check(repo.rows(id,EditScope("scale"),200,200).first().msgId==300L)
                val op=repo.apply(p)
                check(repo.restore(id,op)==2000)
                db { d ->
                    d.rawQuery("SELECT count(*) FROM message WHERE talker='scale' AND createTime!=msgId*1000",null).use { c -> check(c.moveToFirst() && c.getInt(0)==0) }
                    d.execSQL("DELETE FROM message WHERE talker='scale'")
                }
                check(times()==baseline)
            }
            test("baseline_immutable_and_summary_restored") {
                check(digest(ws.plain(id))==original)
                db { d ->
                    d.rawQuery("SELECT conversationTime,content,digest,flag FROM rconversation WHERE username='alpha'",null).use { c -> check(c.moveToFirst() && c.getLong(0)==3000L && c.getString(1)=="keep summary" && c.getString(2)=="digest" && c.getLong(3)==123L) }
                    d.rawQuery("PRAGMA integrity_check",null).use { check(it.moveToFirst() && it.getString(0)=="ok") }
                }
                check(hub.liveWriter.enabled)
            }
            val json=buildJsonObject { put("status","PASS"); put("tests",JsonArray(passed.map(::JsonPrimitive))); put("elapsed_ms",android.os.SystemClock.elapsedRealtime()-started); put("synthetic_only",true); put("baseline_unchanged",true); put("live_writeback",false) }
            File(ws.base,"edit-review-result.json").writeText(json.toString()+"\n")
            result.putString("result","EDIT_REVIEW_PASSED"); hub.select(old); ws.deleteAccount(id); finish(Activity.RESULT_OK,result)
        } catch(e: Exception) {
            File(ws.base,"edit-review-result.json").writeText(buildJsonObject { put("status","FAIL"); put("passed",JsonArray(passed.map(::JsonPrimitive))); put("error","${e.javaClass.simpleName}:${e.message}"); put("trace",e.stackTraceToString().take(3000)) }.toString())
            result.putString("error","${e.javaClass.simpleName}:${e.message}"); hub.select(old); ws.deleteAccount(id); finish(Activity.RESULT_CANCELED,result)
        } finally { hub.select(old); ws.deleteAccount(id) }
    }
}
