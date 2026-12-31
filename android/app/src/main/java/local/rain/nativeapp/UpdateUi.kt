package local.rain.nativeapp

import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.InetSocketAddress
import java.net.Proxy
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.content.Context

internal const val NOTIFICATIONS=73

internal fun RainActivity.updatePage() {
    val u=updates
    val next=u.available?:return
    val box=row(true)
    box.put(note("Rain "+appVersion(next.version,next.code),sky,17))
    box.put(note(next.changes))
    val progress=u.status.takeIf{it.isNotBlank()}?.let{note(it)}
    if(progress!=null)box.put(progress)
    val action=if(u.busy)choice("取消下载",danger){u.cancel();updatePage()}
    else primary("下载更新 · "+packageSize(next.size)){u.download(next)}
    action.wrapLines()
    action.minimumHeight=d(52)
    sheet("应用更新",box,footer=action)
    u.show(dialog,progress)
}

internal class UpdateRoute(val link:SystemLink,val node:UpdateNode?=null,val proxy:Proxy?=null) {
    fun matches(other:UpdateRoute?)=other!=null && sameLink(other.link) && proxy==other.proxy &&
        node?.feed===other.node?.feed && node?.index==other.node?.index
    fun sameLink(other:SystemLink?)=other!=null && link.net==other.net && link.policy.revision==other.policy.revision
}

// Rain excludes its own UID from the VPN. Use the live node or the enabled
// selection, even before the user has started the VPN. Never start a tunnel.
internal fun RainActivity.updateRoute():UpdateRoute? {
    if(BuildConfig.RAIN_UPDATE_URL!=GITHUB_FEED)return updateLink()?.let{UpdateRoute(it)}
    val live=Tunnel.session?.takeIf {Tunnel.phase==Catalog.Phase.CONNECTED && it.mode!=2}
    val node=if(live!=null)UpdateNode(live.feed,live.index) else {
        val selected=catalog.current
        val feed=selected?.source?.takeIf{it.enabled}?.feed
        val index=feed?.servers?.indexOfFirst {it.id==selected.id}?:-1
        if(feed!=null && index>=0 && feed.sealedNodes.isNotEmpty())UpdateNode(feed,index) else null
    }
    if(node!=null) {
        updateLink(throughNode=true)?.let{return UpdateRoute(it,node)}
        // An external VPN can be the only default network visible to this UID.
        return systemUpdateProxy()?.takeIf{it.link.policy.transport=="VPN"}
    }
    return systemUpdateProxy()
}

// With no Rain profile, only an explicitly configured OS proxy or another
// active VPN can carry a GitHub request. Do not retry a failed node directly.
internal fun RainActivity.systemUpdateProxy():UpdateRoute? {
    val cm=getSystemService(ConnectivityManager::class.java)
    val net=cm.activeNetwork?:return null
    val caps=cm.getNetworkCapabilities(net)?:return null
    val vpn=caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    if((vpn && Tunnel.phase!=Catalog.Phase.OFF) || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))return null
    val link=SystemLink.from(net,caps,cm.getLinkProperties(net),false,allowVpn=vpn)
    if(link.policy.unusable)return null
    if(vpn)return UpdateRoute(link)
    if(!allowsUpdate(link.policy,device.network,Tunnel.bearer?.policy,throughNode=true))return null
    val p=cm.defaultProxy?:return null
    val host=p.host?.takeIf {it.isNotBlank()}?:return null
    if(p.port !in 1..65535)return null
    return UpdateRoute(link,proxy=Proxy(Proxy.Type.HTTP,InetSocketAddress.createUnresolved(host,p.port)))
}

// The synchronous Android network snapshot has no per-UID blocked bit.
// Require agreement with our latest callback before accessing the channel.
internal fun RainActivity.updateLink(throughNode:Boolean=false):SystemLink? {
    val link=SystemLink.current(this)
    if(link.net==null || !Tunnel.networkReady ||
        !allowsUpdate(link.policy,device.network,Tunnel.bearer?.policy,throughNode))return null
    return link
}

internal fun RainActivity.notificationPage(){
    val manager=getSystemService(NotificationManager::class.java)
    val enabled=manager.areNotificationsEnabled()
    val disabled=manager.getNotificationChannel("tunnel")?.importance==NotificationManager.IMPORTANCE_NONE
    val box=row(true)
    val prompt=when {
        !enabled ->"Rain 通知未开启"
        disabled ->"连接通知已关闭"
        else ->"已允许通知"
    }
    box.put(note(prompt,sky,16))
    val prefs=getSharedPreferences("rain-native",Context.MODE_PRIVATE)
    if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED &&
        !prefs.getBoolean("askedNotification",false)){
        box.put(primary("允许连接通知"){
            prefs.edit().putBoolean("askedNotification",true).apply()
            dialog?.dismiss()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),NOTIFICATIONS)
        },MATCH,d(52),top=8)
    } else box.put(choice("系统通知设置"){
        val intent=Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,packageName)
        runCatching{startActivity(intent);dialog?.dismiss()}.onFailure{notice("请在系统设置里管理 Rain 通知")}
    },top=8)
    sheet("连接通知",box)
}
