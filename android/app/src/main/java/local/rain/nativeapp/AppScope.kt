package local.rain.nativeapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.os.UserHandle
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executor

// The system applies VPN membership at the UID boundary. A store listing,
// translated label, or domain observed in a request cannot identify an app.
internal enum class AppMode { ALL, ONLY, EXCEPT }

internal data class AppIdentity(val id:String,val uid:Int,val installed:Long,val signer:String){
    init {
        require(id.length in 3..255 && packageId.matches(id) && uid>0 && installed>0 && certificate.matches(signer))
    }
    companion object{
        private val packageId=Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
        private val certificate=Regex("[0-9a-f]{64}")
    }
}

internal data class AppScope(val mode:AppMode=AppMode.ALL,val entries:List<AppIdentity> = emptyList()) {
    init {
        require(entries.size<=512 && (mode==AppMode.ALL)==entries.isEmpty())
        require(entries.distinctBy{it.id}.size==entries.size && entries.distinctBy{it.uid}.size==entries.size)
    }
    val limited get()=mode!=AppMode.ALL
    val label get()=when(mode){
        AppMode.ALL->"默认范围"
        AppMode.ONLY->"仅 ${entries.size} 个应用"
        AppMode.EXCEPT->"已排除 ${entries.size} 个应用"
    }
    fun encode():String {
        val rows=JSONArray()
        for(app in entries)rows.put(JSONArray().put(app.id).put(app.uid).put(app.installed).put(app.signer))
        return JSONArray().put(1).put(mode.name).put(rows).toString()
    }
    fun invalid(lookup:(String)->AppIdentity?)=entries.filter{lookup(it.id)!=it}
    fun verify(self:String,blocked:Boolean,lookup:(String)->AppIdentity?){
        if(limited && blocked)throw ImportFailure("系统限制 VPN 以外的连接，请在已选应用中恢复默认")
        // Validate the complete selection before invoking any Builder methods.
        if(entries.any{it.id==self || lookup(it.id)!=it})
            throw ImportFailure("所选应用已变化，请检查设置中的已选应用")
    }
    fun bind(self:String,blocked:Boolean,lookup:(String)->AppIdentity?,
             include:(String)->Unit,exclude:(String)->Unit){
        verify(self,blocked,lookup)
        when(mode){
            AppMode.ONLY->entries.forEach{include(it.id)}
            else->{exclude(self);entries.forEach{exclude(it.id)}}
        }
    }
    companion object{
        fun read(s:String):AppScope{
            val body=JSONArray(s)
            require(body.length()==3 && body.getInt(0)==1)
            val rows=body.getJSONArray(2)
            require(rows.length()<=512)
            return AppScope(AppMode.valueOf(body.getString(1)),List(rows.length()){i->
                val a=rows.getJSONArray(i)
                require(a.length()==4)
                AppIdentity(a.getString(0),a.getInt(1),a.getLong(2),a.getString(3))
            })
        }
    }
}

internal fun userApp(uid:Int,own:Int,sameProfile:Boolean,shared:Boolean,enabled:Boolean):Boolean =
    uid!=own && sameProfile && !shared && enabled

private fun Context.eligibleApp(info:android.content.pm.ApplicationInfo,shared:Boolean):Boolean =
    info.packageName!=packageName && Process.isApplicationUid(info.uid) &&
        userApp(info.uid,Process.myUid(),UserHandle.getUserHandleForUid(info.uid)==Process.myUserHandle(),
            shared,info.enabled) && packageManager.checkPermission(android.Manifest.permission.INTERNET,info.packageName)==PackageManager.PERMISSION_GRANTED

@Suppress("DEPRECATION")
internal fun Context.appIdentity(id:String):AppIdentity?=runCatching {
    val pm=packageManager
    val modern=Build.VERSION.SDK_INT>=28
    val p=pm.getPackageInfo(id,if(modern)PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
    val app=requireNotNull(p.applicationInfo)
    require(p.packageName==id && app.packageName==id && eligibleApp(app,p.sharedUserId!=null))
    require(pm.getPackagesForUid(app.uid)?.singleOrNull()==id)
    val signatures=if(modern)p.signingInfo?.apkContentsSigners else p.signatures
    val hash=requireNotNull(signatures?.singleOrNull()).toByteArray().digestHex()
    AppIdentity(id,app.uid,p.firstInstallTime,hash)
}.getOrNull()

internal object AppScopes {
    private const val PURPOSE="app-scope-v1"
    private fun location(c:Context)=File(c.noBackupFilesDir,"application-scope")
    fun hasSaved(c:Context)=location(c).exists()
    private fun load(f:File):AppScope {
        if(!f.exists())return AppScope()
        val text=f.inputStream().use{it.limited(524288)}.toString(Charsets.US_ASCII)
        return AppScope.read(LinkStore.open(text,PURPOSE)).also{require(it.limited)}
    }
    @Synchronized fun read(c:Context):AppScope=try{load(location(c))}
        catch(_:Exception){throw ImportFailure("无法读取已选应用，请在设置中核对")}
    // This build only reads a restriction from an older preview. Never apply
    // a new list. Removal must match the exact profile shown to the user.
    @Synchronized fun reset(c:Context,old:AppScope?) {
        check(Tunnel.phase==Catalog.Phase.OFF)
        val file=location(c)
        if(old==null)require(runCatching{read(c)}.isFailure)
        else check(old.limited && read(c)==old)
        check(Tunnel.phase==Catalog.Phase.OFF && file.delete())
        File(file.parentFile,"application-scope.pending").delete()
    }
}

// Observe changes only for a running, explicitly restricted VPN. During
// a regular in-place update the final installed identity is checked again.
internal class AppScopeWatch(private val c:Context,private val scope:AppScope,
                             private val executor:Executor,private val changed:()->Unit):BroadcastReceiver(),AutoCloseable{
    @Volatile private var open=false
    fun start(){
        if(!scope.limited)return
        val filter=IntentFilter().apply{
            addAction(Intent.ACTION_PACKAGE_REMOVED);addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED);addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        if(Build.VERSION.SDK_INT>=33)c.registerReceiver(this,filter,Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION")c.registerReceiver(this,filter)
        open=true
    }
    override fun onReceive(context:Context,intent:Intent){
        if(!open)return
        val selected=scope.entries.find{it.id==intent.data?.schemeSpecificPart}?:return
        if(intent.action==Intent.ACTION_PACKAGE_REMOVED){
            if(!intent.getBooleanExtra(Intent.EXTRA_REPLACING,false))changed()
            return
        }
        try{executor.execute{if(open && c.appIdentity(selected.id)!=selected && open)changed()}}
        catch(_:java.util.concurrent.RejectedExecutionException){if(open)changed()}
    }
    override fun close(){
        if(open){open=false;runCatching{c.unregisterReceiver(this)}}
    }
}

private fun VpnService.limitedScopeBlocked(scope:AppScope):Boolean=try{
    scope.limited && Build.VERSION.SDK_INT>=29 && isLockdownEnabled
}catch(_:Exception){throw ImportFailure("无法核对系统限制，请检查已选应用")}

internal fun VpnService.verifyApps(scope:AppScope){
    scope.verify(packageName,limitedScopeBlocked(scope),::appIdentity)
}

internal fun VpnService.bindApps(builder:VpnService.Builder,scope:AppScope){
    try{
        scope.bind(packageName,limitedScopeBlocked(scope),::appIdentity,
            {builder.addAllowedApplication(it)},{builder.addDisallowedApplication(it)})
    }catch(e:ImportFailure){throw e}
    catch(_:Exception){throw ImportFailure("系统未接受已选应用，请检查后重新连接")}
}
