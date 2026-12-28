package app.wavefold.converter

import android.Manifest
import android.annotation.SuppressLint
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
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.net.URL
import java.net.HttpURLConnection
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

internal data class UpdateSnapshot(
    val enabled: Boolean = true, val beta: Boolean = true, val installed: String = "",
    val checking: Boolean = false, val newest: UpdatePolicy.Candidate? = null,
    val checked: Boolean = false, val failed: Boolean = false, val progress: Float? = null,
    val ready: Boolean = false, val installBlocked: Boolean = false
)

internal object AppUpdates {
    private const val CHANNEL = "wavefold_updates"
    private const val JOB = 7210
    private const val NOTIFICATION = 7211
    private const val INTERVAL = 12L * 60 * 60 * 1000
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(UpdateSnapshot())
    val state = mutable.asStateFlow()
    private var initialized = false
    private fun prefs(c:Context)=c.getSharedPreferences("app_updates",Context.MODE_PRIVATE)
    private fun update(transform:(UpdateSnapshot)->UpdateSnapshot) {
        synchronized(this) { mutable.value=transform(mutable.value) }
    }
    private fun current(c:Context):PackageInfo = @Suppress("DEPRECATION") c.packageManager.getPackageInfo(c.packageName,0)
    @Synchronized fun initialize(context:Context) {
        if(initialized) return
        val c=context.applicationContext
        val installed=current(c).versionName.orEmpty()
        val pref=prefs(c)
        val beta=pref.getBoolean("beta",UpdatePolicy.parse(installed)?.prerelease==true)
        mutable.value=UpdateSnapshot(enabled=pref.getBoolean("enabled",true),beta=beta,installed=installed)
        initialized=true
        if(mutable.value.enabled) {
            schedule(c)
            scope.launch { check(c,false) }
        }
    }
    fun enable(context:Context, enabled:Boolean) {
        val c=context.applicationContext
        prefs(c).edit().putBoolean("enabled",enabled).apply()
        update { it.copy(enabled=enabled) }
        if(enabled) { schedule(c); scope.launch { check(c,true) } }
        else c.getSystemService(JobScheduler::class.java).cancel(JOB)
    }
    fun beta(context:Context,value:Boolean) {
        val c=context.applicationContext
        prefs(c).edit().putBoolean("beta",value).apply()
        update { it.copy(beta=value,newest=null,checked=false,ready=false,installBlocked=false) }
        scope.launch { check(c,true) }
    }
    fun manual(context:Context) { scope.launch { check(context.applicationContext,true) } }
    private fun schedule(c:Context) {
        val scheduler=c.getSystemService(JobScheduler::class.java)
        if(scheduler.getPendingJob(JOB)==null) {
            scheduler.schedule(JobInfo.Builder(JOB,ComponentName(c,UpdateCheckService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                .setPeriodic(INTERVAL).build())
        }
    }
    private fun connection(url:URL):HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            connectTimeout=12000;readTimeout=12000;instanceFollowRedirects=false
            setRequestProperty("User-Agent","Wavefold-Converter-Updates")
        }

    suspend fun check(context:Context,force:Boolean) = mutex.withLock {
        val c=context.applicationContext
        val p=prefs(c)
        if(!force && !p.getBoolean("enabled",true)) return@withLock
        // Use a short throttle after a failed connection and a longer one during normal startup.
        val now=System.currentTimeMillis()
        if(!force && now-p.getLong("last_attempt",0) in 0 until 60_000L) return@withLock
        if(!force && now-p.getLong("last_success",0) in 0 until INTERVAL) {
            restoreCached(c)
            return@withLock
        }
        p.edit().putLong("last_attempt",now).apply()
        update { it.copy(checking=true,failed=false) }
        try {
            val installed=current(c).versionName.orEmpty()
            val cn=connection(URL(UpdatePolicy.API))
            val raw=try {
                cn.setRequestProperty("Accept","application/vnd.github+json")
                if(cn.responseCode!=200) error("GitHub update check failed")
                cn.inputStream.use { input ->
                    val buffer=ByteArray(8192);val out=java.io.ByteArrayOutputStream()
                    var total=0
                    while(true) {
                        currentCoroutineContext().ensureActive()
                        val count=input.read(buffer);if(count<0) break
                        total+=count;require(total<=2*1024*1024);out.write(buffer,0,count)
                    }
                    out.toString(Charsets.UTF_8.name())
                }
            } finally { cn.disconnect() }
            val array=JSONArray(raw)
            val list=ArrayList<UpdatePolicy.Candidate>()
            for(i in 0 until array.length()) {
                val r=array.optJSONObject(i) ?: continue
                if(r.optBoolean("draft",true)) continue
                val assets=r.optJSONArray("assets") ?: continue
                for(j in 0 until assets.length()) {
                    val a=assets.optJSONObject(j) ?: continue
                    if(a.optString("state")!="uploaded") continue
                    UpdatePolicy.candidate(r.optString("tag_name"),r.optBoolean("prerelease"),
                        a.optString("name"),a.optString("browser_download_url"),a.optString("digest"),a.optLong("size"))
                        ?.let(list::add)
                }
            }
            val offer=UpdatePolicy.newest(installed,mutable.value.beta,list)
            update { it.copy(installed=installed,newest=offer,checked=true,failed=false,
                ready=it.ready && it.newest==offer,installBlocked=false) }
            val edit=p.edit().putLong("last_success",now)
            if(offer==null) edit.remove("tag").remove("digest").remove("url").remove("size").remove("pre")
            else edit.putString("tag",offer.tag).putString("digest",offer.sha256).putString("url",offer.url)
                .putLong("size",offer.bytes).putBoolean("pre",offer.prerelease)
            edit.apply()
            if(offer!=null && mutable.value.enabled) notifyNew(c,offer)
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { update { it.copy(failed=true) } }
        finally { update { it.copy(checking=false) } }
    }

    private fun restoreCached(c:Context) {
        val p=prefs(c); val tag=p.getString("tag",null) ?: run { update { it.copy(checked=true) };return }
        val offer=UpdatePolicy.candidate(tag,p.getBoolean("pre",false),
            "Wavefold-Converter-${tag.removePrefix("v")}.apk",p.getString("url","").orEmpty(),p.getString("digest",null),p.getLong("size",0))
            ?: return
        val selected=UpdatePolicy.newest(current(c).versionName.orEmpty(),mutable.value.beta,listOf(offer))
        update { it.copy(newest=selected,checked=true) }
        if(selected!=null && mutable.value.enabled) notifyNew(c,selected)
    }

    @SuppressLint("MissingPermission")
    private fun notifyNew(c:Context,offer:UpdatePolicy.Candidate) {
        val p=prefs(c)
        if(p.getString("notified",null)==offer.tag ||
            Build.VERSION.SDK_INT>=33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return
        val nm=c.getSystemService(NotificationManager::class.java)
        if(!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL,c.getString(R.string.update_title),NotificationManager.IMPORTANCE_DEFAULT))
        if(nm.getNotificationChannel(CHANNEL)?.importance==NotificationManager.IMPORTANCE_NONE) return
        val open=PendingIntent.getActivity(c,0,Intent(c,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification=Notification.Builder(c,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(c.getString(R.string.update_available,offer.tag)).setContentText(c.getString(R.string.update_notice))
            .setContentIntent(open).setAutoCancel(true).build()
        nm.notify(NOTIFICATION,notification)
        p.edit().putString("notified",offer.tag).apply()
    }

    fun download(context:Context) {
        val c=context.applicationContext
        val candidate=mutable.value.newest?:return
        if(mutable.value.progress!=null) return
        update { it.copy(progress=0f,failed=false,ready=false,installBlocked=false) }
        scope.launch {
            val dir=File(c.cacheDir,"updates").apply{mkdirs()}
            val part=File(dir,"unverified.apk")
            val apk=File(dir,"verified.apk")
            try {
                part.delete();apk.delete()
                val url=URL(candidate.url)
                val digest=MessageDigest.getInstance("SHA-256")
                var connection=connection(url)
                var redirects=0
                try {
                    while(connection.responseCode in 300..399) {
                        require(redirects++<5)
                        val next=URL(connection.url,connection.getHeaderField("Location")?:error("Missing redirect"))
                        require(next.protocol=="https" && UpdatePolicy.allowedDownloadHost(next.host) && next.port in listOf(-1,443))
                        connection.disconnect();connection=connection(next)
                    }
                    require(connection.responseCode==200)
                    connection.inputStream.use { input -> part.outputStream().use { output ->
                        val buffer=ByteArray(64*1024);var total=0L;var last=0L
                        while(true) {
                            currentCoroutineContext().ensureActive()
                            val n=input.read(buffer);if(n<0) break
                            total+=n;require(total<=candidate.bytes && total<=UpdatePolicy.MAX_BYTES)
                            digest.update(buffer,0,n);output.write(buffer,0,n)
                            if(total-last>=256*1024) {last=total;update { it.copy(progress=(total.toFloat()/candidate.bytes).coerceIn(0f,.99f)) }}
                        }
                        require(total==candidate.bytes)
                    }}
                } finally {connection.disconnect()}
                require(hex(digest.digest())==candidate.sha256)
                require(verifyPackage(c,part,candidate))
                require(part.renameTo(apk))
                if(mutable.value.newest!=candidate) {apk.delete();return@launch}
                update { it.copy(ready=true) }
            } catch(_:Exception) { update { it.copy(failed=true,ready=false) } }
            finally {part.delete();update { it.copy(progress=null) }}
        }
    }

    private fun hex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it.toInt() and 255)}
    @Suppress("DEPRECATION")
    private fun verifyPackage(c:Context,file:File,offer:UpdatePolicy.Candidate):Boolean {
        val pm=c.packageManager
        val flags=if(Build.VERSION.SDK_INT>=28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive=pm.getPackageArchiveInfo(file.absolutePath,flags)?:return false
        val installed=pm.getPackageInfo(c.packageName,flags)
        fun signers(info:PackageInfo):Set<String> {
            val raw=if(Build.VERSION.SDK_INT>=28) info.signingInfo?.apkContentsSigners else info.signatures
            return raw.orEmpty().map{hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))}.toSet()
        }
        fun code(info:PackageInfo)=if(Build.VERSION.SDK_INT>=28) info.longVersionCode else info.versionCode.toLong()
        return archive.packageName==c.packageName && c.packageName=="app.wavefold.converter" &&
            archive.versionName==offer.tag.removePrefix("v") && code(archive)>code(installed) &&
            signers(archive)==setOf(UpdatePolicy.CERT) && signers(installed)==setOf(UpdatePolicy.CERT)
    }

    fun install(context:Context) {
        val c=context.applicationContext
        val offer=mutable.value.newest?:return
        if(!mutable.value.ready || ConversionSession.state.value.running) return
        val apk=File(c.cacheDir,"updates/verified.apk")
        scope.launch {
            val valid=runCatching { apk.isFile && verifyPackage(c,apk,offer) }.getOrDefault(false)
            if(!valid) { update { it.copy(ready=false,failed=true) };return@launch }
            withContext(Dispatchers.Main) {
                if(ConversionSession.state.value.running) return@withContext
                if(!c.packageManager.canRequestPackageInstalls()) {
                    update { it.copy(installBlocked=true) }
                    runCatching { c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { update { s -> s.copy(failed=true) } }
                } else {
                    val uri=FileProvider.getUriForFile(c,"${c.packageName}.updates",apk)
                    val intent=Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { c.startActivity(intent) }.onFailure { update { s -> s.copy(failed=true) } }
                }
            }
        }
    }

}

class UpdateCheckService:JobService() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var check:Job?=null
    @Volatile private var active:JobParameters?=null
    override fun onStartJob(params:JobParameters):Boolean {
        AppUpdates.initialize(applicationContext)
        active=params
        check=scope.launch { try { AppUpdates.check(applicationContext,false) } finally { if(active===params){active=null;jobFinished(params,false)} } }
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean { active=null;check?.cancel();return false }
    override fun onDestroy(){scope.cancel();super.onDestroy()}
}
