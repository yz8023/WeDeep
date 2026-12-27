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
import java.security.MessageDigest
import kotlinx.serialization.json.*

/** Isolated synthetic or extra-cloned verified snapshot. No live source reads. */
class ArtifactReviewInstrumentation : Instrumentation() {
    private var display=0; private var real=false
    override fun onCreate(arguments:Bundle?) { display=arguments?.getString("display")?.toIntOrNull() ?: 0; real=arguments?.getString("real")=="true"; start() }
    private fun hash(f:File)=MessageDigest.getInstance("SHA-256").let { md -> f.inputStream().use { input -> val b=ByteArray(1024*1024); while(true) { val n=input.read(b); if(n<0) break; md.update(b,0,n) } }; md.digest().joinToString("") { "%02x".format(it.toInt() and 255) } }
    override fun onStart() {
        val hub=(targetContext.applicationContext as ZeroApp).container.wechat;val ws=hub.workspace;val old=hub.current.value
        val result=Bundle(); val checks=mutableListOf<String>();val artifacts=mutableListOf<JsonObject>()
        val report=File(ws.base,"artifact-review-${if(real) "real" else "synthetic"}.json")
        val taskRoot=ws.base.parentFile!!.parentFile!!
        fun stage(value:String) { File(ws.base,"artifact-review.state").writeText(value+"\n") }
        fun cloneRaw(source:File,target:File) { target.parentFile!!.mkdirs(); source.copyTo(target) }
        try {
            require(display>0)
            val launchIntent=Intent(targetContext,ReviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("page","verification")
            if (Build.VERSION.SDK_INT>=Build.VERSION_CODES.O) targetContext.startActivity(launchIntent,ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) else targetContext.startActivity(launchIntent)
            Thread.sleep(500)
            val sources=if(real) listOf(ws.accounts().first { !it.startsWith("edit_") && !it.startsWith("saf_") && ws.readMeta(it)?.decryptedAt?.let { t -> t>0 }==true && ws.plain(it).length()>10000000 }) else listOf("compat1_1024","compat3_4096")
            for(source in sources) {
                val id="artifact_fixture_${java.util.UUID.randomUUID().toString().replace("-","")}"
                val dir=ws.dir(id).apply { mkdirs() }
                stage("CLONE")
                val sourcePlain:File
                if(real) {
                    sourcePlain=ws.plain(source); sourcePlain.copyTo(ws.plain(id))
                    val meta=checkNotNull(ws.readMeta(source))
                    val savedRaw=File(taskRoot,"work/restore-checks/initial-user-0/MicroMsg/${meta.accountHash.ifBlank { source }}/EnMicroMsg.db")
                    val raw=ws.rawDb(source).takeIf { it.isFile } ?: savedRaw
                    check(raw.isFile) { "Verified task snapshot raw missing" }; cloneRaw(raw,ws.rawDb(id))
                    ws.writeMeta(meta.copy(hash=id,sourceRoot="",source=Source.Import.name))
                } else {
                    val fixture=File(taskRoot,"work/artifact-fixtures/$source"); sourcePlain=File(fixture,"plain.db"); sourcePlain.copyTo(ws.plain(id)); cloneRaw(File(fixture,"raw/EnMicroMsg.db"),ws.rawDb(id))
                    val params=Json.parseToJsonElement(File(fixture,"params.json").readText()).jsonObject
                    ws.writeMeta(AccountMeta(id,decryptedAt=1,uin=params.getValue("uin").jsonPrimitive.content,imei=params.getValue("device").jsonPrimitive.content,
                        profile=params.getValue("profile").jsonPrimitive.content,pageSize=params.getValue("page_size").jsonPrimitive.int,salt=params.getValue("salt").jsonPrimitive.content))
                }
                val original=hash(sourcePlain); hub.select(id)
                val repo=hub.editorRepo
                val ids=SQLiteDatabase.openDatabase(ws.plain(id).path,null,SQLiteDatabase.OPEN_READONLY).use { db -> db.rawQuery("SELECT msgId FROM message ORDER BY msgId LIMIT 3",null).use { c -> buildSet { while(c.moveToNext()) add(c.getLong(0)) } } }
                stage("EDIT");val op=repo.apply(repo.preview(id,EditScope(messageIds=ids),TimeAdjustment(seconds=7),"UTC"))
                val before=hash(repo.draftFile(id));val history=repo.history(id)
                if(!real) {
                    stage("CANCEL_TEST");val parent=File(dir,"editing/artifacts"); val existing=parent.listFiles().orEmpty().map { it.name }.toSet()
                    var seen=""
                    val cancelledResult=runCatching { repo.exportEncryptedArtifact(id,cancelled={ seen=="ENCRYPTING" },progress={ phase,_,_->seen=phase }) }
                    check(cancelledResult.isFailure)
                    if(seen!="ENCRYPTING") throw IllegalStateException("Cancellation target not reached: $seen",cancelledResult.exceptionOrNull())
                    check(seen=="ENCRYPTING") { "Cancellation target not reached: $seen; ${cancelledResult.exceptionOrNull()}" }
                    check(parent.listFiles().orEmpty().map { it.name }.toSet()==existing && hash(repo.draftFile(id))==before && repo.history(id)==history)
                    checks+="${source}_cancel_encryption_no_publish"
                }
                stage("EXPORT")
                val artifact=repo.exportEncryptedArtifact(id,progress={ phase,done,total -> stage("$phase:$done/$total") })
                check(hash(sourcePlain)==original && hash(ws.plain(id))==original && hash(repo.draftFile(id))==before && repo.history(id)==history)
                check(hub.liveWriter.enabled)
                checks+="${if(real) "real_snapshot" else source}_artifact_verified_sources_unchanged"
                artifacts+=buildJsonObject { put("directory",artifact.directory.path);put("fixture",id);put("source_plain",sourcePlain.path);put("draft",repo.draftFile(id).path);put("messages",artifact.messages);put("manifest",Json.parseToJsonElement(artifact.manifest.readText())) }
                if(!real) {
                    check(repo.restore(id,op)==3);checks+="${source}_draft_still_restorable"
                }
                hub.select(old)
            }
            stage("COMPLETE")
            report.writeText(buildJsonObject { put("status","PASS");put("checks",JsonArray(checks.map(::JsonPrimitive)));put("artifacts",JsonArray(artifacts));put("real_snapshot_clone",real);put("live_writeback",false) }.toString())
            result.putString("result","ARTIFACT_REVIEW_PASSED");finish(Activity.RESULT_OK,result)
        } catch(e:Exception) {
            report.writeText(buildJsonObject { put("status","FAIL");put("checks",JsonArray(checks.map(::JsonPrimitive)));put("error",e.toString());put("trace",e.stackTraceToString().take(4000));put("artifacts",JsonArray(artifacts)) }.toString())
            hub.select(old);result.putString("error",e.toString());finish(Activity.RESULT_CANCELED,result)
        }
    }
}
