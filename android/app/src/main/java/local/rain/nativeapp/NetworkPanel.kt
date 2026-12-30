@file:Suppress("DEPRECATION")
package local.rain.nativeapp

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.*
import android.view.Gravity
import android.view.View
import android.widget.TextView
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import java.util.concurrent.Executors

internal fun wifiBand(mhz:Int)=when(mhz) {
    in 2400..2500->"2.4 GHz"
    in 4900..5924->"5 GHz"
    in 5925..7125->"6 GHz"
    in 57000..71000->"60 GHz"
    else->""
}

internal fun radioName(type:Int,override:Int,secondaryNR:Boolean)=when(type) {
    TelephonyManager.NETWORK_TYPE_NR->"5G · NR-SA"
    TelephonyManager.NETWORK_TYPE_LTE->when {
        secondaryNR->"5G · NR-NSA（LTE + NR）"
        override in 3..5->"LTE · NR-NSA 指示"
        override in 1..2->"4G · LTE+"
        else->"4G · LTE"
    }
    3,8,9,10,15,17->"3G · UMTS / HSPA"
    5,6,12,14->"3G · EVDO / eHRPD"
    1,2,16->"2G · GSM"
    4,7->"2G · CDMA"
    18->"IWLAN"
    else->"未报告"
}

@android.annotation.TargetApi(30)
@Suppress("OVERRIDE_DEPRECATION")
private class DisplayListener(val update:(Int)->Unit):PhoneStateListener() {
    override fun onDisplayInfoChanged(info:TelephonyDisplayInfo) {update(info.overrideNetworkType)}
}

// A panel owns its radio subscription. There is no background location
// request, automatic IP lookup, Wi-Fi scan, history or address logging.
@SuppressLint("MissingPermission")
internal class NetworkPanel(private val a:RainActivity) {
    private val cm=a.getSystemService(ConnectivityManager::class.java)
    private val wifi=a.applicationContext.getSystemService(WifiManager::class.java)
    private val tel=a.getSystemService(TelephonyManager::class.java)
    private val body=a.row(true)
    private val details=a.row(true).apply{visibility=View.GONE}
    private var expanded=false
    private val fields=mutableMapOf<String,TextView>()
    private val hasRadio=a.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    private val permission=a.primary("允许查看移动网络详情") {
        val needed=mutableListOf<String>()
        if(!granted(READ_PHONE_STATE)) needed+=READ_PHONE_STATE
        if(!granted(ACCESS_FINE_LOCATION)) needed+=listOf(ACCESS_COARSE_LOCATION,ACCESS_FINE_LOCATION)
        if(needed.isNotEmpty()) a.requestPermissions(needed.toTypedArray(),71)
    }
    private val hint=a.txt("",13,muted).apply {isSingleLine=false;setLineSpacing(a.d(2).toFloat(),1f);pad(4,6)}
    private var overrideType=0
    private var subId=-1
    private var monitor:PhoneStateListener?=null
    private var manager:TelephonyManager?=null
    private var serial=0
    private var lookup:java.util.concurrent.Future<*>?=null
    private var lastNetwork:android.net.Network?=null
    private var activeRequest:HttpsRequest?=null
    private var requestNetwork:android.net.Network?=null
    private val publicLabel="本机出口"
    private val queryLabel="查本机 IP · ipwho.is"
    private var worker:java.util.concurrent.ExecutorService?=null
    private fun granted(p:String)=a.checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED
    private fun group(text:String,labels:List<String>,parent:android.widget.LinearLayout=body)=with(a) {
        parent.put(txt(text,13,sky,true).wrapLines().apply{pad(5);minimumHeight=d(32)},top=5)
        val group=row(true).apply {background=pill(19,0x322e536f,0x21ffffff);pad(13,4)}
        labels.forEachIndexed {i,label->
            if(i>0) group.put(View(a).apply {setBackgroundColor(0x1bffffff)},MATCH,1)
            val stack=a.stackLabels
            val line=row(stack).apply {minimumHeight=d(37)}
            val key=txt(label,14,muted).wrapLines()
            if(stack)line.put(key,top=7) else line.put(key,d(88),WRAP)
            val value=txt("—",14).wrapLines().apply {
                gravity=(if(stack)Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL
                pad(0,if(stack)5 else 8)
                if(label==publicLabel)minimumHeight=d(48)
            }
            fields[label]=value
            if(stack)line.put(value) else line.put(value,0,WRAP,1f)
            group.put(line)
        }
        parent.put(group)
    }
    fun show()=with(a) {
        group("当前网络",listOf("网络类型","联网状态"))
        val more=choice("查看网络详情"){}
        more.action{
            expanded=!expanded
            details.visibility=if(expanded)View.VISIBLE else View.GONE
            more.text=if(expanded)"收起网络详情" else "查看网络详情"
            // In collapsed mode do not subscribe to mobile network details.
            pause()
            start()
        }
        body.put(more,top=9)
        group("网络地址",listOf("本机 IPv4","本机 IPv6","DNS",publicLabel),details)
        fields.getValue(publicLabel).apply {text=queryLabel;setTextColor(sky);action {lookupExit()}}
        group("Wi-Fi",listOf("Wi-Fi 频段","信号强度","链路速率"),details)
        if(hasRadio) {
            group("移动网络",listOf("运营商","接入制式","蜂窝频段","蜂窝信号"),details)
            details.put(hint,top=6)
            details.put(permission.wrapLines().apply{minimumHeight=d(48);pad(12,9)},top=4)
        }
        body.put(details)
        sheet("本机网络状态",body);networkPanel=this@NetworkPanel;start()
    }
    fun start() {
        if(worker!=null) return
        worker=Executors.newFixedThreadPool(2);refresh.run()
    }
    fun pause() {
        serial++;a.handler.removeCallbacks(refresh)
        cancelLookup()
        worker?.shutdownNow();worker=null
        unregister()
    }
    private fun cancelLookup(){
        activeRequest?.cancel();activeRequest=null;requestNetwork=null
        lookup?.cancel(true);lookup=null;fields[publicLabel]?.text=queryLabel
    }
    private fun lookupExit() {
        val pool=worker?:return
        if(lookup!=null) return
        val field=fields.getValue(publicLabel)
        val network=cm.activeNetwork?:run {field.text="离线 · 点按重试";return}
        val current=serial
        val request=HttpsRequest()
        activeRequest=request;requestNetwork=network
        field.text="正在查询…"
        lookup=pool.submit {
            val result=runCatching {
                request.ensureActive()
                val connection=network.openConnection(URL("https://ipwho.is/?fields=success,ip,connection.isp,connection.org")) as HttpsURLConnection
                request.attach(connection)
                try {
                    connection.apply {
                        instanceFollowRedirects=false;useCaches=false;connectTimeout=4000;readTimeout=4000
                        setRequestProperty("User-Agent","Rain/${BuildConfig.VERSION_NAME}")
                    }
                    request.ensureActive()
                    check(connection.responseCode==200)
                    val json=JSONObject(connection.inputStream.use {it.limited(32768)}.toString(Charsets.UTF_8))
                    val ip=json.getString("ip")
                    check(json.getBoolean("success") && (android.util.Patterns.IP_ADDRESS.matcher(ip).matches() ||
                        (ip.contains(':') && ip.matches(Regex("[a-fA-F0-9:.]{2,45}")))))
                    val info=json.optJSONObject("connection")
                    val isp=info?.optString("isp")?.ifBlank {info.optString("org")}.orEmpty().filterNot {it.isISOControl()}.take(72)
                    listOf(ip,isp).filter {it.isNotBlank()}.joinToString("\n")
                }finally{request.release(connection)}
            }.getOrDefault("查询失败 · 点按重试")
            a.handler.post {
                if(current==serial && activeRequest===request) {
                    activeRequest=null;requestNetwork=null;lookup=null
                    field.text=if(network==cm.activeNetwork) result else queryLabel
                }
            }
        }
    }
    private fun unregister() {
        monitor?.let {runCatching {manager?.listen(it,PhoneStateListener.LISTEN_NONE)}}
        monitor=null;manager=null;subId=-1;overrideType=0
    }
    private fun trackSubscription() {
        val id=runCatching {if(Build.VERSION.SDK_INT>=30) SubscriptionManager.getActiveDataSubscriptionId() else SubscriptionManager.getDefaultDataSubscriptionId()}.getOrDefault(-1)
        if(manager!=null && id==subId) return
        unregister();subId=id
        manager=if(id>=0) tel?.createForSubscriptionId(id) else tel
        if(Build.VERSION.SDK_INT>=30 && granted(READ_PHONE_STATE)) {
            val listener=DisplayListener {if(it!=overrideType && worker!=null && subId==id) overrideType=it}
            runCatching {manager?.listen(listener,PhoneStateListener.LISTEN_DISPLAY_INFO_CHANGED);monitor=listener}
        }
    }
    private val refresh=object:Runnable {
        override fun run() {
            val pool=worker?:return
            if(hasRadio && expanded) trackSubscription()
            val current=serial;val tm=manager;val display=overrideType;val full=expanded
            val phone=granted(READ_PHONE_STATE);val fine=granted(ACCESS_FINE_LOCATION)
            permission.visibility=if(phone && fine) View.GONE else View.VISIBLE
            pool.submit {
                val data=linkedMapOf<String,String>()
                runCatching {network(data,full)}
                if(tm!=null) runCatching {radio(data,tm,display,phone,fine)}
                val explanation=when {
                    !phone || !fine -> "查看移动网络制式和频段需电话与精确位置权限。可跳过，不影响连接。"
                    Build.VERSION.SDK_INT>=28 && a.getSystemService(LocationManager::class.java)?.isLocationEnabled==false -> "系统定位已关闭，部分蜂窝信息可能不可用。"
                    else -> "频段以系统报告为准。NR-NSA 指示仅代表系统的 5G 标识，不能确认 NR 链路正在使用。"
                }
                a.handler.post {
                    if(serial!=current || worker==null) return@post
                    val network=cm.activeNetwork
                    if(activeRequest!=null && requestNetwork!=network)cancelLookup()
                    if(lastNetwork!=network) {
                        lastNetwork=network
                        if(activeRequest==null)fields[publicLabel]?.text=queryLabel
                    }
                    fields.forEach {(key,field)->
                        if(key==publicLabel) return@forEach
                        val value=data[key]?.takeIf {it.isNotBlank()}?:"未报告"
                        if(field.text.toString()!=value) field.text=value
                    }
                    if(hint.text.toString()!=explanation) hint.text=explanation
                    a.handler.postDelayed(this,3000)
                }
            }
        }
    }

    private fun network(out:MutableMap<String,String>,full:Boolean) {
        val active=cm.activeNetwork;val caps=cm.getNetworkCapabilities(active)
        val viaWifi=caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true
        val viaVpn=caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)==true
        out["网络类型"]=when {
            caps==null -> "离线"
            viaVpn -> "系统 VPN"
            viaWifi -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            else -> "其他网络"
        }+if(Tunnel.phase==Catalog.Phase.CONNECTED) " · Rain 已连接" else ""
        out["联网状态"]=when {caps==null->"无网络";caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)->"互联网可用";else->"未验证"}
        if(!full)return
        val link=cm.getLinkProperties(active)
        val ips=link?.linkAddresses.orEmpty().map {it.address}.filterNot {it.isLoopbackAddress || it.isLinkLocalAddress}
        fun List<java.net.InetAddress>.show()=mapNotNull {it.hostAddress?.substringBefore('%')}.distinct().joinToString("\n").ifEmpty {"—"}
        out["本机 IPv4"]=ips.filterIsInstance<Inet4Address>().show()
        out["本机 IPv6"]=ips.filterIsInstance<Inet6Address>().show()
        out["DNS"]=link?.dnsServers.orEmpty().show()
        val info=if(Build.VERSION.SDK_INT>=31) caps?.transportInfo as? WifiInfo else null
        val w=info?:runCatching {wifi?.connectionInfo}.getOrNull()
        if(w==null || (!viaWifi && w.supplicantState!=android.net.wifi.SupplicantState.COMPLETED)) {
            out["Wi-Fi 频段"]="未连接";out["信号强度"]="—";out["链路速率"]="—";return
        }
        val freq=w.frequency
        if(freq>0) out["Wi-Fi 频段"]=listOf(wifiBand(freq),"$freq MHz").filter {it.isNotEmpty()}.joinToString(" · ")
        val rssi=w.rssi
        if(rssi in -126..-1) out["信号强度"]="$rssi dBm · "+when {rssi>=-55->"强";rssi>=-67->"良好";rssi>=-75->"一般";else->"弱"}
        if(w.linkSpeed>0) out["链路速率"]="${w.linkSpeed} Mbps"
    }

    private fun radio(out:MutableMap<String,String>,tm:TelephonyManager,display:Int,phone:Boolean,fine:Boolean) {
        out["运营商"]=runCatching {tm.networkOperatorName.orEmpty().ifBlank {tm.simOperatorName.orEmpty()}}.getOrDefault("")
        val type=if(phone) runCatching {tm.dataNetworkType}.getOrDefault(0) else 0
        val cells=if(fine) runCatching {tm.allCellInfo.orEmpty().filter {it.isRegistered || (Build.VERSION.SDK_INT>=28 && it.cellConnectionStatus==CellInfo.CONNECTION_SECONDARY_SERVING)}}.getOrDefault(emptyList()) else emptyList()
        val lte=cells.filterIsInstance<CellInfoLte>().firstOrNull()
        val bands=mutableListOf<String>();val power=mutableListOf<String>()
        fun signal(name:String,dbm:Int?) {if(dbm!=null && dbm in -160..-1) power+="$name $dbm dBm"}
        val strengths=if(Build.VERSION.SDK_INT>=29 && phone) runCatching {tm.signalStrength?.cellSignalStrengths.orEmpty()}.getOrDefault(emptyList()) else emptyList()
        var secondary=false
        if(Build.VERSION.SDK_INT>=29) {
            val nr=cells.filterIsInstance<CellInfoNr>().firstOrNull()
            secondary=nr?.cellConnectionStatus==CellInfo.CONNECTION_SECONDARY_SERVING
            val identity=nr?.cellIdentity as? CellIdentityNr
            if(Build.VERSION.SDK_INT>=30) identity?.bands?.filter {it>0}?.forEach {bands+="n$it"}
            if(bands.isEmpty()) identity?.nrarfcn?.takeIf {it in 0..3279165}?.let {bands+="NR-ARFCN $it"}
            val strength=(nr?.cellSignalStrength as? CellSignalStrengthNr)?:strengths.filterIsInstance<CellSignalStrengthNr>().firstOrNull()
            signal("NR",strength?.ssRsrp)
        }
        val count=bands.size
        if(Build.VERSION.SDK_INT>=30) lte?.cellIdentity?.bands?.filter {it>0}?.forEach {bands+="B$it"}
        if(count==bands.size) lte?.cellIdentity?.earfcn?.takeIf {it in 0..262143}?.let {bands+="EARFCN $it"}
        signal("LTE",lte?.cellSignalStrength?.dbm?:strengths.filterIsInstance<CellSignalStrengthLte>().firstOrNull()?.dbm)
        if(power.isEmpty()) signal("",strengths.firstOrNull()?.dbm)
        out["接入制式"]=if(!phone) "需电话权限" else radioName(type,display,secondary)
        out["蜂窝频段"]=if(!fine) "需精确位置权限" else bands.distinct().joinToString(" · ")
        out["蜂窝信号"]=if(!phone && power.isEmpty()) "需电话权限" else power.joinToString("\n").trim()
    }
}

fun RainActivity.networkSheet()=NetworkPanel(this).show()
