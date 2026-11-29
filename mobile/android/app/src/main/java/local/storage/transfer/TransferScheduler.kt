package local.storage.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import local.storage.MainActivity
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object TransferScheduler {
    const val NOTIFICATION=1008
    private const val FINISH_NOTIFICATION=1009
    private const val FINISH_CHANNEL="finish-transfer"
    private var finishNotificationKey:String?=null
    fun notification(context: Context): Notification {
        val manager=context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("transfer","Передача файлов",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(context,0,Intent(context,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val sessionId=SecureStore(context).read("session")?.optString("localId").orEmpty()
        fun action(name: String, code: Int)=PendingIntent.getBroadcast(context,code,Intent(context,TransferActions::class.java).setAction(name).putExtra("session_id",sessionId),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(context,"transfer").setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("storage · передача файлов").setContentText("Загрузка и проверка серверных копий")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause,"Пауза",action("pause",1))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,"Отмена",action("cancel",2)).build()
    }
    fun cancel(context:Context) {
        WorkManager.getInstance(context).cancelUniqueWork("storage-transfer")
        context.getSystemService(JobScheduler::class.java).cancel(1007)
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        clearFinishNotification(context)
    }
    @Synchronized fun clearFinishNotification(context:Context) {
        finishNotificationKey=null
        context.getSystemService(NotificationManager::class.java).cancel(FINISH_NOTIFICATION)
    }
    fun updateFinishNotification(context:Context,sessionId:String,rows:List<JSONObject>) {
        val batches=rows.filter {
            it.optString("mode")=="move" && it.optString("direction")=="upload" && it.optString("state")!="cancelled"
        }.groupBy { it.optString("move_batch") }
        val remaining=batches.values.filter { batch -> batch.all { it.optString("file_id").isNotBlank() } }
            .flatten().filter { it.optString("state") in TransferEngine.DELETION_WAIT }
        SecureStore(context).withSession { session ->
            if(session?.optString("localId")!=sessionId)return@withSession
            if(remaining.isEmpty()) { clearFinishNotification(context);return@withSession }
            if(Build.VERSION.SDK_INT>=33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)return@withSession
            showFinishNotification(context,remaining)
        }
    }
    @Synchronized private fun showFinishNotification(context:Context,pending:List<JSONObject>) {
        val key=pending.joinToString(",") { it.getString("id") }
        if(key==finishNotificationKey)return
        val manager=context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(FINISH_CHANNEL,"Завершение переноса",NotificationManager.IMPORTANCE_DEFAULT))
        val target=Intent(Intent.ACTION_VIEW,Uri.parse("storage://transfer-queue"),context,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open=PendingIntent.getActivity(context,FINISH_NOTIFICATION,target,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val message="Оригиналов на устройстве: ${pending.size}"
        val notification=NotificationCompat.Builder(context,FINISH_CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Файлы переданы. Завершите перенос").setContentText(message)
            .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build()
        manager.notify(FINISH_NOTIFICATION,notification)
        finishNotificationKey=key
    }
    fun kick(context: Context) {
        val session=SecureStore(context).read("session")?:return
        val rows=TransferDatabase(context).rows(session.getString("userId"),session.getString("baseUrl"))
        updateFinishNotification(context,session.getString("localId"),rows)
        if(rows.none { it.getString("state") in TransferEngine.RUNNABLE })return
        if(TransferEngine.wakeRunning())return
        if(Build.VERSION.SDK_INT>=34) {
            val job=JobInfo.Builder(1007,ComponentName(context,TransferJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setUserInitiated(true).build()
            try { context.getSystemService(JobScheduler::class.java).schedule(job) } catch (_: IllegalStateException) { /* Resume on the next visible user action. */ }
        } else {
            val work=OneTimeWorkRequestBuilder<TransferWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            WorkManager.getInstance(context).enqueueUniqueWork("storage-transfer",ExistingWorkPolicy.KEEP,work)
        }
    }
}

class TransferWorker(context: Context,params: WorkerParameters):Worker(context,params) {
    override fun doWork(): Result {
        setForegroundAsync(ForegroundInfo(TransferScheduler.NOTIFICATION,TransferScheduler.notification(applicationContext),ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)).get()
        return if(TransferEngine(applicationContext) { isStopped }.run()) Result.retry() else Result.success()
    }
}

class TransferJobService:JobService() {
    private val executor=Executors.newSingleThreadExecutor()
    @Volatile private var stopped=AtomicBoolean(false)
    override fun onStartJob(params: JobParameters): Boolean {
        if(Build.VERSION.SDK_INT>=34) setNotification(params,TransferScheduler.NOTIFICATION,TransferScheduler.notification(this),JOB_END_NOTIFICATION_POLICY_REMOVE)
        val cancellation=AtomicBoolean(false);stopped=cancellation
        executor.execute { val retry=TransferEngine(this) { cancellation.get() }.run(); jobFinished(params,retry) }
        return true
    }
    override fun onStopJob(params: JobParameters):Boolean { stopped.set(true);return true }
    override fun onDestroy() { stopped.set(true);executor.shutdown(); super.onDestroy() }
}

class TransferActions:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        SecureStore(context).withSession { session ->
            if(session==null || intent.action !in setOf("pause","cancel") || intent.getStringExtra("session_id")!=session.optString("localId"))return@withSession
            val db=TransferDatabase(context)
            val ids=db.rows(session.getString("userId"),session.getString("baseUrl")).map { it.getString("id") }
            val state=if(intent.action=="cancel")"cancelled" else "paused"
            db.patchAll(ids,JSONObject().put("state",state),TransferEngine.RUNNABLE)
        }
        TransferScheduler.kick(context)
    }
}
