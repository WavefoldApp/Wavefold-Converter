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
    val ready: Boolean = false, val installBlocked: Boolean = false,
    val dismissedTags: Set<String> = emptySet(), val requestedTag: String? = null
)

internal object AppUpdates {
    private const val CHANNEL = "wavefold_updates"
    private const val JOB = 7210
    private const val NOTIFICATION = 7211
    const val EXTRA_UPDATE_TAG = "app.wavefold.converter.UPDATE_TAG"
    private const val INTERVAL = UpdatePolicy.BACKGROUND_INTERVAL_MS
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
        mutable.value=UpdateSnapshot(enabled=pref.getBoolean("enabled",true),beta=beta,installed=installed,
            dismissedTags=pref.getStringSet("dismissed_tags",emptySet()).orEmpty().toSet())
        initialized=true
        if(mutable.value.enabled) schedule(c)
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
        update { it.copy(beta=value,newest=null,checked=false,ready=false,installBlocked=false,requestedTag=null) }
        scope.launch { check(c,true) }
    }
    fun manual(context:Context) { scope.launch { check(context.applicationContext,true) } }

    /** MainActivity owns the returned job; its timer stops when the app is no longer visible. */
    fun foreground(context:Context):Job {
        val c=context.applicationContext
        return scope.launch {
            while(isActive) {
                check(c,false,foreground=true)
                delay(UpdatePolicy.FOREGROUND_INTERVAL_MS)
            }
        }
    }
    fun requestPopup(tag:String) {
        // A notification invocation can arrive before discovery. It cannot introduce an offer.
        if(tag.startsWith("v") && UpdatePolicy.parse(tag)!=null)
            update { it.copy(requestedTag=tag) }
    }
    fun dismissPopup(context:Context,tag:String) {
        synchronized(this) {
            if(mutable.value.newest?.tag!=tag) return
            // Retain both stable and beta dismissals across channel changes; bound persistent data.
            val dismissed=(mutable.value.dismissedTags+tag).sortedByDescending(UpdatePolicy::parse).take(32).toSet()
            prefs(context).edit().putStringSet("dismissed_tags",dismissed).apply()
            update { it.copy(dismissedTags=dismissed,requestedTag=null) }
            context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        }
    }
    private fun schedule(c:Context) {
        val scheduler=c.getSystemService(JobScheduler::class.java)
        // Replace a persisted job from older versions with the new cadence.
        if(scheduler.getPendingJob(JOB)?.intervalMillis!=INTERVAL) {
            scheduler.schedule(JobInfo.Builder(JOB,ComponentName(c,UpdateCheckService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                .setPeriodic(INTERVAL).build())
        }
    }
    private fun connection(url:URL):HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            connectTimeout=12000;readTimeout=12000;instanceFollowRedirects=false;useCaches=false
            setRequestProperty("Cache-Control","no-cache")
            setRequestProperty("User-Agent","Wavefold-Converter-Updates")
        }

    private data class CachedOffer(val candidate:UpdatePolicy.Candidate?)

    /** The selected release alone is cached, scoped to the selected release channel. */
    private fun readCache(c:Context,beta:Boolean):CachedOffer? {
        val p=prefs(c)
        if(p.getLong("last_success",0)<=0L || p.getBoolean("cache_beta",beta)!=beta) return null
        val tag=p.getString("tag",null) ?: return CachedOffer(null)
        val offer=UpdatePolicy.candidate(tag,p.getBoolean("pre",false),
            "Wavefold-Converter-${tag.removePrefix("v")}.apk",p.getString("url","").orEmpty(),p.getString("digest",null),p.getLong("size",0))
            ?: return null
        return CachedOffer(offer)
    }

    private fun publishOffer(c:Context,installed:String,beta:Boolean,offer:UpdatePolicy.Candidate?,fresh:Boolean=true) {
        update {
            if(it.beta!=beta) it else it.copy(installed=installed,newest=offer,checked=true,failed=it.failed && !fresh,
                ready=it.ready && it.newest==offer,installBlocked=it.installBlocked && it.newest==offer)
        }
        if(offer!=null && mutable.value.beta==beta && mutable.value.enabled) notifyNew(c,offer)
    }

    suspend fun check(context:Context,force:Boolean,foreground:Boolean=false) = mutex.withLock {
        val c=context.applicationContext
        val p=prefs(c)
        if(!force && !p.getBoolean("enabled",true)) return@withLock
        if(mutable.value.progress!=null) return@withLock
        val now=System.currentTimeMillis()
        val beta=mutable.value.beta
        val installed=current(c).versionName.orEmpty()
        val cached=readCache(c,beta)
        if(!UpdatePolicy.shouldFetch(now,p.getLong("last_attempt",0),p.getLong("last_success",0),
                p.getLong("retry_at",0),force,foreground)) {
            // Display a previously verified offer even during the network throttle.
            if(cached!=null) publishOffer(c,installed,beta,UpdatePolicy.newest(installed,beta,listOfNotNull(cached.candidate)),fresh=false)
            if(p.getLong("retry_at",0)>now) update { it.copy(failed=true) }
            return@withLock
        }
        p.edit().putLong("last_attempt",now).apply()
        update { it.copy(checking=true,failed=false) }
        try {
            val cn=connection(URL(UpdatePolicy.API))
            var etag:String?=null
            val raw=try {
                cn.setRequestProperty("Accept","application/vnd.github+json")
                // A manual check or release-channel switch must fetch the full list.
                if(!force && cached!=null && p.contains("cache_beta"))
                    p.getString("etag",null)?.let { cn.setRequestProperty("If-None-Match",it) }
                val code=cn.responseCode
                etag=cn.getHeaderField("ETag")?.takeIf { it.length<=1024 }
                if(code==403 || code==429) {
                    p.edit().putLong("retry_at",UpdatePolicy.rateLimitRetryAt(System.currentTimeMillis(),
                        cn.getHeaderField("Retry-After"),cn.getHeaderField("X-RateLimit-Remaining"),
                        cn.getHeaderField("X-RateLimit-Reset"))).apply()
                    error("GitHub update check rate-limited")
                }
                if(code==304) {
                    require(!force && cached!=null)
                    null
                } else {
                    require(code==200) { "GitHub update check failed" }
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
                }
            } finally { cn.disconnect() }
            val offer=if(raw==null) UpdatePolicy.newest(installed,beta,listOfNotNull(cached?.candidate))
            else {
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
                UpdatePolicy.newest(installed,beta,list)
            }
            currentCoroutineContext().ensureActive()
            if(mutable.value.beta!=beta) return@withLock
            val edit=p.edit().putLong("last_success",System.currentTimeMillis())
                .putBoolean("cache_beta",beta).remove("retry_at")
            if(etag!=null) edit.putString("etag",etag)
            else if(raw!=null) edit.remove("etag") // 304 may omit an unchanged ETag.
            if(offer==null) edit.remove("tag").remove("digest").remove("url").remove("size").remove("pre")
            else edit.putString("tag",offer.tag).putString("digest",offer.sha256).putString("url",offer.url)
                .putLong("size",offer.bytes).putBoolean("pre",offer.prerelease)
            edit.apply()
            publishOffer(c,installed,beta,offer)
        } catch(e:CancellationException) {
            // Leaving the app during the request should not suppress the first check on return.
            p.edit().remove("last_attempt").apply()
            throw e
        }
        catch(_:Exception) {
            if(!currentCoroutineContext().isActive) {
                p.edit().remove("last_attempt").apply()
                currentCoroutineContext().ensureActive()
            }
            // Regular failures use the one-minute resume throttle; the server rate-limit timer
            // above also applies to manual checks. Preserve access to previously found offers.
            if(cached!=null) publishOffer(c,installed,beta,UpdatePolicy.newest(installed,beta,listOfNotNull(cached.candidate)),fresh=false)
            update { it.copy(failed=true) }
        }
        finally { update { it.copy(checking=false) } }
    }

    @SuppressLint("MissingPermission")
    private fun notifyNew(c:Context,offer:UpdatePolicy.Candidate) {
        val p=prefs(c)
        if(p.getString("notified",null)==offer.tag || offer.tag in mutable.value.dismissedTags ||
            Build.VERSION.SDK_INT>=33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return
        val nm=c.getSystemService(NotificationManager::class.java)
        if(!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL,c.getString(R.string.update_title),NotificationManager.IMPORTANCE_DEFAULT))
        if(nm.getNotificationChannel(CHANNEL)?.importance==NotificationManager.IMPORTANCE_NONE) return
        val open=PendingIntent.getActivity(c,NOTIFICATION,Intent(c,MainActivity::class.java)
            .putExtra(EXTRA_UPDATE_TAG,offer.tag).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification=Notification.Builder(c,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(c.getString(R.string.update_available,offer.tag)).setContentText(c.getString(R.string.update_notice))
            .setContentIntent(open).setAutoCancel(true).build()
        nm.notify(NOTIFICATION,notification)
        p.edit().putString("notified",offer.tag).apply()
    }

    fun download(context:Context) {
        val c=context.applicationContext
        val candidate=synchronized(this) {
            if(mutable.value.progress!=null || mutable.value.ready || mutable.value.checking || ConversionSession.state.value.running) return
            val selected=mutable.value.newest ?: return
            update { it.copy(progress=0f,failed=false,ready=false,installBlocked=false) }
            selected
        }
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
        if(!mutable.value.ready || mutable.value.checking || ConversionSession.state.value.running) return
        val apk=File(c.cacheDir,"updates/verified.apk")
        scope.launch {
            val valid=runCatching { apk.isFile && verifyPackage(c,apk,offer) }.getOrDefault(false)
            if(!valid) { update { it.copy(ready=false,failed=true) };return@launch }
            withContext(Dispatchers.Main) {
                if(ConversionSession.state.value.running || mutable.value.newest!=offer || !mutable.value.ready) return@withContext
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
