package local.rain.nativeapp

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.Intent
import android.content.pm.PackageInstaller
import java.lang.ref.WeakReference
import android.os.Build
import java.io.File
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.ZipFile
import javax.net.ssl.HttpsURLConnection

@Suppress("DEPRECATION")
private fun PackageInfo.signerHash():String {
    val signatures=if(Build.VERSION.SDK_INT>=28)signingInfo?.apkContentsSigners else signatures
    return requireNotNull(signatures?.singleOrNull()).toByteArray().digestHex()
}
@Suppress("DEPRECATION")
private val identityFlag get()=if(Build.VERSION.SDK_INT>=28)PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

@Suppress("DEPRECATION")
private fun Context.currentApp():CurrentApp {
    val pkg=packageManager.getPackageInfo(packageName,identityFlag)
    val hash=File(applicationInfo.sourceDir).inputStream().use{streamPackage(it,null).second}
    return CurrentApp(packageName,BuildConfig.VERSION_CODE.toLong(),pkg.signerHash(),Build.VERSION.SDK_INT,
        Build.SUPPORTED_ABIS.toSet(),hash)
}

@Suppress("DEPRECATION")
private fun Context.inspectFile(file:File,signature:Pair<Long,String>):AppRelease {
    val pkg=requireNotNull(packageManager.getPackageArchiveInfo(file.absolutePath,identityFlag))
    val version=if(Build.VERSION.SDK_INT>=28)pkg.longVersionCode else pkg.versionCode.toLong()
    val arch=ZipFile(file).use{zip->
        val lib=zip.getEntry("lib/arm64-v8a/libraincore.so")
        if(lib!=null && lib.size>0)"arm64-v8a" else "unknown"
    }
    return AppRelease(pkg.packageName,version,requireNotNull(pkg.versionName),requireNotNull(pkg.applicationInfo).minSdkVersion,
        arch,pkg.signerHash(),signature.second,signature.first,"","")
}

internal class UpdateCheck(private val a:RainActivity) {
    private val ctx=a.applicationContext
    internal var installer:Installer=SystemInstaller(ctx)
    private var staged:Int?=null
    private var waiting:Int?=null
    private var confirming:Int?=null
    private var owner:android.app.Dialog?=null
    private val handoffTimeout=Runnable {
        if(waiting!=null) {
            cancel()
            status="无法打开系统安装界面"
            if(a.foreground && a.dialog===owner && owner?.isShowing==true)a.updatePage()
        }
    }
    private val worker=Executors.newSingleThreadExecutor()
    private val prefs=ctx.getSharedPreferences("rain-app-update",Context.MODE_PRIVATE)
    val url get()=BuildConfig.RAIN_UPDATE_URL
    val last get()=prefs.getLong("success",0L)
    val lastCode get()=prefs.getLong("version",0L)
    private var job:Future<*>?=null
    private class Request(val connection:HttpsURLConnection) {
        private val closed=java.util.concurrent.atomic.AtomicBoolean()
        fun close(){if(closed.compareAndSet(false,true))connection.disconnect()}
    }
    private var active:Request?=null
    @Volatile private var ticket=0L
    var busy=false
        private set
    var status=""
        private set
    var available:AppRelease?=null
        private set
    private val cache by lazy {File(ctx.cacheDir,"rain-check").apply{mkdirs()}}
    var downloading=false
        private set
    init{
        if(releaseUrl(url)!=null) worker.execute {
            cache.listFiles()?.filter{it.isFile && it.name.startsWith("candidate-")}?.forEach{it.delete()}
        }
    }
    private fun discard() {
        a.handler.removeCallbacks(handoffTimeout)
        val session=synchronized(this){staged.also{staged=null}}?:waiting
        waiting=null
        if(session!=null)worker.execute{installer.abandon(session)}
    }
    fun cancel() {
        if(!busy)return
        ++ticket
        val conn=synchronized(this){active.also{active=null}}
        job?.cancel(true)
        discard()
        if(conn!=null)Thread{runCatching{conn.close()}}.apply{isDaemon=true;start()}
        status="已取消"
        busy=false
        a.journal.basic("update",if(downloading)"已取消更新下载" else "已取消应用检查")
    }
    fun leave(popup:android.app.Dialog) {
        if(popup!==owner)return
        cancel()
        owner=null
        available=null
        status=""
    }
    fun show(popup:android.app.Dialog?) {owner=popup}
    fun close(){
        cancel()
        if(InstallResult.listener?.get()===this)InstallResult.listener=null
        worker.shutdown()
    }
    private fun visible()=a.foreground && !a.isFinishing && !a.isDestroyed && a.dialog===owner && owner?.isShowing==true


    private fun valid(id:Long)=id==ticket && !Thread.currentThread().isInterrupted
    private fun <T> fromNetwork(link:SystemLink,uri:URI,limit:Long,id:Long,hops:Int=0,reader:(java.io.InputStream)->T):T {
        check(valid(id) && a.updateLink()==link)
        val request=Request(requireNotNull(link.net).openConnection(uri.toURL()) as HttpsURLConnection)
        try {
            synchronized(this){check(valid(id));active=request}
            check(valid(id) && a.updateLink()==link)
            val redirect:((URI)->T)?=if(url==GITHUB_FEED && hops<2) {
                { next -> fromNetwork(link,next,limit,id,hops+1,reader) }
            }else null
            return readChannel(request.connection,limit,request::close,redirect,reader)
        } finally {
            synchronized(this){if(active===request)active=null}
            request.close()
        }
    }
    private fun begin(label:String,download:Boolean=false,op:(Long)->()->Unit) {
        if(busy)return
        val id=++ticket
        busy=true
        status=label
        downloading=download
        a.updatePage()
        job=worker.submit {
            val result=runCatching{op(id)}
            a.handler.post {
                if(!valid(id) || a.isDestroyed)return@post
                if(!visible()){cancel();return@post}
                busy=false
                result.mapCatching{it()}.onFailure{
                    busy=false
                    discard()
                    status=when(it){
                        is java.net.SocketTimeoutException -> if(download)"下载超时，请稍后重试" else "检查超时，请稍后重试"
                        is java.io.IOException -> "更新失败，请稍后重试"
                        else -> "更新验证失败"
                    }
                    a.journal.basic("update",status,problem=true)
                }
                if(!busy && visible())a.updatePage()
            }
        }
    }

    fun checkRemote(link:SystemLink) {
        val endpoint=releaseUrl(url)?:return
        if(busy)return
        confirming=null
        available=null
        begin("正在检查更新…"){id->
            val text=fromNetwork(link,endpoint,262800,id){it.limited(262800)}.toString(Charsets.UTF_8)
            val next=AppRelease.read(text)
            val verdict=compareRelease(ctx.currentApp(),next,lastCode,prefs.getString("hash","").orEmpty())
            val done:()->Unit={
                val accepted=verdict==UpdateVerdict.SAME || verdict==UpdateVerdict.NEW
                status=when(verdict){
                    UpdateVerdict.SAME->"已是最新版本"
                    UpdateVerdict.NEW->"发现新版本 "+appVersion(next.version,next.code)
                    else->"更新验证失败"
                }
                if(accepted){
                    if(verdict==UpdateVerdict.NEW)available=next
                    prefs.edit().putLong("success",System.currentTimeMillis())
                        .putLong("version",next.code).putString("hash",next.sha).apply()
                }
                a.journal.basic("update",verdict.message,problem=!accepted)
            }
            done
        }
    }
    fun download(link:SystemLink,next:AppRelease) {
        val endpoint=releaseAsset(releaseUrl(url)?:return,next)
        if(busy || next!=available || link!=a.updateLink())return
        begin("正在下载更新…",download=true){id->
            val tmp=File.createTempFile("candidate-",".apk",cache)
            try {
                val info=fromNetwork(link,endpoint,next.size,id){src->
                    tmp.outputStream().use{streamPackage(src,it,next.size){valid(id)}}
                }
                check(info.first==next.size && next.sha==info.second && valid(id))
                val actual=ctx.inspectFile(tmp,info)
                check(next.sameFile(actual) && compareRelease(ctx.currentApp(),actual)==UpdateVerdict.NEW && valid(id))
                val session=installer.stage(tmp,next){valid(id)}
                val keep=synchronized(this) {
                    if(valid(id)){staged=session;true}else false
                }
                if(!keep){installer.abandon(session);throw InterruptedException()}
            } finally {tmp.delete()}
            val done:()->Unit={
                check(visible() && valid(id))
                val session=requireNotNull(staged)
                waiting=session
                staged=null
                InstallResult.listener=WeakReference(this)
                busy=true
                a.handler.postDelayed(handoffTimeout,15000)
                installer.submit(session)
            }
            done
        }
    }

    @Suppress("DEPRECATION")
    internal fun receiveInstall(id:Int,state:Int,data:Intent):Boolean {
        if(id!=waiting && id!=confirming)return false
        if(state==PackageInstaller.STATUS_PENDING_USER_ACTION && id==confirming)return true
        a.handler.removeCallbacks(handoffTimeout)
        if(id==waiting){
            waiting=null
            busy=false
        }
        if(state==PackageInstaller.STATUS_PENDING_USER_ACTION){
            val prompt=if(Build.VERSION.SDK_INT>=33)data.getParcelableExtra(Intent.EXTRA_INTENT,Intent::class.java)
                else data.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if(prompt!=null && visible() && runCatching{a.startActivity(prompt)}.isSuccess){
                confirming=id
                available=null
                status=""
                a.journal.basic("update","安装包已验证，已交给系统确认")
                if(visible())a.updatePage()
                return true
            }
            worker.execute{installer.abandon(id)}
        }
        confirming=null
        status=when(state){
            PackageInstaller.STATUS_SUCCESS->"更新完成"
            PackageInstaller.STATUS_FAILURE_ABORTED->"已取消安装"
            PackageInstaller.STATUS_FAILURE_BLOCKED->"系统已阻止安装"
            PackageInstaller.STATUS_FAILURE_STORAGE->"存储空间不足"
            PackageInstaller.STATUS_PENDING_USER_ACTION->"无法打开系统安装界面"
            else->"安装失败"
        }
        a.journal.basic("update",status,problem=state!=PackageInstaller.STATUS_SUCCESS && state!=PackageInstaller.STATUS_FAILURE_ABORTED)
        if(visible())a.updatePage()
        return true
    }
}
