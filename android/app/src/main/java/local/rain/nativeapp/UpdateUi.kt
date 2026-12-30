package local.rain.nativeapp

import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.content.Context

internal const val NOTIFICATIONS=73

internal fun RainActivity.updatePage() {
    val box=row(true)
    val u=updates
    box.put(note("Rain "+appVersion(BuildConfig.VERSION_NAME,BuildConfig.VERSION_CODE.toLong()),sky,17))
    when {
        u.busy -> {
            box.put(note(u.status))
            box.put(choice(if(u.downloading)"取消下载" else "取消检查",danger){u.cancel();updatePage()},top=8)
        }
        releaseUrl(u.url)==null -> box.put(note("测试版暂未开放在线更新"))
        else -> {
            if(u.status.isNotBlank())box.put(note(u.status))
            val next=u.available?.takeIf{it.code>BuildConfig.VERSION_CODE}
            if(next!=null){
                box.put(note(next.changes))
                box.put(primary("下载更新 · "+packageSize(next.size)){
                    authorizeNetwork("下载更新",u.url){link->u.download(link,next)}
                },MATCH,d(52),top=8)
            }else{
                box.put(primary("检查更新"){
                    authorizeNetwork("检查更新",u.url){u.checkRemote(it)}
                },MATCH,d(52),top=10)
            }
        }
    }
    sheet("应用更新",box)
    u.show(dialog)
}

// The synchronous Android network snapshot has no per-UID blocked bit.
// Require agreement with our latest callback before accessing the channel.
internal fun RainActivity.updateLink():SystemLink? {
    val link=SystemLink.current(this)
    val p=link.policy
    val observed=device.network
    if(link.net==null || p.unusable || !p.validated || !observed.canMeasure ||
        observed.handle!=p.handle || observed.revision!=p.revision || !Tunnel.networkReady)return null
    val tunnel=Tunnel.bearer?.policy
    if(tunnel!=null && (tunnel.unusable || !tunnel.validated || tunnel.revision!=p.revision))return null
    return link
}
private fun RainActivity.authorizeNetwork(title:String,url:String,go:(SystemLink)->Unit) {
    val link=updateLink()
    if(link==null){notice("当前网络不可用");return}
    val p=link.policy
    val host=releaseUrl(url)?.host?:return
    val cost=if(p.metered)" · 计费网络" else ""
    confirmAction(title,"本次直连 $host$cost，不经过节点。","继续",back={updatePage()}){
        if(updateLink()!=link || updates.url!=url){notice("网络或渠道已变化，请重新确认");updatePage()}
        else go(link)
    }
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
