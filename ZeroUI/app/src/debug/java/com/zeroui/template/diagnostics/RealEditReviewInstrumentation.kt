package com.zeroui.template.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Build
import app.wedeep.core.model.TimeAdjustment
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.*

/** Clones an already verified baseline into a new namespace; never opens live WeChat data. */
class RealEditReviewInstrumentation : Instrumentation() {
    private var display=0
    override fun onCreate(arguments: Bundle?) { display=arguments?.getString("display")?.toIntOrNull() ?: 0; start() }
    override fun onStart() {
        val hub=(targetContext.applicationContext as ZeroApp).container.wechat
        val ws=hub.workspace; val old=hub.current.value
        val id="edit_real_fixture_${UUID.randomUUID().toString().replace("-","")}"
        val report=File(ws.base,"edit-real-review-result.json"); val result=Bundle()
        fun hash(file: File): String {
            val md=MessageDigest.getInstance("SHA-256"); val buf=ByteArray(65536)
            file.inputStream().use { input -> while(true) { val n=input.read(buf); if(n<0) break; md.update(buf,0,n) } }
            return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        fun tableHash(file: File, table: String, order: String): String {
            val md=MessageDigest.getInstance("SHA-256")
            SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT * FROM $table ORDER BY $order",null).use { c ->
                    while(c.moveToNext()) for(i in 0 until c.columnCount) {
                        val type=c.getType(i); val bytes=when(type) { Cursor.FIELD_TYPE_NULL -> byteArrayOf(); Cursor.FIELD_TYPE_BLOB -> c.getBlob(i); else -> c.getString(i).toByteArray() }
                        md.update("$type:${bytes.size}:".toByteArray()); md.update(bytes)
                    }
                }
            }
            return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        fun stage(value: String) { File(ws.base,"edit-real-review.state").writeText(value+"\n") }
        try {
            require(display>0) { "Explicit virtual display required" }
            val launchIntent=android.content.Intent(targetContext,ReviewActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("page","verification")
            if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) targetContext.startActivity(launchIntent,android.app.ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) else targetContext.startActivity(launchIntent)
            stage("STARTED"); Thread.sleep(700)
            val source=ws.accounts().first { !it.startsWith("edit_") && ws.readMeta(it)?.decryptedAt?.let { t -> t>0 }==true && ws.plain(it).isFile }
            val input=ws.plain(source); stage("SOURCE_HASH"); val sourceHash=hash(input)
            check(ws.base.usableSpace > input.length()*3+64*1024*1024L)
            stage("CLONE"); ws.dir(id).mkdirs(); input.copyTo(ws.plain(id))
            ws.writeMeta(AccountMeta(id,decryptedAt=1))
            val selected=SQLiteDatabase.openDatabase(ws.plain(id).path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT msgId FROM message ORDER BY msgId LIMIT 3",null).use { c -> buildSet { while(c.moveToNext()) add(c.getLong(0)) } }
            }
            check(selected.size==3)
            hub.select(id)
            val repo=hub.editorRepo
            stage("PREVIEW"); val p=repo.preview(id,EditScope(messageIds=selected),TimeAdjustment(days=-1,hours=1),"Asia/Shanghai")
            check(p.count==3 && p.changed==3)
            stage("APPLY"); val op=repo.apply(p)
            stage("RESTORE"); check(repo.restore(id,op)==3)
            val draft=repo.draftFile(id)
            stage("TABLE_COMPARE"); check(tableHash(ws.plain(id),"message","msgId")==tableHash(draft,"message","msgId"))
            check(tableHash(ws.plain(id),"rconversation","username")==tableHash(draft,"rconversation","username"))
            check(hash(input)==sourceHash && hash(ws.plain(id))==sourceHash)
            val count=SQLiteDatabase.openDatabase(draft.path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("PRAGMA integrity_check",null).use { c -> check(c.moveToFirst() && c.getString(0)=="ok") }
                db.rawQuery("SELECT count(*) FROM message",null).use { c -> check(c.moveToFirst()); c.getLong(0) }
            }
            stage("COMPLETE")
            report.writeText(buildJsonObject { put("status","PASS"); put("copied_verified_snapshot",true); put("selected_messages",3); put("total_messages",count); put("message_full_fields_hash_equal",true); put("conversation_full_fields_hash_equal",true); put("baseline_file_hash_unchanged",true); put("integrity_check","ok"); put("live_database_written",false) }.toString()+"\n")
            hub.select(old); ws.deleteAccount(id)
            result.putString("result","REAL_EDIT_REVIEW_PASSED"); finish(Activity.RESULT_OK,result)
        } catch(e: Exception) {
            report.writeText(buildJsonObject { put("status","FAIL"); put("error","${e.javaClass.simpleName}:${e.message}"); put("trace",e.stackTraceToString().take(2500)) }.toString()+"\n")
            hub.select(old)
            // Keep the isolated failed artifact for diagnosis instead of silently discarding it.
            result.putString("error","${e.javaClass.simpleName}:${e.message}"); finish(Activity.RESULT_CANCELED,result)
        }
    }
}
