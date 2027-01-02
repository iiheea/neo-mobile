package local.rain.nativeapp

import android.app.*
import android.content.Intent
import android.net.VpnService
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.view.*
import android.widget.*
import org.json.JSONArray
import java.util.*
import local.rain.nativeapp.Catalog.Phase

open class RainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("rain-native", MODE_PRIVATE) }
    private val storage by lazy {getSharedPreferences("rain-subscriptions",MODE_PRIVATE)}
    val device by lazy {DeviceData(this)}
    internal val scene by lazy { GlassScene(this) }
    internal val stage by lazy { GlassStage(this) }
    internal val orbit=OrbRotation(SystemClock.elapsedRealtime())
    // Owned by one application task. Rotation may retain values, but starting
    // a new task cannot read an old absolute timestamp from disk.
    internal val measurements by lazy {
        lastNonConfigurationInstance as? TaskMeasurements ?: TaskMeasurements()
    }
    override fun onRetainNonConfigurationInstance():Any=measurements
    val checks by lazy {NetworkChecks(this)}
    val transfers by lazy {FeedTransfer(this)}
    internal val probes by lazy {NodeProbes(this)}
    internal val delays by lazy {LatencyHistory(this)}
    var updateNodeList:(()->Unit)?=null
    var updateNodeSheet:(()->Unit)?=null
    internal var networkPanel:NetworkPanel?=null
    private val root by lazy { FrameLayout(this) }
    private val wallpaper by lazy { ImageView(this).apply {
        scaleType=ImageView.ScaleType.FIT_XY
        foreground=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x05071933,0x14071933,0x22061327,0x16061327))
    } }
    private lateinit var top:LinearLayout
    private val content by lazy { PageHost(this) }
    var connectionIssue:String?=null
        private set
    private lateinit var nav: LensBar
    internal val pageInset get()=if(resources.configuration.screenWidthDp<360)14 else 20
    private val barHeight by lazy {maxOf(d(56),d(39)+txt("首页",11).lineHeight)}
    internal val navSpace get()=barHeight+d(8)
    private val names = listOf("首页","节点","订阅","设置")
    val routes=listOf("规则","全局","直连")
    internal val journal by lazy{ LogBook.get(this) }
    private val updateState=lazy { UpdateCheck(this) }
    internal val updates by updateState
    internal fun updateBadge(visible:Boolean){nav.showUpdateDot(visible)}
    internal fun updateRouteChanged(){
        if(foreground && BuildConfig.RAIN_UPDATE_URL.isNotBlank())updates.routeChanged()
    }
    internal fun cancelUpdate(){if(updateState.isInitialized())updates.pause()}
    internal fun closeUpdate(popup:Dialog){if(updateState.isInitialized())updates.leave(popup)}
    internal val backups by lazy{BackupManager(this)}
    internal val localTasks by lazy{ LocalTasks(this) }
    internal var exportPlan:ExportPlan?=null
    internal var storageIssue=false
        private set
    val handler = Handler(Looper.getMainLooper())
    lateinit var catalog: Catalog
    var water=false
        private set
    var page=0
    var mode=0
    var query=""
    var starsOnly=false
    var dialog: Dialog?=null
    internal var foreground=false
        private set
    var home: Home?=null
    var showChecks: (() -> Unit)?=null
    internal var checkRates:Array<RateValue>?=null
    lateinit var orbBitmap: Bitmap
        private set
    private data class Offset(val first:Int,val y:Int)
    private val positions = arrayOfNulls<Offset>(4)
    private class Screen(val layer:PageLayer,val header:LinearLayout,val home:Home?,val list:ListView?,val update:(()->Unit)?)
    private val screens=arrayOfNulls<Screen>(names.size)
    var pageList: ListView?=null
    private fun remember() {
        val list=pageList ?: return
        val first=list.getChildAt(0) ?: return
        positions[page]=if(list.canScrollVertically(-1)) Offset(list.firstVisiblePosition,first.top) else null
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if(!prefs.getBoolean("oldDelaysRemoved",false) && deleteSharedPreferences("rain-delays"))
            prefs.edit().putBoolean("oldDelaysRemoved",true).apply()
        // 0.2.0 stored device-wide samples separately from subscription data.
        if(!prefs.getBoolean("deviceHistoryRemoved",false) && deleteSharedPreferences("foreground-usage")) {
            prefs.edit().putBoolean("deviceHistoryRemoved",true).apply()
        }
        if (Build.VERSION.SDK_INT>=30) window.setDecorFitsSystemWindows(false)
        else @Suppress("DEPRECATION") window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        // Retain wallpaper and routing preferences; discard retired preview data.
        prefs.edit().remove("still").remove("auto").remove("demo").remove("sources").remove("stars").remove("selected").apply()
        mode=prefs.getInt("mode",0).coerceIn(0,2)
        journal
        catalog = runCatching {
            val list = JSONArray(storage.getString("sources",null) ?: error("first run"))
            Catalog(MutableList(list.length()) { i ->
                val s=list.getJSONArray(i)
                Source.read(s)
            },storage.getString("nodeNumbers",null)).also { data ->
                data.stars.clear(); storage.getStringSet("stars", emptySet())?.forEach { data.stars.add(it.toInt()) }
                val selected=Tunnel.session?.nodeId?:storage.getInt("selected",Int.MIN_VALUE)
                data.enabledNode(selected)?.let(data::select)
            }
        }.getOrElse {
            storageIssue=storage.contains("sources")
            if(storageIssue){
                connectionIssue="订阅读取失败，已保护原资料"
                journal.basic("feed","订阅读取失败，未覆盖资料",problem=true)
            }
            Catalog()
        }
        mode=Tunnel.session?.mode?:mode
        awaiting=state?.getInt("permissionNode",0)?:0
        catalog.phase=if(awaiting!=0) Phase.WAIT else Tunnel.phase
        orbit.setPhase(catalog.phase,SystemClock.elapsedRealtime())
        page=(state?.getInt("tab") ?: 0).coerceIn(names.indices)
        query=state?.getString("query").orEmpty()
        starsOnly=state?.getBoolean("onlyStars")?:false
        val previousGroup=state?.getInt("group")?:0
        if(catalog.sources.any { it.enabled && it.id==previousGroup }) catalog.group=previousGroup
        root.addView(stage,MATCH,MATCH)
        stage.addView(wallpaper,MATCH,MATCH)
        loadWallpaper(prefs.getBoolean("water",false))
        stage.addView(content,MATCH,MATCH)
        val safe=FrameLayout(this)
        root.addView(safe,MATCH,MATCH)
        safe.setOnApplyWindowInsetsListener { v,i ->
            @Suppress("DEPRECATION")
            val bars=if(Build.VERSION.SDK_INT>=30) i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).let {Rect(it.left,it.top,it.right,it.bottom)}
                else Rect(i.systemWindowInsetLeft,i.systemWindowInsetTop,i.systemWindowInsetRight,i.systemWindowInsetBottom)
            val ime=if(Build.VERSION.SDK_INT>=30) i.getInsets(WindowInsets.Type.ime()).bottom else 0
            val side=maxOf(0,(v.width-bars.left-bars.right-d(620))/2)
            v.setPadding(bars.left+side,maxOf(d(8),bars.top),bars.right+side,maxOf(d(12),bars.bottom))
            content.setPadding(v.paddingLeft,v.paddingTop,v.paddingRight,maxOf(v.paddingBottom,ime))
            i
        }
        safe.addOnLayoutChangeListener {v,l,_,r,_,old,_,end,_->if(r-l!=end-old) v.requestApplyInsets()}
        nav=LensBar(this,names,page,intArrayOf(R.drawable.ic_house,R.drawable.ic_globehemispherewest,R.drawable.ic_cloud,R.drawable.ic_gearsix)) { go(it) }
        safe.addView(nav,FrameLayout.LayoutParams(MATCH,barHeight,Gravity.BOTTOM).apply {setMargins(d(pageInset),0,d(pageInset),d(2))})
        setContentView(root)
        root.viewTreeObserver.addOnScrollChangedListener {scene.reposition(content)}
        render()
    }
    fun save(sourcesChanged:Boolean=false) {
        if(storageIssue){notice("订阅读取异常，原资料已保留");return}
        val edit=storage.edit()
        if(sourcesChanged) {
            updateRouteChanged()
            screens.fill(null)
            delays.bind(device.network,force=true)
            val array=JSONArray()
            catalog.sources.forEach { s->
                array.put(s.stored())
            }
            edit.putString("sources",array.toString()).putString("nodeNumbers",catalog.storedNumbers())
        }
        val preferred=Tunnel.session?.restoreNode?.let(catalog::enabledNode)?:catalog.current
        edit.putStringSet("stars",catalog.stars.map { it.toString() }.toSet())
            .putInt("selected",preferred?.id ?: Int.MIN_VALUE).apply()
        prefs.edit().putBoolean("water",water).putInt("mode",mode).apply()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab",page)
        outState.putInt("permissionNode",awaiting)
        outState.putInt("group",catalog.group)
        outState.putBoolean("onlyStars",starsOnly)
        outState.putString("query",query.take(256))
        super.onSaveInstanceState(outState)
    }
    override fun onResume() {
        super.onResume();foreground=true;device.running(true);networkPanel?.start();delays.visible(true)
        Tunnel.listener=listener;connectionChanged(null);syncAnimation()
        if(updateState.isInitialized())updates.resume()
    }
    override fun onPause() {
        foreground=false;cancelUpdate();backups.cancel();content.settle();screens.fill(null);syncAnimation();networkPanel?.pause();device.running(false);checks.pause();probes.cancel();delays.visible(false);super.onPause()
    }
    override fun onDestroy() {
        if(Tunnel.listener===listener) Tunnel.listener=null
        dialog?.dismiss();if(updateState.isInitialized())updates.close();backups.close();localTasks.close();checks.close();transfers.close();probes.close();handler.removeCallbacksAndMessages(null);super.onDestroy()
    }
    @Deprecated("Platform compatibility") override fun onBackPressed() { if (page!=0) go(0) else finish() }
    override fun onWindowFocusChanged(hasFocus:Boolean) {
        super.onWindowFocusChanged(hasFocus)
        home?.focusChanged(hasFocus)
    }
    fun syncAnimation() { home?.running(foreground && page==0) }
    fun go(tab:Int,reset:Boolean=false) {
        dialog?.dismiss()
        if(page!=tab && updateState.isInitialized())updates.detachRow()
        if(page==1 && tab!=1) probes.reset()
        if (page==tab && !reset) {pageList?.takeIf {it.count>0}?.smoothScrollToPositionFromTop(0,0);return}
        remember()
        if(reset) {positions[tab]=null;screens[tab]=null}
        val direction=tab.compareTo(page)
        page=tab; if(nav.selection!=tab) nav.select(tab)
        if(page==0) checks.sync(details=false)
        render(direction)
    }
    // The backdrop belongs to the activity. Navigation and sheets only change content.
    private fun loadWallpaper(useWater:Boolean) {
        water=useWater
        orbBitmap=BitmapFactory.decodeResource(resources,if(water) R.drawable.water_orb else R.drawable.alpine_orb)
        val image=BitmapFactory.decodeResource(resources,if(water) R.drawable.water else R.drawable.alpine,
            BitmapFactory.Options().apply {inPreferredConfig=Bitmap.Config.RGB_565})
        wallpaper.setImageBitmap(image)
        scene.load(image,BitmapFactory.decodeResource(resources,if(water) R.drawable.water_blur else R.drawable.alpine_blur))
    }
    fun chooseWallpaper(useWater:Boolean) {
        dialog?.dismiss()
        if(useWater==water) return
        loadWallpaper(useWater)
        save();scene.reposition(root);refresh()
    }
    private fun render(direction:Int=0) {
        home?.running(false);home=null
        // Reuse detached layouts only within this foreground session. Rebind
        // live state before displaying them. Never steal an outgoing page from
        // an in-progress animation when the user immediately reverses course.
        val cached=screens[page]?.takeIf {direction!=0 && it.layer.parent==null}
        val screen=cached?:buildScreen().also {screens[page]=it}
        top=screen.header;home=screen.home;pageList=screen.list;updateNodeList=screen.update
        // ListView unregisters its observer while detached. Rebind only
        // after reattaching, or rows can keep a cancelled probe's spinner.
        content.show(screen.layer,direction)
        if(cached!=null) {
            home?.updateConnection();home?.updateChecks()
            updateNodeList?.invoke()
            if(page==2) pageList?.invalidateViews()
        }
        pageList?.let {list -> positions[page]?.let {
            if(it.first<list.count) list.setSelectionFromTop(it.first,it.y)
        } }
        syncAnimation()
    }
    private fun buildScreen():Screen {
        pageList=null;updateNodeList=null
        val body=row(true)
        top=row().apply {pad(pageInset+1);minimumHeight=d(48)};body.put(top)
        val title=txt(if(page==0) "Rain" else names[page],if(page==0) 36 else 32,Color.WHITE,true)
        top.put(title,0,WRAP,1f)
        val button=when(page) {
            0 -> roundButton(R.drawable.ic_waveform,"日志"){ history() }
            1 -> if(storageIssue)null else roundButton(R.drawable.ic_lightning,"节点测速"){toggleListedProbes()}
            2 -> if(storageIssue)roundButton(R.drawable.ic_arrowclockwise,"重新读取订阅"){recreate()}
                else roundButton(R.drawable.ic_plus,"添加订阅"){ form(null) }
            else -> null
        }
        if(button!=null) top.put(button,d(48),d(48))
        val view = when(page) {
            0 -> Home(this).also {home=it}.view
            1 -> nodesPage()
            2 -> subscriptionsPage()
            else -> settingsPage()
        }
        body.put(view,MATCH,0,1f)
        // Padding can hide the last item while Android reports no remaining
        // scroll range. Reserve the floating navigation area outside the viewport.
        if(view is ScrollView)(view.layoutParams as LinearLayout.LayoutParams).bottomMargin=navSpace
        return Screen(PageLayer(this,body,home),top,home,pageList,updateNodeList)
    }
    fun updateProbeButton() {
        if(page!=1) return
        val button=top.getChildAt(1) as? ImageView?:return
        button.setImageResource(if(probes.running) R.drawable.ic_x else R.drawable.ic_lightning)
        button.contentDescription=if(probes.running) "停止测速" else "节点测速"
    }
    fun refresh(toEnd:Boolean=false) {
        screens.fill(null)
        checks.sync()
        remember()
        render()
        updateNodeSheet?.invoke()
        if(toEnd) pageList?.takeIf {it.count>0}?.let { it.setSelection(it.count-1) }
    }
    internal fun scopeSaved() {
        if(Tunnel.phase==Phase.OFF && connectionIssue?.contains("已选应用")==true){
            connectionIssue=null
            home?.updateConnection()
        }
    }
    fun connectionError(message:String) {
        connectionIssue=message;journal.basic("system",message,problem=true);home?.updateConnection();updateNodeList?.invoke()
    }
    fun log(message:String) {journal.basic("feed",message,problem=message.contains("失败") || message.contains("无法"))}
    private var awaiting=0
    private var restoreAfterDisconnect:Int?=null
    private val listener:(String?,Session?)->Unit={error,session->
        if(session!=null && (Tunnel.phase==Phase.CONNECTED || error!=null)) {
            val target=catalog.enabledNode(session.nodeId)
            if(target!=null)session.measurement(target,device.network,error!=null)?.let { ms->
                delays.record(target,ms,manual=false)
            }
            if(target!=null && error==null && Tunnel.session===session && target!==catalog.current) {
                catalog.select(target)
            }
        }
        connectionChanged(error)
    }
    private fun connectionChanged(error:String?) {
        val previous=catalog.phase
        catalog.phase=if(awaiting!=0) Phase.WAIT else Tunnel.phase
        Tunnel.session?.let {s->
            mode=s.mode
            restoreAfterDisconnect=s.restoreNode
        }
        if(catalog.phase==Phase.OFF){
            restoreAfterDisconnect?.let(catalog::enabledNode)?.let(catalog::select)
            restoreAfterDisconnect=null
        }
        if(error!=null) {connectionIssue=error;if(previous==Phase.WAIT && Tunnel.id.isEmpty() && error.contains("授权"))journal.basic("system",error,problem=true)}
        else if(previous!=catalog.phase || Tunnel.pending!=null) connectionIssue=null
        backups.observe()
        checks.sync()
        updateRouteChanged()
        if(catalog.phase!=previous) {
            if(page!=0) screens[0]=null
            orbit.setPhase(catalog.phase,SystemClock.elapsedRealtime())
        }
        home?.updateConnection();updateNodeList?.invoke();updateNodeSheet?.invoke()
        syncAnimation()
    }
    // Temporary failover still owns the original preference, even when
    // the live node belongs to another subscription.
    internal fun usedNodes(s:Source):Set<Int>{
        if(catalog.phase==Phase.OFF && Tunnel.phase==Phase.OFF)return emptySet()
        val live=Tunnel.session
        val next=Tunnel.pending
        val ids=setOfNotNull(catalog.current?.id,live?.nodeId,live?.restoreNode,next?.nodeId,next?.restoreNode)
        return ids.filterTo(mutableSetOf()){id->s.feed?.servers?.any{it.id==id}==true}
    }
    fun inUse(s:Source)=usedNodes(s).isNotEmpty()
    private fun startApproved() {
        val id=awaiting;awaiting=0
        val node=catalog.current
        val feed=node?.source?.feed
        val index=feed?.servers?.indexOfFirst {it.id==id}?:-1
        if(node?.id!=id || feed==null || index<0 || !node.source.enabled) return connectionChanged("节点已变化，请重试")
        Tunnel.start(this,Session(feed,index,mode))
    }
    @Deprecated("Platform VPN consent")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==RULE_REQUEST){rulePicked(resultCode,data);return}
        if(requestCode==EXPORT_REQUEST) {exportResult(resultCode,data);return}
        if(requestCode!=42 || awaiting==0) return
        if(resultCode==RESULT_OK) startApproved() else {awaiting=0;connectionChanged("未获得 VPN 授权")}
    }
    @Suppress("DEPRECATION")
    fun toggleConnection() {
        if(catalog.phase!=Phase.OFF) {awaiting=0;Tunnel.stop();connectionChanged(null);return}
        probes.cancel()
        val n=catalog.current?:return go(2)
        val f=n.source.feed?:return
        if(f.sealedNodes.isEmpty()) return connectionError(if(f.sealedLink.isEmpty()) "请重新导入节点配置" else "请先更新此订阅")
        awaiting=n.id;connectionChanged(null)
        try {
            val request=VpnService.prepare(this)
            if(request!=null) startActivityForResult(request,42) else startApproved()
        } catch(_:Exception) {awaiting=0;connectionChanged("无法申请 VPN 权限")}
    }
    fun chooseMode(index:Int) {
        if(index !in routes.indices || ((Tunnel.pending?:Tunnel.session)?.mode?:mode)==index) return
        backups.cancel()
        if(Tunnel.pending?.let{it.backup && it.gate.submitted}==true){
            notice("正在确认备用线路，请稍后更改模式")
            home?.updateConnection()
            return
        }
        val current=Tunnel.pending?:Tunnel.session
        connectionIssue=null
        if(catalog.phase==Phase.CONNECTED && current!=null) {
            // Preserve a concurrent node selection. The mode is persisted only
            // once the same worker acknowledges the complete (node, mode) pair.
            Tunnel.switchTo(current.withMode(index))
            return
        }
        mode=index;save()
        if(catalog.phase==Phase.WAIT && awaiting==0 && current!=null) {
            Tunnel.start(this,current.withMode(index))
        } else {checks.sync();home?.updateConnection()}
    }
    fun choose(n:Node) {
        backups.cancel()
        dialog?.dismiss()
        if((Tunnel.pending?.nodeId?:catalog.current?.id)==n.id) return
        if(catalog.phase!=Phase.OFF) {
            val feed=n.source.feed?:return
            val index=feed.servers.indexOfFirst {it.id==n.id}
            if(!n.source.enabled || index<0 || feed.sealedNodes.isEmpty()) return connectionError("请先更新此订阅")
            probes.cancel()
            if(catalog.phase==Phase.CONNECTED) {
                Tunnel.switchTo(Session(feed,index,Tunnel.pending?.mode?:mode))
            } else {
                catalog.select(n);save()
                if(awaiting!=0) {awaiting=n.id;connectionChanged(null)}
                else Tunnel.start(this,Session(feed,index,mode))
            }
            return
        }
        catalog.select(n); save();journal.basic("switch","已选择，尚未连接",node=n.id,mode=mode)
        updateRouteChanged()
        connectionIssue=null;checks.sync();home?.updateConnection();updateNodeList?.invoke()
    }
    fun changeSource(s:Source, enabled:Boolean, remove:Boolean=false) {
        probes.reset()
        connectionIssue=null
        val pendingSource=(!enabled || remove) && inUse(s) && s!==catalog.current?.source
        if(!enabled || remove)backups.invalidate(s)
        val stopped=catalog.change(s,enabled,remove)
        if(stopped || pendingSource) {awaiting=0;Tunnel.stop();connectionChanged(null);log("订阅不可用，连接已结束")}
        checks.sync()
        save(true);if(remove) refresh()
    }
    fun summary()=checks.summary()
    fun checkColor()=if(checks.running) sky else if(checks.done==0) muted else if(checks.ok==checks.done) mint else amber
}
