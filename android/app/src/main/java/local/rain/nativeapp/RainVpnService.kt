package local.rain.nativeapp

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import local.rain.nativeapp.Catalog.Phase
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal fun deliverDescriptor(channel:LocalSocket,descriptor:android.os.ParcelFileDescriptor) {
    check(channel.peerCredentials.uid==android.os.Process.myUid())
    channel.setFileDescriptorsForSend(arrayOf(descriptor.fileDescriptor))
    channel.outputStream.write(byteArrayOf(1))
}

internal class Session(val feed:Feed,val index:Int,val mode:Int) {
    val nodeId=feed.servers[index].id
    val key=UUID.randomUUID().toString()
    var started=0L
    var wall=0L
    fun startTimer() {started=SystemClock.elapsedRealtime();wall=System.currentTimeMillis()}
    var latency=0
    @Volatile var checkedOn:LinkPolicy?=null
    // A service error after connect is not another successful preflight.
    // Never refresh an old green result on a later disconnect or cancellation.
    fun measurement(node:Node,current:NetworkInfo,failed:Boolean):Int? {
        val link=checkedOn?:return null
        if(mode==2 || latency==0 || latency==-12 || failed!=(latency<0))return null
        if(link.unusable || !link.validated || !current.canMeasure ||
            link.handle!=current.handle || link.revision!=current.revision)return null
        if(node.id!=nodeId || node.source.feed?.updated!=feed.updated || node.measuredAt>wall)return null
        return latency
    }
    @Volatile var preflightDetails=""
    var preflight=-1L
    val gate=CommitGuard()
    @Volatile var commit=-1L
    var candidate=false
    var checkingCommit=false
    var permission=""
    val backup get()=permission.isNotEmpty()
    // The user's chosen node survives temporary backup and mode changes.
    // A subsequent explicit node selection has no restore target.
    var restoreNode:Int?=null
    var allowed:(()->Boolean)?=null
    var result:((Boolean,Int)->Unit)?=null
    var loggedGeneration=0L
    fun trace(book:LogBook?,title:String,open:Boolean=false,problem:Boolean=false,confirmed:Boolean=false) {
        if(book==null || book.generation!=loggedGeneration)return
        val now=SystemClock.elapsedRealtime()
        val steps=buildList {
            if(preflight>=0)add("预检 ${preflight-started} ms")
            if(commit>=0 && preflight>=0)add("交接 ${commit-preflight} ms")
            if(commit>=0 && !open)add(if(confirmed)"提交至确认 ${now-commit} ms" else "提交后等待 ${now-commit} ms")
            if(latency>0)add("网页响应 $latency ms")
            if(backup)add("指定备用，仅本次连接")
        }
        book.basic(if(candidate)"switch" else "connect",title,key,node=nodeId,mode=mode,code=minOf(0,latency),
            problem=problem,data=listOf(steps.joinToString(" · "),preflightDetails)
                .filter{it.isNotEmpty()}.joinToString("\n"),duration=now-started,open=open,at=wall,elapsed=started)
    }
    fun raw()=feed.outbounds().getString(index)
    fun withMode(newMode:Int)=Session(feed,index,newMode).also {it.restoreNode=restoreNode}
}

// Foreground service and UI share a process. Never persist an "on" flag:
// after process death a stale selection cannot re-establish a VPN by itself.
internal object Tunnel {
    var session:Session?=null
        private set
    @Volatile var phase=Phase.OFF
        private set
    var listener:((String?,Session?)->Unit)?=null
    var onRates:(()->Unit)?=null
    var stopService:(()->Unit)?=null
    var replaceStarting:((Session)->Unit)?=null
    var prepareNode:((Session)->Unit)?=null
    var checkSites:((String,List<Int>)->Unit)?=null
    var siteResult:((SiteReply)->Unit)?=null
    var pending:Session?=null
        private set
    val rates=TunnelRates()
    @Volatile var bearer:SystemLink?=null
    var id=""
    var resources=""
    var rules=0L
    var activeRules=RouteConfig()
    var apps=AppScope()
    var temporary:Map<String,String> = emptyMap()
    var applyPersonal:((RouteConfig,Map<String,String>,(Boolean)->Unit)->Unit)?=null
    var flags=0
    var capture:((Long)->Unit)?=null
    var cancelCandidate:((String)->Unit)?=null
    var review:((String,Boolean)->Unit)?=null
    var reviewReply:((String,Int,List<Int>)->Unit)?=null
    var book:LogBook?=null
    var networkMessage:String?=null
    var networkBusy=false
    @Volatile var networkReady=true
    var networkVersion=0L
    fun network(status:String?,pending:Boolean=false,usable:Boolean=true) {
        networkMessage=status
        networkBusy=pending
        networkReady=usable && !pending
        listener?.invoke(null,null)
    }
    fun start(c:Context,s:Session) {
        if(phase==Phase.CONNECTED) return
        val journal=LogBook.get(c)
        if(phase==Phase.WAIT) session?.trace(journal,"已改选其他线路")
        book=journal;id=s.key;flags=0
        journal.starting(s.key)
        s.startTimer()
        s.loggedGeneration=journal.generation
        s.trace(journal,"连接预检中",true)
        session=s;phase=Phase.WAIT;listener?.invoke(null,null)
        replaceStarting?.let {it(s);return}
        try {
            c.startForegroundService(Intent(c,RainVpnService::class.java).setAction(s.key))
        } catch(_:Exception) {finish(s,"无法启动 VPN 服务")}
    }
    fun switchTo(s:Session) {
        if(phase!=Phase.CONNECTED || s.mode !in 0..2) return
        if(!networkReady) {listener?.invoke(networkMessage?:"请先检查当前网络",null);return}
        val submit=prepareNode?:return
        pending?.let{if(it.gate.withdraw())it.trace(book,"已改选其他线路")}
        s.candidate=true
        if(s.backup)s.restoreNode=session?.restoreNode?:session?.nodeId
        s.checkedOn=bearer?.policy
        s.startTimer()
        s.loggedGeneration=book?.generation?:0L
        s.trace(book,"候选预检中",true)
        pending=s
        listener?.invoke(null,null)
        submit(s)
    }
    fun rejected(s:Session,reason:String) {
        if(pending!==s) return
        s.trace(book,reason,false,true)
        pending=null
        listener?.invoke("$reason，已保留原连接",s)
        s.result?.invoke(false,s.latency)
        s.result=null;s.allowed=null
    }
    fun applied(c:Context,s:Session) {
        if(phase!=Phase.CONNECTED) return
        session=s;flags=0
        s.trace(book,"切换已确认",confirmed=true)
        if(pending===s) pending=null
        if(s.restoreNode==null)c.getSharedPreferences("rain-subscriptions",Context.MODE_PRIVATE).edit().putInt("selected",s.nodeId).apply()
        c.getSharedPreferences("rain-native",Context.MODE_PRIVATE).edit().putInt("mode",s.mode).apply()
        listener?.invoke(null,s)
        s.result?.invoke(true,s.latency)
        s.result=null;s.allowed=null
    }
    fun connected(s:Session,ms:Int) {
        if(session!==s) return
        if(s.mode!=2) s.latency=ms
        book?.session(true)
        s.trace(book,"隧道已建立",confirmed=true)
        rates.reset(SystemClock.elapsedRealtime());phase=Phase.CONNECTED;listener?.invoke(null,s)
    }
    fun stop() {
        val s=session?:return
        stopService?.invoke()
        finish(s,null)
    }
    fun finish(s:Session,error:String?,taskRemoved:Boolean=false) {
        if(session!==s) return
        pending?.trace(book,"切换未完成",false,true)
        val label=if(taskRemoved)"任务已移除，连接已结束" else if(phase==Phase.WAIT)"已取消连接" else "连接已结束"
        if(phase==Phase.WAIT) s.trace(book,error?:label,false,error!=null)
        else book?.basic("connect",error?:label,problem=error!=null,data=resources)
        resources=""
        capture=null;cancelCandidate=null
        book?.session(false)
        review=null;reviewReply=null
        applyPersonal=null;temporary=emptyMap();activeRules=RouteConfig();apps=AppScope()
        book=null;id="";flags=0;rules=0L
        stopService=null;replaceStarting=null;prepareNode=null;checkSites=null;pending=null
        bearer=null;networkMessage=null;networkBusy=false;networkReady=true;networkVersion=0L
        session=null;phase=Phase.OFF;rates.reset(0);listener?.invoke(error,s)
    }
}

class RainVpnService:VpnService() {
    private val ui=Handler(Looper.getMainLooper())
    private val worker=Executors.newSingleThreadExecutor()
    private val writer=Executors.newSingleThreadExecutor()
    // Entries are added on the main thread in serial commit order.
    private val committing=linkedMapOf<String,Session>()
    private val checks=mutableMapOf<String,Runnable>()
    private val owners=java.util.concurrent.ConcurrentHashMap<String,Int>()
    private val journal by lazy{LogBook.get(this)}
    private val core by lazy {CoreWorker(this)}
    private var job:Future<*>?=null
    @Volatile private var running:Session?=null
    private var networkWatch:NetworkWatch?=null
    private var epoch:NetworkEpoch?=null
    private var networkTimeout:Runnable?=null
    private var netKey=""
    private var ruleKey=""
    private var onRules:((Boolean)->Unit)?=null
    private fun publishRules(s:Session,address:String,config:RouteConfig,temp:Map<String,String>,result:(Boolean)->Unit) {
        val map=config.personal+temp
        if(running!==s || onRules!=null || map.size>128 || config.pack!=Tunnel.activeRules.pack){result(false);return}
        val key=UUID.randomUUID().toString()
        ruleKey=key
        val timeout=Runnable {
            if(running===s && ruleKey==key) {
                // A lost acknowledgment could otherwise leave a hidden direct exception.
                shutdown(s,"未确认站点设置，已停止连接")
            }
        }
        onRules={ok->
            ui.removeCallbacks(timeout)
            if(ok){Tunnel.activeRules=config;Tunnel.temporary=temp}
            ruleKey="";onRules=null
            result(ok)
        }
        ui.postDelayed(timeout,5000)
        writer.execute {
            if(running===s)runCatching{core.send(address,"personal",key,emptyList(),null,null,personal=map)}
                .onFailure{ui.post{shutdown(s,"无法应用站点设置")}}
        }
    }
    private fun monitor(s:Session,address:String,initial:SystemLink) {
        val gate=NetworkEpoch(initial.policy)
        epoch=gate
        Tunnel.bearer=initial
        Tunnel.networkVersion=1L
        fun sendNetwork(next:SystemLink,version:Long) {
            if(running!==s || epoch!==gate || !gate.pending || gate.issued!=version) return
            val key=UUID.randomUUID().toString()
            netKey=key
            writer.execute {
                if(running===s) runCatching{core.send(address,"network",key,emptyList(),null,null,next,version)}.onFailure{
                    ui.post {shutdown(s,"无法通知内核，连接已结束")}
                }
            }
            networkTimeout?.let(ui::removeCallbacks)
            val retry=Runnable {
                if(running!==s || epoch!==gate || !gate.pending || gate.issued!=version) return@Runnable
                if(gate.retry(version)) sendNetwork(next,version)
                else Tunnel.network("网络更新未确认，请重新连接",false,false)
            }
            networkTimeout=retry
            ui.postDelayed(retry,1800L)
        }
        val changed:(SystemLink)->Unit=change@{ next->
            if(running!==s || epoch!==gate) return@change
            Tunnel.bearer=next
            val p=next.policy
            if(gate.offer(p)) {
                val pending=Tunnel.pending
                if(pending!=null && pending.gate.withdraw()) Tunnel.rejected(pending,"网络已变化，已取消切换")
                Tunnel.flags=0
                journal.basic("network",p.status?:"正在更新原线路",revision=gate.issued,problem=p.unusable,
                    data=if(p.privateDns)"私人 DNS" else "系统解析")
                Tunnel.network(p.status?:"正在更新原线路",true,false)
                sendNetwork(next,gate.issued)
            } else if(!gate.pending) Tunnel.network(p.status,false,!p.unusable)
        }
        networkWatch=NetworkWatch(this,ui,changed)
        if(networkWatch?.start()!=true) {
            Tunnel.network("网络监听不可用，换网后请重连",false,false)
        } else if(android.os.Build.VERSION.SDK_INT<31) changed(SystemLink.current(this))
    }
    private fun notifyState(connected:Boolean) {
        val channel="tunnel"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel,"VPN 连接",NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null,null);enableVibration(false);setShowBadge(false)
            })
        val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open=PendingIntent.getActivity(this,0,Intent(this,RainActivity::class.java),flags)
        val stop=PendingIntent.getService(this,1,Intent(this,RainVpnService::class.java).setAction("stop"),flags)
        val n=Notification.Builder(this,channel).setSmallIcon(R.drawable.ic_power)
            .setContentTitle(if(connected) "Rain · 已连接" else "Rain · 正在连接")
            .setContentText(listOf("规则模式","全局模式","直连模式")[requireNotNull(Tunnel.session).mode]+
                if(connected && Tunnel.apps.limited)" · "+Tunnel.apps.label else "")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null,"断开",stop).build()).build()
        startForeground(42,n)
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val s=Tunnel.session
        when {
            intent?.action=="stop" -> {Tunnel.stop();stopSelf()}
            s==null || intent?.action!=s.key -> {if(running==null) stopSelf(startId)}
            running==null -> begin(s)
        }
        return START_NOT_STICKY
    }
    private fun begin(s:Session) {
        running=s
        owners.clear();owners[s.key]=s.nodeId
        networkWatch?.close();networkWatch=null
        job?.cancel(true);core.stop()
        Tunnel.stopService={shutdown(s,null)}
        Tunnel.replaceStarting=::begin
        try {
            notifyState(false)
            job=worker.submit {connect(s)}
        } catch(_:Exception) {shutdown(s,"无法启动前台 VPN 服务")}
    }
    private fun send(s:Session,address:String,op:String,key:String,sites:List<Int> = emptyList(),target:Session?=null,committingTarget:Session?=null) {
        writer.submit {
            if(running!==s) return@submit
            val raw=try {target?.takeIf {it.mode!=2}?.raw()} catch(_:Exception) {
                ui.post {if(running===s && target!=null) Tunnel.rejected(target,"节点配置不可用")}
                return@submit
            }
            try {
                if(op=="commit") {
                    val candidate=requireNotNull(committingTarget?.takeIf{it.key==key})
                    if(!candidate.gate.sendOnce()) {
                        ui.post {if(running===s)takeCommit(key)}
                        return@submit
                    }
                    candidate.commit=SystemClock.elapsedRealtime()
                }
                core.send(address,op,key,sites,raw,target?.mode,backup=target?.permission.orEmpty())
            } catch(_:Exception) {
                ui.post {shutdown(s,"内核通信中断")}
            }
        }
    }
    private fun watchCommit(s:Session,address:String,target:Session) {
        val key=target.key
        val check=Runnable {
            checks.remove(key)
            if(running!==s || committing[key]!==target)return@Runnable
            target.checkingCommit=true
            target.trace(journal,"切换确认延迟，正在核实",true,true)
            Tunnel.listener?.invoke(null,null)
            // Only ask about the current binding. Never send a second commit.
            send(s,address,"binding",key)
        }
        checks[key]=check
        ui.postDelayed(check,2500)
    }
    private fun takeCommit(key:String):Session? {
        checks.remove(key)?.let(ui::removeCallbacks)
        return committing.remove(key)
    }
    private fun closeEarlier(target:Session,reason:String) {
        if(target.gate.submitted)target.trace(journal,reason,problem=true)
        target.result=null
        target.allowed=null
    }
    private fun takeConfirmed(key:String):Session? {
        if(committing[key]?.gate?.submitted!=true)return null
        // A positive reply proves that any *earlier* unanswered submission
        // cannot still own the new flows. Late confirmations must not rewind
        // the persisted choice or resurrect callbacks for an old review.
        for(prior in committing.keys.takeWhile{it!=key}){
            takeCommit(prior)?.let{closeEarlier(it,"后续切换已确认，未收到本次确认")}
        }
        return takeCommit(key)
    }
    private fun rejectCommit(target:Session,reason:String) {
        target.latency=-12
        if(Tunnel.pending===target)Tunnel.rejected(target,reason)
        else closeEarlier(target,reason)
    }
    private fun handle(s:Session,address:String,row:List<String>) {
        if(running!==s) return
        val key=row[1]
        val value=row[2].toIntOrNull()?:return
        when(row[0]) {
            "review" -> Tunnel.reviewReply?.invoke(key,value,row.drop(3).mapNotNull{it.toIntOrNull()})
            "resources" -> {
                val values=row.drop(1).mapNotNull{it.toLongOrNull()?.takeIf{v->v>=0}}
                if(values.size==5)Tunnel.resources=resourceDescription(values)
            }
            "aborted" -> takeCommit(key)?.let{rejectCommit(it,"原线路已恢复或条件已改变")}
            "personal" -> if(key==ruleKey)onRules?.invoke(value==0)
            "network" -> {
                val gate=epoch?:return
                val version=row.getOrNull(3)?.toLongOrNull()?:return
                if(netKey!=key || value!=0 || !gate.ack(version)) return
                networkTimeout?.let(ui::removeCallbacks);networkTimeout=null
                Tunnel.networkVersion=version
                journal.basic("network",gate.target.status?:"原线路已更新",revision=version,problem=gate.target.unusable,
                    data="内核已确认网络版本，无需更换节点")
                Tunnel.network(gate.target.status,false,!gate.target.unusable)
            }
            "health" -> {
                if(Tunnel.session?.key!=key || row.getOrNull(3)?.toLongOrNull()!=Tunnel.networkVersion)return
                val prior=Tunnel.flags
                Tunnel.flags=value
                if(value and 8!=0 && prior and 8==0)journal.basic("health","多个服务连接异常，建议验证原线路",problem=true)
                Tunnel.listener?.invoke(null,null)
            }
            "candidate" -> {
                // A slower probe cannot commit after a newer tap.
                val current=Tunnel.pending?.takeIf {it.key==key}?:return
                if(key in committing)return
                current.latency=value
                current.preflight=SystemClock.elapsedRealtime()
                current.preflightDetails=describePreflight(row.drop(3),value,current.mode==2)
                // Zero is a mode-only commit; it is not a latency sample.
                if(value<0) {
                    send(s,address,"cancel-prepare",key)
                    Tunnel.rejected(current,probeError(value))
                    return
                }
                if(current.backup && current.allowed?.invoke()!=true) {
                    current.latency=-12
                    send(s,address,"cancel-prepare",key)
                    Tunnel.rejected(current,"备用条件已改变")
                    return
                }
                committing[key]=current
                current.trace(journal,"等待内核确认",true)
                if(owners.size>=128) {
                    owners.clear()
                    Tunnel.session?.let{owners[it.key]=it.nodeId}
                }
                owners[key]=current.nodeId
                watchCommit(s,address,current)
                send(s,address,"commit",key,committingTarget=current)
            }
            "applied","binding" -> {
                if(value<0)takeCommit(key)?.let{rejectCommit(it,"核实后未切换")}
                else takeConfirmed(key)?.let {
                    val changed=Tunnel.session?.mode!=it.mode
                    Tunnel.applied(this,it)
                    if(changed) notifyState(true)
                }
            }
            "site" -> SiteReply.parse(row)?.let {Tunnel.siteResult?.invoke(it)}
        }
    }
    private fun connect(s:Session) {
        var reason="未能启动连接服务"
        var watch:AppScopeWatch?=null
        try {
            val apps=AppScopes.read(this)
            if(running!==s)return
            // Reject stale choices before starting the core or sending a
            // preflight. Check again at bind time in case an app changed.
            if(apps.limited){
                watch=AppScopeWatch(this,apps,writer){
                    ui.post {
                        if(running===s)shutdown(s,if(Tunnel.phase==Phase.WAIT)"已选应用有变化，未连接，请重新核对"
                            else "已选应用有变化，VPN 已断开，请重新核对")
                    }
                }
                try{watch.start()}catch(_:Exception){throw ImportFailure("无法监听应用变化，请在已选应用中恢复默认")}
                verifyApps(apps)
                if(running!==s)return
            }
            val configs=if(s.mode==2) emptyList() else listOf(s.raw())
            if(running!==s) return
            val address="rain-"+UUID.randomUUID()
            val initial=SystemLink.current(this)
            s.checkedOn=initial.policy
            val active=RuleFiles.config(this)
            core.run("start",configs,s.mode,address,key=s.key,initial=initial,config=active) {reader,ready->
                reason="未收到预检结果，连接已结束"
                val first=reader.readLine()?:return@run
                if(!first.startsWith("ready ")) {
                    if(first.startsWith("unreachable ")) {
                        val fields=first.split(' ')
                        val code=fields.getOrNull(1)?.toIntOrNull()?:-1
                        s.preflight=SystemClock.elapsedRealtime()
                        s.preflightDetails=describePreflight(fields.drop(2),code,s.mode==2)
                        s.latency=code
                        reason=(if(s.mode==2) "直连" else "节点")+" · "+probeError(code)
                    } else reason=if(first=="rules-failed")"分流规则加载失败" else if(first=="pool-failed") "临时地址暂不可用，请稍后重新连接" else if(first=="trust-failed") "无法加载系统信任证书" else "节点配置不可用"
                    return@run
                }
                val fields=first.split(' ')
                val ms=fields[1].toInt()
                require(ms>0)
                s.preflight=SystemClock.elapsedRealtime()
                s.preflightDetails=describePreflight(fields.drop(2),ms,s.mode==2)
                if(running!==s) return@run
                if(SystemLink.current(this).policy.revision!=initial.policy.revision) {
                    reason="网络刚刚变化，请重新连接";return@run
                }
                reason="无法建立 VPN 隧道"
                LocalSocket().use {channel->
                    channel.connect(LocalSocketAddress(address,LocalSocketAddress.Namespace.ABSTRACT))
                    check(channel.peerCredentials.uid==android.os.Process.myUid())
                    val vpn=Builder().setSession("Rain").setMtu(1500).setBlocking(false)
                        .addAddress("172.19.0.1",30).addAddress("fdfe:dcba:9876::1",126)
                        .addRoute("0.0.0.0",0).addRoute("::",0).addDnsServer("172.19.0.2").addDnsServer("fdfe:dcba:9876::2")
                    // Android allows only one list type. Rain's own UID and its
                    // worker stay outside the VPN in every mode.
                    bindApps(vpn,apps)
                    if(running!==s || prepare(this)!=null) return@run
                    s.commit=SystemClock.elapsedRealtime()
                    val tun=vpn.establish()?:return@run
                    tun.use {
                        if(running!==s) return@run
                        deliverDescriptor(channel,it)
                    }
                }
                reason="未收到 VPN 启动确认"
                if(reader.readLine()!="connected") return@run
                ready();reason="VPN 隧道已停止"
                ui.post {if(running===s) {
                    Tunnel.replaceStarting=null
                    Tunnel.activeRules=active
                    Tunnel.apps=apps
                    Tunnel.rules=active.pack.v
                    Tunnel.applyPersonal={config,temp,callback->publishRules(s,address,config,temp,callback)}
                    Tunnel.capture={value->
                        writer.execute{
                            if(running===s)runCatching{core.send(address,"details",UUID.randomUUID().toString(),emptyList(),null,null,details=value)}
                        }
                    }
                    Tunnel.review={key,stop->send(s,address,if(stop)"cancel-review" else "review",key)}
                    Tunnel.cancelCandidate={key->send(s,address,"cancel-prepare",key)}
                    Tunnel.prepareNode={target->send(s,address,"prepare",target.key,target=target)}
                    Tunnel.networkVersion=1
                    Tunnel.capture?.invoke(journal.details)
                    Tunnel.checkSites={key,sites->send(s,address,if(sites.isEmpty()) "cancel-sites" else "sites",key,sites)}
                    Tunnel.connected(s,ms);notifyState(true)
                    monitor(s,address,initial)
                }}
                while(running===s) {
                    val row=reader.readLine()?.split(' ')?:break
                    if(row.firstOrNull()=="tun-read-failed"){
                        reason="VPN 隧道读取失败"
                        break
                    }
                    if(row.size<3) continue
                    if(row[0]=="flow") {journal.flow(row,s.key,owners[row.getOrNull(3).orEmpty()]?:0);continue}
                    if(row[0]=="gap") {journal.gap(row[1].toLongOrNull()?:0L,row[2].toLongOrNull()?:1,s.key);continue}
                    if(row[0]!="rate") {ui.post {handle(s,address,row)};continue}
                    val up=row[1].toLong();val down=row[2].toLong()
                    val sampled=SystemClock.elapsedRealtime()
                    ui.post {
                        if(running===s && Tunnel.phase==Phase.CONNECTED) {
                            Tunnel.rates.push(sampled,up,down)
                            Tunnel.onRates?.invoke()
                        }
                    }
                }
            }
        } catch(e:ImportFailure) {reason=e.reason}
          catch(_:java.security.GeneralSecurityException) {reason="无法解密，请重新导入订阅"}
          catch(_:Exception) { /* Do not expose endpoint or credential text. */ }
        finally {watch?.close();ui.post {shutdown(s,reason)}}
    }
    private fun shutdown(s:Session,reason:String?,taskRemoved:Boolean=false) {
        if(running!==s) return
        networkWatch?.close();networkWatch=null;epoch=null
        networkTimeout?.let(ui::removeCallbacks);networkTimeout=null
        checks.values.forEach(ui::removeCallbacks);checks.clear()
        committing.values.filter{it!==Tunnel.pending}.forEach{closeEarlier(it,"退出时缺少切换确认")}
        running=null;onRules?.invoke(false);job?.cancel(true);job=null;committing.clear();core.stop()
        stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();Tunnel.session?.let {Tunnel.finish(it,reason,taskRemoved)}
    }
    // A bound VpnService can outlive the started-service state. Explicitly
    // close its worker, TUN and callbacks while the system is still bound.
    override fun onTaskRemoved(rootIntent:Intent?) {
        running?.let {shutdown(it,null,taskRemoved=true)}?:stopSelf()
        super.onTaskRemoved(rootIntent)
    }
    override fun onRevoke() {ui.post {running?.let {shutdown(it,"系统已撤销 VPN 连接")}}}
    override fun onDestroy() {
        running?.let {shutdown(it,null)};worker.shutdownNow();writer.shutdownNow();super.onDestroy()
    }
}
