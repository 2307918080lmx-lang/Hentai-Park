package com.hentaipark.hentai_park

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import uniffi.park_ffi.CopyCatalog
import uniffi.park_ffi.ProgressStore

internal object UnseenLibraryUpdates {
    private val chapters = MutableStateFlow(0)
    val count = chapters.asStateFlow()
    fun add(number: Int) { if (number > 0) chapters.update { it + number } }
    fun seen() { chapters.value = 0 }
}

internal const val OPEN_LIBRARY_UPDATES = "com.hentaipark.hentai_park.LIBRARY_UPDATES"
internal const val OPEN_SUBSCRIPTIONS = "com.hentaipark.hentai_park.SUBSCRIPTION_UPDATES"
private const val UPDATE_JOB = 0x504155
private const val SUBSCRIPTION_CHECK_JOB = 0x504156
private const val CHANNEL = "subscriptions"
internal fun updateSettings(context: Context): JSONObject {
    val file = File(context.filesDir, "park/settings.json")
    return if (file.exists()) JSONObject(file.readText()) else JSONObject()
}
internal fun scheduleUpdateWork(context: Context, libraryHours: Int, subscriptionHours: Int) {
    val scheduler = context.getSystemService(JobScheduler::class.java)
    val hours = listOf(libraryHours, subscriptionHours).filter { it > 0 }.minOrNull()
    if (hours == null) {
        scheduler.cancel(UPDATE_JOB)
    } else if (scheduler.getPendingJob(UPDATE_JOB)?.intervalMillis != hours * 3_600_000L) {
        scheduler.schedule(JobInfo.Builder(UPDATE_JOB, ComponentName(context, LibraryUpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(hours * 3_600_000L).setPersisted(true).build())
    }
}
internal fun scheduleSubscriptionCheck(context: Context) {
    val scheduler = context.getSystemService(JobScheduler::class.java)
    scheduler.schedule(JobInfo.Builder(SUBSCRIPTION_CHECK_JOB, ComponentName(context, LibraryUpdateJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build())
}
internal suspend fun deliverSubscriptionUpdates(context: Context, store: ProgressStore) = withContext(Dispatchers.IO) {
    val settings = updateSettings(context)
    if (!settings.optBoolean("subscriptionNotifications") || settings.optBoolean("incognito")) return@withContext
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled() || Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return@withContext
    val locale = settings.optString("language").ifBlank { context.resources.configuration.locales[0].toLanguageTag() }
    CopyCatalog(locale, null).use { copy ->
        fun tr(key: String) = copy.text(key, emptyMap())
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, tr("订阅更新"), NotificationManager.IMPORTANCE_DEFAULT))
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return@use
        }
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .setAction(OPEN_SUBSCRIPTIONS).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        repeat(500) {
            ensureActive()
            val event = store.claimSubscriptionNotification()?.let(::JSONObject) ?: return@use
            var sent = false
            try {
                val current = updateSettings(context)
                if (!current.optBoolean("subscriptionNotifications") || current.optBoolean("incognito")) return@use
                val preview = current.optBoolean("subscriptionNotificationPreview") && !current.optBoolean("appLock") && !current.optBoolean("secureScreen")
                @Suppress("DEPRECATION")
                val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
                val notification = builder.setSmallIcon(android.R.drawable.stat_notify_more).setContentTitle(tr("订阅内容有更新"))
                    .setContentText(if (preview) event.getString("title") else tr("打开应用查看更新"))
                    .setVisibility(Notification.VISIBILITY_SECRET).setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(open).build()
                manager.notify(event.getInt("id"), notification)
                sent = true
            } finally {
                store.finishSubscriptionNotification(event.getString("key"), event.getLong("claim"), sent)
            }
        }
    }
}
internal suspend fun deliverLibraryUpdates(context:Context,result:JSONObject)=withContext(Dispatchers.IO) {
    val chapters=result.optInt("chapters")
    val works=result.optInt("updated")
    if(chapters<=0 || works<=0) return@withContext
    val cfg=updateSettings(context)
    val manager=context.getSystemService(NotificationManager::class.java)
    if(cfg.optBoolean("incognito") || !manager.areNotificationsEnabled() || Build.VERSION.SDK_INT>=33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return@withContext
    val locale=cfg.optString("language").ifBlank {context.resources.configuration.locales[0].toLanguageTag()}
    CopyCatalog(locale,null).use { copy ->
        val channel="library_updates"
        if(Build.VERSION.SDK_INT>=26) manager.createNotificationChannel(NotificationChannel(channel,copy.text("书库更新",emptyMap()),NotificationManager.IMPORTANCE_DEFAULT))
        val open=PendingIntent.getActivity(context,1002,Intent(context,MainActivity::class.java)
            .setAction(OPEN_LIBRARY_UPDATES).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        val builder=if(Build.VERSION.SDK_INT>=26) Notification.Builder(context,channel) else Notification.Builder(context)
        val notice=builder.setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(copy.text("{value0} 部作品有 {value1} 个新章节",mapOf("value0" to works.toString(),"value1" to chapters.toString())))
            .setContentText(copy.text("打开应用查看更新",emptyMap())).setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true).build()
        try { manager.notify(1002,notice) } catch(_:SecurityException) { /* 通知权限可在构造期间撤回。 */ }
    }
}
internal suspend fun checkAutomaticUpdates(context: Context, store: ProgressStore) {
    val cfg = withContext(Dispatchers.IO) { updateSettings(context) }
    if (!cfg.optBoolean("adultConfirmed") || cfg.optBoolean("incognito")) return
    val proxy = cfg.optString("proxy")
    if (cfg.optInt("subscriptionUpdateHours", 6) > 0) {
        sourceCall(context, proxy) { service, request -> service.checkSubscriptions(store, false, request) }
    }
    deliverSubscriptionUpdates(context, store)
    if (cfg.optInt("libraryUpdateHours", 0) > 0 && !withContext(Dispatchers.IO) { updateSettings(context).optBoolean("incognito") }) {
        val result = sourceCall(context, proxy) { service, request -> service.checkFavorites(store, null, downloadDirectory(context,cfg.optString("downloadDirectory")), false, request) }
        val outcome=JSONObject(result)
        UnseenLibraryUpdates.add(outcome.optInt("chapters"))
        deliverLibraryUpdates(context,outcome)
    }
}
class LibraryUpdateJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = mutableMapOf<Int, Job>()
    override fun onStartJob(params: JobParameters): Boolean {
        running[params.jobId] = scope.launch {
            var retry = false
            try {
                withContext(Dispatchers.IO) { openLibrary(this@LibraryUpdateJob).use { store ->
                    if (params.jobId == SUBSCRIPTION_CHECK_JOB) {
                        val settings = updateSettings(this@LibraryUpdateJob)
                        // 新增订阅后的基线检查由系统自动执行，用户未单独发起检查。
                        if (settings.optBoolean("adultConfirmed") && !settings.optBoolean("incognito")) {
                            sourceCall(this@LibraryUpdateJob,settings.optString("proxy")) { service,request ->
                                service.checkSubscriptions(store,true,request)
                            }
                            deliverSubscriptionUpdates(this@LibraryUpdateJob,store)
                        }
                    } else checkAutomaticUpdates(this@LibraryUpdateJob,store)
                } }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { retry = true }
            running.remove(params.jobId)
            jobFinished(params, retry)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { running.remove(params.jobId)?.cancel(); return true }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
