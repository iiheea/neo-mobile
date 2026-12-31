package local.rain.nativeapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import java.lang.ref.WeakReference
import android.os.Build
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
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
    // Process lifetime only. Returning from Home, changing tabs or recreating
    // an Activity does not repeat a completed cold-start check.
    private companion object { val process=StartupUpdate() }
    private val ctx=a.applicationContext
    internal var installer:Installer=SystemInstaller(ctx)
    private var staged:Int?=null
    private var waiting:Int?=null
    private var confirming:Int?=null
    private var owner:android.app.Dialog?=null
    private var progress:TextView?=null
    private var afterPermission:AppRelease?=null
    private var refreshOnResume=false
    private val handoffTimeout=Runnable {
        if(waiting!=null) {
            cancel()
            status="无法打开系统安装界面"
            if(a.foreground && a.dialog===owner && owner?.isShowing==true)a.updatePage()
        }
    }
    private val worker=Executors.newSingleThreadExecutor()
    private val core=CoreWorker(ctx)
    private val prefs=ctx.getSharedPreferences("rain-app-update",Context.MODE_PRIVATE)
    private val url get()=BuildConfig.RAIN_UPDATE_URL
    private val endpoint=releaseUrl(url)
    private var row:TextView?=null
    private var feedback:TextView?=null
    private var route:UpdateRoute?=null
    private var queued=false
    // The tunnel watches physical bearers. While waiting for a proxy, also
    // observe the default network so an external VPN or HTTP proxy can appear.
    private val connectivity=ctx.getSystemService(ConnectivityManager::class.java)
    private var watching=false
    private val changed=Runnable{if(watching && a.foreground)routeChanged()}
    private val proxyChange=object:BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) {
            // A global proxy change need not change a network's link properties.
            // Use the OS snapshot, never proxy parameters from an intent.
            if(intent.action==android.net.Proxy.PROXY_CHANGE_ACTION) {
                a.handler.removeCallbacks(changed)
                a.handler.post(changed)
            }
        }
    }
    private val observer=object:ConnectivityManager.NetworkCallback() {
        override fun onLost(network:Network)=refresh()
        override fun onCapabilitiesChanged(network:Network,caps:NetworkCapabilities)=refresh()
        override fun onLinkPropertiesChanged(network:Network,properties:LinkProperties)=refresh()
        private fun refresh(){
            a.handler.removeCallbacks(changed)
            a.handler.post(changed)
        }
    }
    private fun watch(on:Boolean) {
        if(on==watching)return
        if(on) {
            watching=true
            runCatching{connectivity.registerDefaultNetworkCallback(observer,a.handler)}
            val filter=IntentFilter(android.net.Proxy.PROXY_CHANGE_ACTION)
            runCatching{
                if(Build.VERSION.SDK_INT>=33)ctx.registerReceiver(proxyChange,filter,Context.RECEIVER_NOT_EXPORTED)
                else ctx.registerReceiver(proxyChange,filter)
            }
        } else {
            watching=false
            runCatching{connectivity.unregisterNetworkCallback(observer)}
            runCatching{ctx.unregisterReceiver(proxyChange)}
            a.handler.removeCallbacks(changed)
        }
    }
    private val startup=Runnable {
        queued=false
        if(a.foreground && process.pending && !busy && endpoint!=null) {
            val path=a.updateRoute()
            if(path==null)watch(true) else checkRemote(path,endpoint)
        }
    }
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
    val available get()=process.available
    private val cache by lazy {File(ctx.cacheDir,"rain-check").apply{mkdirs()}}
    private var downloading=false
    init{
        if(endpoint!=null) worker.execute {
            cache.listFiles()?.filter{it.isFile && it.name.startsWith("candidate-")}?.forEach{it.delete()}
        }
    }
    fun routeChanged() {
        a.updateBadge(available!=null)
        if(busy && route?.matches(a.updateRoute())==false) {
            cancel()
            if(visible())a.updatePage()
        }
        if(queued || busy || !process.pending || endpoint==null)return
        queued=true
        a.handler.postDelayed(startup,450)
    }
    fun detachRow() {
        row?.text=BuildConfig.VERSION_NAME
        row=null
        resetFeedback()
    }
    private fun resetFeedback(){
        feedback?.text=BuildConfig.VERSION_NAME
        feedback=null
    }
    fun pause() {
        watch(false)
        a.handler.removeCallbacks(startup)
        queued=false
        detachRow()
        if(busy && downloading)refreshOnResume=true
        cancel()
    }
    fun resume() {
        val next=afterPermission
        afterPermission=null
        if(refreshOnResume) {
            refreshOnResume=false
            if(visible())a.updatePage()
        }
        if(next!=null && visible() && canInstall())download(next,fromSettings=true)
    }
    fun open(value:TextView) {
        if(endpoint==null){value.text="未开放";return}
        resetFeedback()
        if(available!=null && !busy) {
            status=""
            a.updatePage()
            return
        }
        if(busy && downloading)return
        row=value
        value.text="检查中…"
        if(busy)return
        val path=a.updateRoute()
        if(path==null) {
            value.text=if(a.catalog.current==null)"暂无代理" else "网络不可用"
            feedback=value
            row=null
            return
        }
        checkRemote(path,endpoint)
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
        core.stop()
        route=null
        detachRow()
        discard()
        if(conn!=null)Thread{runCatching{conn.close()}}.apply{isDaemon=true;start()}
        watch(false)
        status="已取消"
        busy=false
        if(downloading)a.journal.basic("update","已取消更新下载")
    }
    fun leave(popup:android.app.Dialog) {
        if(popup!==owner)return
        cancel()
        owner=null
        progress=null
        afterPermission=null
        refreshOnResume=false
        status=""
    }
    fun show(popup:android.app.Dialog?,label:TextView?) {owner=popup;progress=label}
    fun close(){
        pause()
        if(InstallResult.listener?.get()===this)InstallResult.listener=null
        worker.shutdown()
    }
    private fun visible()=a.foreground && !a.isFinishing && !a.isDestroyed && a.dialog===owner && owner?.isShowing==true


    private fun valid(id:Long)=id==ticket && !Thread.currentThread().isInterrupted
    private fun transfer(path:UpdateRoute,uri:URI,limit:Long,id:Long,out:OutputStream,hops:Int=0):Pair<Long,String> {
        val link=path.link
        if(path.node!=null) {
            return core.fetchUpdate(path.node,link,uri,limit,out){valid(id) && path.sameLink(a.updateLink(throughNode=true))}
        }
        fun connected()=valid(id) && if(url==GITHUB_FEED)path.matches(a.systemUpdateProxy()) else a.updateLink()==link
        check(connected())
        val network=requireNotNull(link.net)
        val conn=if(path.proxy!=null)network.openConnection(uri.toURL(),path.proxy) else network.openConnection(uri.toURL())
        val request=Request(conn as HttpsURLConnection)
        try {
            synchronized(this){check(valid(id));active=request}
            check(connected())
            val redirect:((URI)->Pair<Long,String>)?=if(url==GITHUB_FEED && hops<2) {
                { next -> transfer(path,next,limit,id,out,hops+1) }
            }else null
            return readChannel(request.connection,limit,request::close,redirect) {input->
                streamPackage(input,out,limit){valid(id)}
            }.also {check(connected())}
        } finally {
            synchronized(this){if(active===request)active=null}
            request.close()
        }
    }
    private fun begin(path:UpdateRoute,download:Boolean=false,op:(Long)->()->Unit) {
        if(busy)return
        val id=++ticket
        busy=true
        route=path
        watch(path.node==null && url==GITHUB_FEED)
        status=if(download)"正在下载 0%" else ""
        downloading=download
        if(download)a.updatePage()
        job=worker.submit {
            val result=runCatching{op(id)}
            a.handler.post {
                if(!valid(id) || a.isDestroyed)return@post
                if(!a.foreground || (download && !visible())){cancel();return@post}
                watch(false)
                route=null
                busy=false
                result.mapCatching{it()}.onFailure{
                    busy=false
                    discard()
                    status=when(it){
                        is java.net.SocketTimeoutException -> if(download)"下载超时" else "检查超时"
                        is java.io.IOException,is ImportFailure -> if(download)"下载失败" else "检查失败"
                        else -> "验证失败"
                    }
                    a.journal.basic("update",status,problem=true)
                }
                if(!download) {
                    process.finished()
                    a.updateBadge(available!=null)
                    val target=row
                    row=null
                    if(target!=null) {
                        target.text=if(available==null)status else BuildConfig.VERSION_NAME
                        if(available==null)feedback=target
                        if(available!=null && target.isShown && a.dialog==null && !a.isFinishing) {
                            status=""
                            a.updatePage()
                        }
                    }
                }else if(!busy && visible())a.updatePage()
            }
        }
    }

    private fun checkRemote(path:UpdateRoute,feed:URI) {
        if(busy)return
        resetFeedback()
        begin(path){id->
            val manifest=ByteArrayOutputStream()
            transfer(path,feed,262800,id,manifest)
            val next=AppRelease.read(manifest.toString("UTF-8"))
            releaseAsset(feed,next)
            val previous=prefs.getLong("version",0L)
            val verdict=compareRelease(ctx.currentApp(),next,previous,prefs.getString("hash","").orEmpty())
            val done:()->Unit={
                val accepted=verdict==UpdateVerdict.SAME || verdict==UpdateVerdict.NEW
                status=when(verdict){
                    UpdateVerdict.SAME->"已是最新版本"
                    UpdateVerdict.NEW->""
                    UpdateVerdict.OLD->if(next.code>=previous)"暂无更新" else "验证失败"
                    else->"验证失败"
                }
                if(accepted){
                    process.accept(verdict,next)
                    prefs.edit().putLong("success",System.currentTimeMillis())
                        .putLong("version",next.code).putString("hash",next.sha).apply()
                }
                a.journal.basic("update",verdict.message,problem=!accepted,node=path.node?.id?:0)
            }
            done
        }
    }
    private fun canInstall()=runCatching{ctx.packageManager.canRequestPackageInstalls()}.getOrDefault(false)
    fun download(next:AppRelease,fromSettings:Boolean=false) {
        if(busy || next!=available || !visible() || afterPermission!=null)return
        val asset=releaseAsset(endpoint?:return,next)
        val path=a.updateRoute()
        if(path==null){status=if(a.catalog.current==null)"暂无代理" else "网络不可用";a.updatePage();return}
        // Wait for the user's choice before spending data. Some installers
        // discard the entire staged APK when they open Settings themselves.
        if(!fromSettings && !canInstall()) {
            afterPermission=next
            val intent=Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.fromParts("package",ctx.packageName,null))
            if(runCatching{a.startActivity(intent)}.isSuccess)return
            afterPermission=null // OEM without a settings activity: let PackageInstaller handle it.
        }
        begin(path,download=true){id->
            val tmp=File.createTempFile("candidate-",".apk",cache)
            try {
                val info=tmp.outputStream().use{file->
                    val sink=UpdateOutput(file,next.size){percent->
                        a.handler.post{
                            if(valid(id) && busy && visible()){
                                status=if(percent==100)"正在验证…" else "正在下载 $percent%"
                                progress?.text=status
                            }
                        }
                    }
                    transfer(path,asset,next.size,id,sink)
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
                status=""
                a.journal.basic("update","安装包已验证，已交给系统确认")
                owner?.dismiss()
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
