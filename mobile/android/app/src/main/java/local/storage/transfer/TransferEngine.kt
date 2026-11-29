package local.storage.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import local.storage.security.ServerPolicy
import android.provider.MediaStore
import local.storage.StorageBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private class TransferStoppedException : Exception("Transfer stopped")

class TransferEngine(private val context:Context, private val stopped:()->Boolean = {false}) {
    companion object {
        private val TRANSFER_STATES=setOf("queued","preparing","uploading","verifying","waiting_network","removing_server")
        private val FOLLOWUP_STATES=setOf("finalizing","uploaded","checking_move","awaiting_foreground")
        val RUNNABLE=TRANSFER_STATES+FOLLOWUP_STATES
        val RETRYABLE=setOf("failed","needs_source","access_revoked")
        val DELETION_WAIT=setOf("awaiting_foreground","awaiting_permission")
        const val MOVE_BATCH_SIZE=50
        fun freshCheck(at:Long):Boolean = System.currentTimeMillis()-at in 0L..300_000L
        private val runLock=Any()
        private var running=false
        private var wakeRequested=false
        fun wakeRunning():Boolean = synchronized(runLock) {
            if(running)wakeRequested=true
            running
        }
        fun hash(stream:InputStream, active:()->Boolean = {true}):Pair<String,Long> {
            val digest=MessageDigest.getInstance("SHA-256");var size=0L
            val buffer=ByteArray(1024*1024)
            stream.use { while(true) { if(!active())throw TransferStoppedException();val count=it.read(buffer);if(count<0)break;digest.update(buffer,0,count);size+=count } }
            return digest.digest().joinToString("") { "%02x".format(it) } to size
        }
        fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        fun discardPendingDownload(context:Context,row:JSONObject) {
            val raw=row.optString("pending_uri");if(raw.isBlank())return
            val uri=Uri.parse(raw);if(uri.scheme!="content" || uri.authority!="media")return
            try {
                val removable=context.contentResolver.query(uri,arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME,MediaStore.MediaColumns.IS_PENDING),null,null,null)?.use {
                    it.moveToFirst() && it.getString(0)==context.packageName && it.getInt(1)==1
                }==true
                if(removable)context.contentResolver.delete(uri,null,null)
            }catch (_:Exception) { }
        }
    }
    private val db=TransferDatabase(context)
    private val secure=SecureStore(context)
    private var executionSession:String?=null
    private fun active(id:String):Boolean {
        if(stopped())return false
        val current=secure.read("session")?:return false
        if(current.optString("localId")!=executionSession)return false
        val row=db.get(id)?:return false
        return row.getString("state") in RUNNABLE && row.getString("owner_id")==current.getString("userId") && row.optString("base_url")==current.getString("baseUrl").trimEnd('/')
    }
    private fun update(id:String,vararg values:Pair<String,Any>):Boolean = secure.withSession {
        if(!active(id))false else db.patch(id,JSONObject().apply { values.forEach { put(it.first,it.second) } },RUNNABLE)
    }
    private fun transition(row:JSONObject,vararg values:Pair<String,Any>):Boolean = secure.withSession {
        val id=row.getString("id")
        active(id) && db.patch(id,JSONObject().apply { values.forEach { put(it.first,it.second) } },setOf(row.getString("state")))
    }
    private fun source(row:JSONObject):InputStream {
        val uri=Uri.parse(row.getString("uri"))
        require(uri.scheme=="content") { "Неверный источник файла" }
        return context.contentResolver.openInputStream(uri)?:throw FileNotFoundException()
    }
    private fun session()=SecureStore(context).read("session")?:throw ApiException("AUTH_REQUIRED","Войдите через Telegram",401)
    fun run():Boolean {
        synchronized(runLock) {
            if(running) { wakeRequested=true;return false }
            running=true;wakeRequested=false
        }
        var ownsRun=true
        try {
            val credentials=session()
            executionSession=credentials.getString("localId")
            val api=Api(credentials.getString("baseUrl"),credentials.getString("token"),transfer=true)
            val executor=Executors.newSingleThreadExecutor()
            try {
                do {
                    val retry=runPass(credentials,api,executor)
                    val again=synchronized(runLock) {
                        if(!retry && !stopped() && wakeRequested) { wakeRequested=false;true }
                        else { ownsRun=false;running=false;false }
                    }
                    if(!again)return retry
                } while(true)
            } finally { executor.shutdownNow() }
        } catch (_:Exception) { return false }
        finally { if(ownsRun)synchronized(runLock) { running=false } }
    }

    private fun runPass(credentials:JSONObject,api:Api,executor:ExecutorService):Boolean {
        val transferFinished=AtomicBoolean(false)
        val followups=executor.submit<Boolean> { followUploads(credentials,api,transferFinished) }
        var retry=false
        try {
            for(row in sessionRows(credentials)) {
                if(row.getString("state") !in TRANSFER_STATES || !active(row.getString("id")))continue
                val needsRetry=runStep(listOf(row)) {
                    if(row.optString("direction")=="download")download(row,api) else upload(row,api)
                }
                if(needsRetry) { retry=true;break }
            }
        } finally { transferFinished.set(true) }
        return followups.get() || retry
    }
    private fun sessionRows(credentials:JSONObject)=db.rows(credentials.getString("userId"),credentials.getString("baseUrl"))

    private fun runStep(rows:List<JSONObject>,step:()->Unit):Boolean {
        val failure=try { step();return false } catch (_:TransferStoppedException) { return false
        } catch (error:ApiException) {
            val state=when {
                error.status==401 -> "waiting_auth"
                error.status==403 -> "access_revoked"
                error.status==429 || error.status>=500 -> "waiting_network"
                else -> "failed"
            }
            state to error.message
        } catch (_:SecurityException) { "needs_source" to "Нет доступа к исходному файлу"
        } catch (_:FileNotFoundException) { "needs_source" to "Исходный файл недоступен"
        } catch (_:java.io.IOException) { "waiting_network" to "Нет соединения или сервер недоступен"
        } catch (error:Exception) { "failed" to (error.message?:"Ошибка передачи") }
        for(row in rows) {
            val id=row.getString("id")
            if(row.getString("state") in TRANSFER_STATES) {
                update(id,"state" to failure.first,"error" to failure.second)
            } else if(failure.first!="waiting_network") {
                transition(row,"state" to failure.first,"error" to failure.second)
            }
        }
        return failure.first=="waiting_network"
    }

    private fun followUploads(credentials:JSONObject,api:Api,transferFinished:AtomicBoolean):Boolean {
        while(!stopped() && secure.read("session")?.optString("localId")==executionSession) {
            val rows=sessionRows(credentials)
            val finalizing=rows.filter { it.getString("state")=="finalizing" }
            val checking=rows.filter { it.getString("state")=="checking_move" }
            for(row in finalizing) {
                if(!active(row.getString("id")))continue
                if(runStep(listOf(row)) {
                    completeUpload(row,api.request("/uploads/${ServerPolicy.uuid(row.getString("upload_id"))}"))
                })return true
            }
            if(checking.isNotEmpty()) {
                val batch=checking.filter { it.optString("verification_key")==checking.first().optString("verification_key") }.take(MOVE_BATCH_SIZE)
                if(runStep(batch) { checkBatch(api,batch) })return true
            } else {
                val batch=nextMoveBatch(rows,transferFinished.get())
                if(batch.isNotEmpty()) {
                    secure.withSession {
                        val ids=batch.map { it.getString("id") }.filter(::active)
                        val changes=JSONObject().put("state","checking_move").put("verification_key",UUID.randomUUID().toString())
                            .put("verification_id","").put("verified_at",0L)
                        db.patchAll(ids,changes,setOf("uploaded"))
                    }
                    continue
                }
            }
            val after=sessionRows(credentials)
            when(prepareDeletion(api,after)) {
                DeletionProgress.RETRY -> return true
                DeletionProgress.CHANGED -> {
                    TransferScheduler.updateFinishNotification(context,credentials.getString("localId"),sessionRows(credentials))
                    continue
                }
                DeletionProgress.NONE -> TransferScheduler.updateFinishNotification(context,credentials.getString("localId"),after)
            }
            if(transferFinished.get() && after.none { it.getString("state") in setOf("finalizing","uploaded","checking_move") })return false
            Thread.sleep(1500)
        }
        return false
    }

    private fun nextMoveBatch(rows:List<JSONObject>,transferFinished:Boolean):List<JSONObject> {
        // A failed or paused transfer must not hold up the last partial batch.
        val remaining=rows.filter { it.getString("state")=="finalizing" || !transferFinished && it.getString("state") in TRANSFER_STATES }
            .map { it.optString("move_batch") }.toSet()
        return rows.filter { it.getString("state")=="uploaded" }.groupBy { it.optString("move_batch") }
            .values.firstOrNull { it.size>=MOVE_BATCH_SIZE || it.first().optString("move_batch") !in remaining }
            ?.take(MOVE_BATCH_SIZE).orEmpty()
    }

    private fun checkBatch(api:Api,rows:List<JSONObject>) {
        val pending=rows.filter { active(it.getString("id")) }
        if(pending.isEmpty())return
        val missingIds=pending.filter { it.optString("verification_id").isBlank() }
        val requested=missingIds.ifEmpty { pending }
        val results=if(missingIds.isNotEmpty()) {
            val fileIds=JSONArray(requested.map { ServerPolicy.uuid(it.getString("file_id")) })
            val response=api.request("/files/verifications/batch","POST",JSONObject().put("file_ids",fileIds),mapOf("Idempotency-Key" to rows.first().getString("verification_key")))
            readChecks(response)
        } else getChecks(api,requested)
        for(row in requested) {
            val fileId=row.getString("file_id")
            val result=results[fileId]
            if(result!=null && result.optString("file_id")==fileId && result.optString("operation_key")==row.getString("verification_key")) {
                val verificationId=ServerPolicy.uuid(result.getString("id"))
                if(row.optString("verification_id").isNotBlank() && verificationId!=row.getString("verification_id")) {
                    transition(row,"state" to "failed","error" to "Сервер вернул другую проверку")
                    continue
                }
                if(result.getString("state") in setOf("queued","running")) {
                    if(row.optString("verification_id").isBlank())transition(row,"verification_id" to verificationId)
                    continue
                }
                if(verifiedCopy(row,result)) {
                    val checked=Instant.parse(result.getString("checked_at")).toEpochMilli()
                    transition(row,"state" to "awaiting_foreground","verification_id" to verificationId,"verified_at" to checked,"error" to "")
                    continue
                }
            }
            transition(row,"state" to "failed","error" to "Серверная копия не прошла проверку")
        }
    }

    private fun getChecks(api:Api,rows:List<JSONObject>):Map<String,JSONObject?> {
        val items=JSONArray(rows.map { JSONObject()
            .put("file_id",ServerPolicy.uuid(it.getString("file_id")))
            .put("verification_id",ServerPolicy.uuid(it.getString("verification_id"))) })
        return readChecks(api.request("/files/verifications/batch/status","POST",JSONObject().put("items",items)))
    }

    private fun readChecks(response:JSONObject):Map<String,JSONObject?> {
        val items=response.getJSONArray("items")
        return (0 until items.length()).associate { index ->
            val item=items.getJSONObject(index)
            item.getString("file_id") to item.optJSONObject("verification")
        }
    }

    private fun verifiedCopy(row:JSONObject,result:JSONObject):Boolean =
        result.optString("state")=="succeeded" && result.optString("integrity")=="verified" &&
        result.optString("file_id")==row.getString("file_id") && result.optString("operation_key")==row.getString("verification_key") &&
        result.optString("observed_sha256")==row.getString("sha256") && result.optLong("observed_size",-1)==row.getLong("size")

    private enum class DeletionProgress { NONE, CHANGED, RETRY }

    private fun prepareDeletion(api:Api,rows:List<JSONObject>):DeletionProgress {
        val bridge=StorageBridge.instance ?: return DeletionProgress.NONE
        if(!bridge.canDeleteBatch())return DeletionProgress.NONE
        val checking=rows.filter { it.getString("state")=="checking_move" }.map { it.optString("verification_key") }.toSet()
        val candidates=rows.filter { it.getString("state")=="awaiting_foreground" && it.optString("verification_key") !in checking }
        val batch=candidates.firstOrNull()?.let { first -> candidates.filter { it.optString("verification_key")==first.optString("verification_key") }.take(MOVE_BATCH_SIZE) }.orEmpty()
        if(batch.isEmpty())return DeletionProgress.NONE
        // Refresh old checks when returning to the app. Large originals may take
        // longer to hash, so confirm that the server record is still active afterwards.
        val expired=batch.filter { !freshCheck(it.optLong("verified_at")) || it.optString("verification_id").isBlank() }
        expired.forEach { transition(it,"state" to "uploaded") }
        val ready=mutableListOf<JSONObject>()
        for(row in batch-expired.toSet()) {
            runStep(listOf(row)) {
                val id=row.getString("id")
                val (sha,size)=try { hash(source(row)) { active(id) && bridge.canDeleteBatch() } }
                    catch (error:java.io.IOException) { throw FileNotFoundException(error.message) }
                check(sha==row.getString("sha256") && size==row.getLong("size")) { "Оригинал изменился. Удаление остановлено" }
                ready.add(row)
            }
        }
        var changed=expired.isNotEmpty()
        if(ready.isNotEmpty() && bridge.canDeleteBatch()) {
            if(runStep(ready) {
                val results=getChecks(api,ready)
                val confirmed=ready.filter { row ->
                    val result=results[row.getString("file_id")]
                    val valid=result!=null && result.optString("id")==row.getString("verification_id") && verifiedCopy(row,result)
                    if(!valid)transition(row,"state" to "failed","error" to "Серверная копия больше недоступна")
                    valid
                }
                changed=bridge.deleteVerifiedBatch(confirmed,requireNotNull(executionSession)) { !stopped() } || changed
            })return DeletionProgress.RETRY
        }
        return if(changed)DeletionProgress.CHANGED else DeletionProgress.NONE
    }
    private fun upload(row:JSONObject,api:Api) {
        val id=row.getString("id")
        if(!active(id))return
        if(row.optString("sha256").isBlank()) {
            if(!update(id,"state" to "preparing"))return
            val (sha,size)=hash(source(row)) { active(id) }
            if(!update(id,"sha256" to sha,"size" to size,"state" to "uploading"))return
            row.put("sha256",sha).put("size",size)
        }
        var uploadId=row.optString("upload_id")
        if(uploadId.isBlank()) {
            val created=api.request("/uploads","POST",JSONObject().put("original_name",row.getString("name")).put("size_bytes",row.getLong("size")).put("sha256",row.getString("sha256")).put("declared_mime",row.optString("mime","application/octet-stream")),mapOf("Idempotency-Key" to id))
            uploadId=ServerPolicy.uuid(created.getString("upload_id"))
            if(!update(id,"upload_id" to uploadId,"archive_path" to created.getString("archive_path")))return
        }
        ServerPolicy.uuid(uploadId)
        if(!active(id))return
        var status=api.request("/uploads/$uploadId")
        if(status.getString("state")=="receiving") {
            val partSize=status.getInt("part_size_bytes")
            require(partSize in 1..(32*1024*1024)) { "Неверный размер части файла" }
            val received=mutableSetOf<Int>();status.getJSONArray("received_parts").let { for(i in 0 until it.length())received.add(it.getInt(i)) }
            source(row).use { stream ->
                var index=0;var total=0L
                while(total<row.getLong("size")) {
                    if(!active(id))return
                    val expected=minOf(partSize.toLong(),row.getLong("size")-total).toInt()
                    val part=ByteArray(expected);var count=0
                    while(count<expected) { val read=stream.read(part,count,expected-count);if(read<0)throw IllegalStateException("Исходный файл изменился");count+=read }
                    if(index !in received) api.request("/uploads/$uploadId/parts/$index","PUT",headers=mapOf("X-Content-SHA256" to hash(part)),bytes=part)
                    total+=count;index++
                    if(!update(id,"progress" to total,"state" to "uploading"))return
                }
            }
            if(!active(id))return
            status=api.request("/uploads/$uploadId/complete","POST",JSONObject())
        }
        if(status.getString("state")=="verifying") { update(id,"state" to "finalizing");return }
        db.get(id)?.takeIf { it.getString("state") in TRANSFER_STATES }?.let { completeUpload(it,status) }
    }

    private fun completeUpload(row:JSONObject,status:JSONObject) {
        val state=status.getString("state")
        if(state=="verifying")return
        check(state=="completed") { "Сохранение не завершено: "+status.optString("error",state) }
        val fileId=ServerPolicy.uuid(status.getString("file_id"))
        val next=if(row.getString("mode")=="copy")"done" else "uploaded"
        transition(row,"file_id" to fileId,"progress" to row.getLong("size"),"state" to next,"error" to "")
    }
    private fun download(row:JSONObject,api:Api) {
        val id=ServerPolicy.uuid(row.getString("id"))
        val fileId=ServerPolicy.uuid(row.getString("file_id"))
        val expectedSize=row.getLong("size")
        require(expectedSize>=0 && Regex("[0-9a-f]{64}").matches(row.getString("sha256")))
        if(!active(id))return
        val pending=row.optString("pending_uri")
        if(pending.isNotBlank() && !row.optBoolean("local_verified")) {
            val uri=Uri.parse(pending)
            require(uri.scheme=="content" && uri.authority=="media")
            val state=context.contentResolver.query(uri,arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME,MediaStore.MediaColumns.IS_PENDING),null,null,null)?.use {
                if(!it.moveToFirst())null else { require(it.getString(0)==context.packageName);it.getInt(1) }
            }
            if(state==0) {
                val (sha,size)=hash(requireNotNull(context.contentResolver.openInputStream(uri))) { active(id) }
                require(sha==row.getString("sha256") && size==expectedSize) { "Копия на устройстве изменилась. Серверный файл сохранён." }
                if(!update(id,"local_verified" to true,"local_uri" to pending,"pending_uri" to ""))return
                row.put("local_verified",true).put("local_uri",pending)
            }else {
                discardPendingDownload(context,row)
                if(!update(id,"pending_uri" to ""))return
            }
        }
        if(row.optBoolean("local_verified") && row.optString("local_uri").isNotBlank()) {
            finishLocalDownload(row,api);return
        }
        val metadata=api.request("/files/$fileId")
        require(metadata.getString("sha256")==row.getString("sha256") && metadata.getLong("size_bytes")==expectedSize) { "Метаданные файла на сервере изменились" }
        val dir=File(context.filesDir,"downloads").apply { mkdirs() }
        val temporary=File(dir,"$id.part")
        if(temporary.length()>expectedSize)check(temporary.delete())
        var offset=temporary.length()
        val remaining=expectedSize-offset
        require(remaining <= StatFs(dir.path).availableBytes - 64L*1024*1024) { "Недостаточно места на устройстве" }
        if(!temporary.exists() || offset<expectedSize) {
            val connection=api.connection("/files/$fileId/content")
            connection.setRequestProperty("Accept-Encoding","identity")
            if(offset>0) { connection.setRequestProperty("Range","bytes=$offset-");connection.setRequestProperty("If-Range","\"${row.getString("sha256")}\"") }
            try {
                val code=connection.responseCode
                if(code !in setOf(200,206))throw ApiException("DOWNLOAD_FAILED","Не удалось скачать файл",code)
                if(code==200)offset=0
                else require(connection.getHeaderField("Content-Range")=="bytes $offset-${expectedSize-1}/$expectedSize") { "Неверный диапазон скачивания" }
                val length=connection.getHeaderFieldLong("Content-Length",-1)
                require(length<0 || length==expectedSize-offset) { "Размер скачивания не совпадает" }
                if(!update(id,"state" to "uploading"))return
                RandomAccessFile(temporary,"rw").use { output ->
                    if(offset==0L)output.setLength(0)
                    output.seek(offset)
                    connection.inputStream.use { input ->
                        var lastProgress=0L
                        val buffer=ByteArray(256*1024)
                        while(true) {
                            if(!active(id))throw TransferStoppedException()
                            val count=input.read(buffer)
                            if(count<0)break
                            require(count.toLong()<=expectedSize-offset) { "Сервер прислал лишние данные" }
                            output.write(buffer,0,count);offset+=count
                            val now=android.os.SystemClock.elapsedRealtime()
                            if(now-lastProgress>=250 || offset==expectedSize){update(id,"progress" to offset);lastProgress=now}
                        }
                    }
                }
            } finally { api.close(connection) }
        }
        if(!update(id,"state" to "verifying"))return
        val (sha,size)=hash(temporary.inputStream()) { active(id) }
        if(sha!=row.getString("sha256") || size!=expectedSize) { temporary.delete();throw IllegalStateException("Скачанная копия не прошла проверку") }
        if(!active(id))return
        if(row.optString("purpose")=="share") {
            val target=FileSharing.file(context,row)
            secure.withSession {
                if(!active(id))throw TransferStoppedException()
                target.parentFile!!.mkdirs()
                if(target.exists())check(target.delete())
                check(temporary.renameTo(target)) { "Не удалось сохранить файл отправки" }
                target.parentFile!!.setLastModified(System.currentTimeMillis())
                update(id,"state" to "done","share_expires_at" to (System.currentTimeMillis()+FileSharing.TTL))
            }
            return
        }
        val mime=row.optString("mime","application/octet-stream")
        val collection=when { mime.startsWith("image/")->MediaStore.Images.Media.EXTERNAL_CONTENT_URI;mime.startsWith("video/")->MediaStore.Video.Media.EXTERNAL_CONTENT_URI;else->MediaStore.Downloads.EXTERNAL_CONTENT_URI }
        val directory=when { mime.startsWith("image/")->Environment.DIRECTORY_PICTURES;mime.startsWith("video/")->Environment.DIRECTORY_MOVIES;else->Environment.DIRECTORY_DOWNLOADS }
        val values=ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME,row.getString("name"));put(MediaStore.MediaColumns.MIME_TYPE,mime);put(MediaStore.MediaColumns.RELATIVE_PATH,"$directory/storage");put(MediaStore.MediaColumns.IS_PENDING,1) }
        val uri=secure.withSession {
            if(!active(id))throw TransferStoppedException()
            context.contentResolver.insert(collection,values)?:throw IllegalStateException("Не удалось создать файл на устройстве")
        }
        if(!update(id,"pending_uri" to uri.toString())) {
            context.contentResolver.delete(uri,null,null);return
        }
        var published=false
        try {
            requireNotNull(context.contentResolver.openOutputStream(uri)).use { output ->
                temporary.inputStream().use { input ->
                    val buffer=ByteArray(256*1024)
                    while(true) {
                        if(!active(id))throw TransferStoppedException()
                        val count=input.read(buffer);if(count<0)break
                        output.write(buffer,0,count)
                    }
                }
            }
            val (localHash,localSize)=hash(requireNotNull(context.contentResolver.openInputStream(uri))) { active(id) }
            require(localHash==sha && localSize==expectedSize) { "Копия на устройстве не прошла проверку" }
            secure.withSession {
                if(!active(id))throw TransferStoppedException()
                require(context.contentResolver.update(uri,ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) },null,null)==1)
                published=true
                require(update(id,"local_verified" to true,"local_uri" to uri.toString(),"uri" to uri.toString(),"pending_uri" to ""))
                row.put("local_verified",true).put("local_uri",uri.toString())
            }
            temporary.delete()
        } catch(error:Exception) { if(!published)context.contentResolver.delete(uri,null,null);throw error }
        finishLocalDownload(row,api)
    }
    private fun finishLocalDownload(row:JSONObject,api:Api) {
        val id=row.getString("id")
        if(!active(id))return
        if(row.getString("mode")=="move") {
            if(!update(id,"state" to "removing_server"))return
            val uri=Uri.parse(row.getString("local_uri"))
            require(uri.scheme=="content" && uri.authority=="media")
            val (sha,size)=hash(requireNotNull(context.contentResolver.openInputStream(uri))) { active(id) }
            require(sha==row.getString("sha256") && size==row.getLong("size")) { "Копия на устройстве изменилась. Серверный файл сохранён." }
            if(!active(id))return
            val fileId=ServerPolicy.uuid(row.getString("file_id"))
            val metadata=api.request("/files/$fileId")
            require(metadata.getString("sha256")==sha && metadata.getLong("size_bytes")==size)
            if(!active(id))return
            api.request("/files/$fileId/trash","POST",JSONObject())
            if(!active(id))return
            update(id,"state" to "done","server_removed" to true,"error" to "")
        }else update(id,"state" to "done","error" to "")
    }
}
