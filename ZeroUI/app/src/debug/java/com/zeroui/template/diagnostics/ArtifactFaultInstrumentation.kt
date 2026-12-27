package com.zeroui.template.diagnostics

import android.app.Activity
import android.app.ActivityOptions
import android.app.Instrumentation
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Build
import com.zeroui.template.ZeroApp
import com.zeroui.template.wechat.*
import app.wedeep.core.model.TimeAdjustment
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.*

/** Synthetic fixtures only. Negative paths must reach the named branch, never publish, and retain recoverable draft. */
class ArtifactFaultInstrumentation : Instrumentation() {
    private var display=0
    override fun onCreate(arguments:Bundle?) { display=arguments?.getString("display")?.toIntOrNull() ?: 0; start() }
    private fun hash(f:File):String=MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
    override fun onStart() {
        val hub=(targetContext.applicationContext as ZeroApp).container.wechat
        val ws=hub.workspace; val repo=hub.editorRepo; val old=hub.current.value
        val root=ws.base.parentFile!!.parentFile!!; val checks=mutableListOf<String>(); val ids=mutableListOf<String>()
        val result=Bundle();var failure:Exception?=null
        fun sql(file:File,statement:String) { SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { it.execSQL(statement) } }
        fun fixture(profile:String="compat1_1024",beforeDraft:(String)->Unit={}):String {
            val id="artifact_fault_${java.util.UUID.randomUUID().toString().replace("-","")}"
            ids+=id;ws.dir(id).mkdirs();val input=File(root,"work/artifact-fixtures/$profile")
            File(input,"plain.db").copyTo(ws.plain(id));ws.raw(id).mkdirs();File(input,"raw/EnMicroMsg.db").copyTo(ws.rawDb(id))
            val p=Json.parseToJsonElement(File(input,"params.json").readText()).jsonObject
            ws.writeMeta(AccountMeta(id,decryptedAt=1,uin=p.getValue("uin").jsonPrimitive.content,imei=p.getValue("device").jsonPrimitive.content,
                profile=p.getValue("profile").jsonPrimitive.content,pageSize=p.getValue("page_size").jsonPrimitive.int,salt=p.getValue("salt").jsonPrimitive.content))
            beforeDraft(id);hub.select(id)
            repo.apply(repo.preview(id,EditScope(messageIds=setOf(1L,2L,3L)),TimeAdjustment(seconds=7),"UTC"))
            return id
        }
        fun reject(name:String,id:String,expected:String,action:()->Unit) {
            val files=listOf(ws.plain(id),ws.rawDb(id),repo.draftFile(id)).filter { it.isFile }
            val hashes=files.associateWith(::hash);val history=repo.history(id)
            val thrown=runCatching(action).exceptionOrNull() ?: error("Unexpected artifact publication: $name")
            check(thrown is CancellationException || thrown is IllegalStateException) { "Unexpected failure type: ${thrown.javaClass.simpleName}" }
            check(thrown.message.orEmpty().contains(expected)) { "Wrong rejection for $name: ${thrown.javaClass.simpleName}:${thrown.message}" }
            hub.select(id)
            check(files.all { hash(it)==hashes[it] } && repo.history(id)==history) { "Source mutation: $name" }
            check(File(ws.dir(id),"editing/artifacts").listFiles().orEmpty().isEmpty()) { "Artifact residue: $name" }
            checks+=name
        }
        try {
            require(display>0)
            val launchIntent=Intent(targetContext,ReviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("page","verification")
            if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) targetContext.startActivity(launchIntent,ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) else targetContext.startActivity(launchIntent)
            Thread.sleep(500)
            val id=fixture()
            for(target in listOf("SOURCE_TABLES","COPYING","SANITIZING","VERIFY_TABLES","ENCRYPTING","ROUNDTRIP")) {
                var reached=false
                reject("cancel_${target.lowercase()}_no_publish",id,"Artifact cancelled") {
                    repo.exportEncryptedArtifact(id,cancelled={reached},progress={phase,_,_->if(phase==target) reached=true})
                }
                check(reached)
            }
            reject("account_switch_no_publish",id,"Account context changed") {
                var changed=false
                repo.exportEncryptedArtifact(id,progress={phase,_,_->if(phase=="COPYING" && !changed) { changed=true;hub.select(null) }})
            }
            check(repo.restore(id)==3);checks+="cancelled_draft_restorable"
            val missing=fixture();check(ws.rawDb(missing).delete())
            reject("missing_raw_no_publish",missing,"Verified encrypted snapshot required") { repo.exportEncryptedArtifact(missing) }
            val mismatch=fixture();ws.writeMeta(checkNotNull(ws.readMeta(mismatch)).copy(pageSize=4096))
            reject("profile_mismatch_no_publish",mismatch,"Snapshot profile mismatch") { repo.exportEncryptedArtifact(mismatch) }
            val schema=fixture();sql(repo.draftFile(schema),"CREATE TABLE unexpected(v TEXT)")
            reject("draft_schema_mismatch_no_publish",schema,"Draft application schema differs from baseline") { repo.exportEncryptedArtifact(schema) }
            val sparse=fixture(beforeDraft={sql(ws.plain(it),"DROP INDEX extra_value")})
            reject("vacuum_rowid_change_no_publish",sparse,"Application values or implicit rowid changed") { repo.exportEncryptedArtifact(sparse) }
            check(repo.restore(sparse)==3);checks+="rowid_rejected_draft_restorable"
            val replaced=fixture();sql(ws.plain(replaced),"PRAGMA user_version=28")
            val draftHash=hash(repo.draftFile(replaced));val e=runCatching {repo.exportEncryptedArtifact(replaced)}.exceptionOrNull()
            check(e is IllegalStateException && e.message.orEmpty().contains("Baseline replaced"));check(hash(repo.draftFile(replaced))==draftHash)
            check(File(ws.dir(replaced),"editing/artifacts").listFiles().orEmpty().isEmpty());checks+="baseline_replacement_no_publish"
            check(hub.liveWriter.enabled)
        } catch(e:Exception) { failure=e }
        hub.select(old)
        // Keep failed fixtures for diagnosis; successful synthetic fixtures are removed before finish().
        if(failure==null) for(id in ids) {ws.deleteAccount(id);check(!ws.dir(id).exists())}
        File(ws.base,"artifact-fault-review.json").writeText(buildJsonObject {
            put("status",if(failure==null) "PASS" else "FAIL");put("checks",JsonArray(checks.map(::JsonPrimitive)))
            put("synthetic_only",true);put("live_writeback",false);put("fixture_count",ids.size);put("fixtures_cleaned",failure==null)
            failure?.let {put("error",it.toString());put("trace",it.stackTraceToString().take(3000))}
        }.toString())
        if(failure==null) {result.putString("result","ARTIFACT_FAULT_REVIEW_PASSED");finish(Activity.RESULT_OK,result)}
        else {result.putString("error",failure.toString());finish(Activity.RESULT_CANCELED,result)}
    }
}
