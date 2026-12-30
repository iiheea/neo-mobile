package local.rain.nativeapp

import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.text.*
import android.view.*
import android.widget.*
import java.util.Locale

private fun RainActivity.list(bottom:Int=90) = ListView(this).apply {
    divider=null;dividerHeight=0;selector=ColorDrawable(Color.TRANSPARENT)
    // Keep top padding out of ListView: the internal list padding is not
    // available when restoring a saved scroll offset before the first measure.
    // The lens must only sample the wallpaper at the bottom of a list.
    // Keep the scroll range and fade on the same side of the navigation bar.
    setPadding(d(20),0,d(20),if(bottom==0) 0 else d(73))
    clipToPadding=true
    isVerticalFadingEdgeEnabled=true
    setFadingEdgeLength(d(if(bottom==0) 12 else 21))
    isVerticalScrollBarEnabled=false;itemsCanFocus=true
}

private fun RainActivity.nodeRowHeight() = maxOf(d(66), d(22) + android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,36f,resources.displayMetrics).toInt())

private class NodeAdapter(val a:RainActivity, var rows:List<Node>, val quick:Boolean=false,
                          val preview:Boolean=false) : BaseAdapter() {
    var onStarChange: ()->Unit = {}
    override fun getCount()=rows.size
    override fun getItem(i:Int)=rows[i]
    override fun getItemId(i:Int)=rows.getOrNull(i)?.id?.toLong() ?: AdapterView.INVALID_ROW_ID
    override fun hasStableIds()=true
    private inner class Holder {
        val outer=a.row(true)
        val card=a.row()
        val main=a.row().apply {pad(12)}
        val flag=a.flag()
        val name=a.txt("",16,Color.WHITE,true)
        val detail=a.txt("",13,muted)
        val delay=a.txt("",14,mint,true)
        val star=a.icon(R.drawable.ic_star,muted).apply {pad(12,12)}
        val normal=a.glass(18)
        val picked=a.glass(18,sky)
        val tick=a.icon(R.drawable.ic_checkcircle,mint).apply {
            background=a.pill(10,0xff0a2745.toInt(),0)
        }
        lateinit var node:Node
        init { with(a) {
            outer.tag=this@Holder;outer.put(card);outer.space(d(9))
            main.minimumHeight=nodeRowHeight()
            main.pad(if(stackLabels)8 else 12,9)
            val badge=FrameLayout(a)
            badge.addView(flag,FrameLayout.LayoutParams(d(34),d(34),Gravity.CENTER))
            badge.addView(tick,FrameLayout.LayoutParams(d(17),d(17),Gravity.BOTTOM or Gravity.END))
            main.put(badge,if(stackLabels)d(36) else d(42),d(42));val texts=row(true)
            texts.put(name.wrapLines(2))
            texts.put(detail.wrapLines(),top=2)
            main.put(texts,0,WRAP,1f,left=if(stackLabels)6 else 10)
            if(stackLabels)texts.put(delay,top=2) else main.put(delay,WRAP,left=4)
            card.put(main,0,WRAP,1f)
            if(!preview) main.action{choose(node)}
            if(!quick && !preview) {
                card.put(star,d(48),d(48))
                star.action {
                    if(!catalog.stars.add(node.id)) catalog.stars.remove(node.id)
                    save();bind(node);onStarChange()
                }
            }
        } }
        fun bind(n:Node) {
            node=n
            val current=!preview && a.catalog.current?.id==n.id
            card.background=if(current)picked else normal
            tick.visibility=if(current) View.VISIBLE else View.GONE
            val switching=!preview && Tunnel.pending?.nodeId==n.id
            name.text=n.name
            val testing=a.probes.pending(n)
            val live=current && a.catalog.phase==Catalog.Phase.CONNECTED && a.mode!=2
            val issue=live && (Tunnel.networkBusy || !Tunnel.networkReady || Tunnel.flags and 8!=0)
            val state=when {
                live && Tunnel.networkBusy -> "正在恢复"
                live && !Tunnel.networkReady -> "等待网络"
                live && Tunnel.flags and 8!=0 -> "多站连接异常"
                live -> "使用中"
                current && a.catalog.phase==Catalog.Phase.WAIT && a.mode!=2 -> "正在连接"
                current -> "已选择"
                else -> ""
            }
            val prefix=if(current)"$state · " else ""
            detail.text=when {
                switching -> "正在切换…"
                testing -> prefix+"正在测速"
                issue -> state
                n.measuredAt>0 -> prefix+n.probeLabel()
                current -> "$state · "+n.protocol
                preview || (!quick && a.catalog.group!=0) -> n.protocol
                else -> n.source.name+" · "+n.protocol
            }
            main.isSelected=current
            detail.setTextColor(when {
                switching||testing -> sky
                issue -> amber
                live -> mint
                n.failure.isNotEmpty() -> if(n.differentNetwork)muted else danger
                current -> mint
                else -> muted
            })
            flag.showFlag(n.flag)
            delay.text=if(testing) "…" else n.delay
            delay.setTextColor(if(testing) sky else n.delayColor)
            delay.visibility=if(!switching && !issue && (testing || n.ms in 1..65535)) View.VISIBLE else View.GONE
            main.contentDescription=listOfNotNull(n.name,detail.text.toString(),
                delay.text.toString().takeIf{delay.visibility==View.VISIBLE}).joinToString("，")
            val starred=n.id in a.catalog.stars
            star.setImageResource(if(starred) R.drawable.ic_star_fill else R.drawable.ic_star)
            star.setColorFilter(if(starred)amber else muted);star.contentDescription=(if(starred)"取消收藏" else "收藏")+n.name
        }
    }
    override fun getView(i:Int,reuse:View?,parent:ViewGroup):View {
        val holder = reuse?.tag as? Holder ?: Holder()
        holder.bind(rows[i]);return holder.outer
    }
}

private fun RainActivity.emptyPage(symbol:Int,title:String,caption:String) = row(true).apply {
    gravity=Gravity.CENTER;setPadding(d(20),0,d(20),d(90))
    val box=row(true).apply {background=glass(32);pad(16,28)}
    box.put(icon(symbol,0xffb8e8ff.toInt()),d(48),d(48))
    box.put(txt(title,19,Color.WHITE,true),WRAP,top=14)
    box.put(txt(caption,14,0xffdbeaff.toInt()).apply{gravity=Gravity.CENTER;isSingleLine=false},top=8)
    put(box)
}

internal fun RainActivity.toggleListedProbes() {
    // Only the node page supplies targets. An empty filter must stay empty.
    val listed=(pageList?.adapter as? NodeAdapter)?.rows.orEmpty()
    probes.toggle(listed)
}

private data class NodeBinding(
    val query:String, val favorites:Boolean, val group:Int, val selected:Int?,
    val phase:Catalog.Phase, val mode:Int, val pending:String?, val running:Boolean, val revision:Long,
    val recovering:Boolean, val networkReady:Boolean, val troubled:Boolean
)

fun RainActivity.nodesPage():View {
    if(storageIssue)return emptyPage(R.drawable.ic_cloud,"订阅读取失败","原资料已保留，点此重新读取").apply {
        getChildAt(0).action("重新读取订阅"){recreate()}
    }
    val a=this
    val active=catalog.sources.filter {it.enabled}
    if(active.isEmpty()) return emptyPage(R.drawable.ic_globehemispherewest,"暂无可用节点","前往订阅页管理订阅  ›").apply {getChildAt(0).action{go(2,true)}}
    val list=list();val head=row(true).apply { setPadding(d(20),d(12),d(20),0) };val search=row()
    val adapter=NodeAdapter(a,emptyList())
    val star=txt("",14,amber,true).apply{gravity=Gravity.CENTER;pad(12)}
    val empty=txt("没有匹配的节点",14,muted).apply {gravity=Gravity.CENTER}
    fun updateStars(rows:List<Node>) {
        val n=rows.count {it.id in catalog.stars}
        star.text=if(stackLabels)"★ $n" else "★ 收藏 $n"
        star.isSelected=starsOnly
        star.contentDescription=if(starsOnly)"显示全部节点" else "收藏"
    }
    val starNormal=glass(23)
    val starPicked=glass(23,amber)
    var lastBinding:NodeBinding?=null
    var scrolling=false
    list.setOnScrollListener(object:AbsListView.OnScrollListener{
        override fun onScroll(v:AbsListView?,first:Int,count:Int,total:Int){}
        override fun onScrollStateChanged(v:AbsListView?,state:Int){
            scrolling=state!=AbsListView.OnScrollListener.SCROLL_STATE_IDLE
            if(!scrolling && !probes.running && page==1){lastBinding=null;updateNodeList?.invoke()}
        }
    })
    fun filter(reset:Boolean=true) {
        val key=NodeBinding(query,starsOnly,catalog.group,catalog.current?.id,catalog.phase,mode,
            Tunnel.pending?.key,probes.running,delays.revision,Tunnel.networkBusy,Tunnel.networkReady,Tunnel.flags and 8!=0)
        if(!reset && lastBinding==key) return
        lastBinding=key
        val visible=catalog.filtered(query,starsOnly,filter=catalog.group)
        if(reset || !scrolling && !probes.running || adapter.rows.size!=visible.size ||
            adapter.rows.map{it.id}.toSet()!=visible.map{it.id}.toSet())adapter.rows=visible
        probes.onRowsChanged(adapter.rows)
        updateStars(adapter.rows)
        star.background=if(starsOnly) starPicked else starNormal
        empty.visibility=if(adapter.rows.isEmpty()) View.VISIBLE else View.GONE
        updateProbeButton()
        adapter.notifyDataSetChanged()
        // On some Android versions setSelection(0) immediately asks the
        // adapter for row 0, even after notifyDataSetChanged on an empty list.
        if(reset && adapter.count>0) list.setSelection(0)
    }
    adapter.onStarChange={
        lastBinding=null
        if(starsOnly) filter(false) else updateStars(adapter.rows)
    }
    val searchBox=row().apply {background=glass(24);pad(13)}
    searchBox.put(icon(R.drawable.ic_magnifyingglass,muted),d(20),d(20))
    val clear=icon(R.drawable.ic_x,muted,16).apply {
        pad(12,12);visibility=if(query.isEmpty()) View.GONE else View.VISIBLE
    }
    val input=EditText(a).apply {
        background=null;setSingleLine();textSize=15f;hint=if(stackLabels)"搜索" else "搜索节点或地区";contentDescription="搜索节点或地区";setHintTextColor(muted);setText(query)
        gravity=Gravity.START or Gravity.CENTER_VERTICAL;includeFontPadding=false
        imeOptions=android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        setTextColor(Color.WHITE);setPadding(0,0,0,0)
        addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){}
            override fun afterTextChanged(s:Editable?){
                query=s.toString()
                clear.visibility=if(query.isEmpty()) View.GONE else View.VISIBLE
                filter()
            }
        })
    }
    clear.action("清空搜索"){input.text.clear()}
    searchBox.put(input,0,MATCH,1f,left=8)
    searchBox.put(clear,d(48),d(48))
    search.put(searchBox,0,MATCH,1f)
    star.action("收藏"){starsOnly=!starsOnly;filter()};search.put(star,WRAP,MATCH,left=10)
    head.put(search,MATCH,maxOf(d(48),input.lineHeight+d(12)))
    val groups=active.take(2).toMutableList()
    active.find{it.id==catalog.group}?.let { if(it !in groups) groups[1]=it }
    val bar=row()
    bar.put(LensBar(a,listOf("全部节点")+groups.map{it.name},groups.indexOfFirst{it.id==catalog.group}+1) {
        catalog.group=groups.getOrNull(it-1)?.id ?: 0;filter()
    },0,MATCH,1f)
    if(active.size>2) bar.put(roundButton(R.drawable.ic_caretdown,"全部分组"){groupSheet(active)},d(48),d(48),left=8)
    head.put(bar,MATCH,d(48),top=12)
    updateNodeList={filter(false)}
    list.adapter=adapter;filter(false);pageList=list
    return row(true).apply {put(head);put(empty,MATCH,d(52),top=12);put(list,MATCH,0,1f,top=12)}
}

fun RainActivity.nodeSheet(s:Source?) {
    val box=row(true).apply {tag="list"}
    val preview:((Feed)->Unit)?=s?.let {source->
        val title=txt("",15,tint(source)).wrapLines(2);box.put(title)
        val details=txt("",13,muted).wrapLines(2);box.put(details,top=3)
        val traffic=row(stackLabels);val upload=txt("",13,amber);val download=txt("",13,sky)
        if(stackLabels){traffic.put(upload);traffic.put(download)}
        else {traffic.put(upload,0,WRAP,1f);traffic.put(download,0,WRAP,1f)}
        box.put(traffic,top=3);box.space(d(7))
        fun bind(feed:Feed) {
            title.text="●  ${source.name}  ·  ${feed.servers.size} 个节点"
            val stamp=java.text.SimpleDateFormat("MM-dd HH:mm",Locale.ROOT).format(java.util.Date(feed.updated))
            details.text=listOf(feed.format,"更新于 $stamp").filter {it.isNotEmpty()}.joinToString("  ·  ")
            traffic.visibility=if(feed.upload!=null || feed.download!=null) View.VISIBLE else View.GONE
            upload.text="上传  "+(feed.upload?.let(::bytes)?:"未提供")
            download.text="下载  "+(feed.download?.let(::bytes)?:"未提供")
        }
        ::bind
    }
    val nodes=NodeAdapter(this,emptyList(),true,s!=null)
    val list=list(0).apply {setPadding(0,0,0,0);adapter=nodes}
    box.put(list,MATCH,0)
    var displayed:Feed?=null
    fun update() {
        // Refresh the open dialog in place when a download finishes. Avoid
        // retaining rows from the previous feed or replacing the window.
        val feed=s?.feed
        if(feed!=null && feed!==displayed) {preview?.invoke(feed);displayed=feed}
        nodes.rows=if(s==null) catalog.filtered(filter=0) else catalog.items(s).sortedBy{it.ms}
        val approx=if(stackLabels)d(145) else nodeRowHeight()+d(9)
        val ratio=if(s!=null && stackLabels).34f else .48f
        val targetHeight=minOf(nodes.count*approx,d((resources.configuration.screenHeightDp*ratio).toInt()))
        if(list.layoutParams.height!=targetHeight) list.layoutParams=list.layoutParams.apply {height=targetHeight}
        nodes.notifyDataSetChanged()
    }
    update()
    if(s!=null) box.put(primary(if(s.enabled)"查看分组" else "启用并查看分组"){
        if(!s.enabled) {catalog.change(s,true);save(true)};catalog.group=s.id;query="";starsOnly=false;go(1,true)
    },MATCH,d(50),top=10)
    sheet(if(s==null)"选择节点" else "节点预览",box)
    updateNodeSheet=::update
}

private class SourceRow(private val a: RainActivity,private val changed:()->Unit):LinearLayout(a) {
    val card=a.row(true);val name=a.txt("",17,Color.WHITE,true);val days=a.txt("",13,muted)
    val cloud=a.icon(R.drawable.ic_cloud);val toggle=a.rainSwitch();val amount=a.txt("",13);val pct=a.txt("",13)
    val quota=FrameLayout(a);val level=View(a);val detail=a.txt("",14)
    val edit=a.row()
    val preview=a.row()
    val updateLabel=a.txt("更新",14,Color.WHITE,true)
    private val wide=a.resources.configuration.run { screenWidthDp>=400 && fontScale<=1.05f }
    private val twoRows=a.stackLabels || a.resources.configuration.fontScale>1.12f
    val failure=a.txt("",14,danger).apply {
        isSingleLine=false;ellipsize=null;visibility=GONE
        accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val flags=Array(3){a.flag()}
    lateinit var source:Source
    init { with(a) {
        orientation=VERTICAL;put(card);space(d(13));card.setPadding(d(16),d(14),d(16),0)
        // Only the switch is actionable in this row. In particular the title,
        // cloud and gap next to the thumb must not open an editor.
        val head=row();cloud.pad(8,8);head.put(cloud,d(40),d(40))
        val labels=row(true)
        labels.put(name.wrapLines(2))
        if(!stackLabels)labels.put(days.wrapLines(),top=3)
        head.put(labels,0,WRAP,1f,left=if(stackLabels)8 else 11)
        head.put(toggle,WRAP,d(48),left=14)
        card.put(head)
        if(stackLabels)card.put(days.wrapLines(),top=4)
        card.put(failure,MATCH,WRAP,top=9)
        val usage=row()
        usage.put(amount.wrapLines(),0,WRAP,1f)
        usage.put(pct,WRAP,left=5)
        card.put(usage,top=10)
        quota.background=pill(4,0x30cfe3ff,0);quota.addView(level,1,MATCH);card.put(quota,MATCH,d(6),top=6)
        card.put(View(a).apply {setBackgroundColor(0x21d5edff)},MATCH,1,top=13)
        val actions=row().apply{pad(0,6)}
        val actionHeight=maxOf(d(48),updateLabel.lineHeight+d(14))
        edit.apply {
            gravity=Gravity.CENTER;minimumWidth=d(56)
            put(icon(R.drawable.ic_pencilsimple,sky),d(17),d(17))
            put(txt("编辑",14,sky,true),WRAP,left=5)
            action {form(source)}
        }
        preview.gravity=Gravity.CENTER
        flags.forEachIndexed {i,f-> preview.put(f,d(22),d(22),left=if(i==0)0 else -6)}
        preview.put(detail.wrapLines(),WRAP,WRAP,left=if(wide || twoRows)7 else 0)
        preview.put(icon(R.drawable.ic_caretright,muted),d(13),d(13),left=4)
        preview.minimumHeight=d(48)
        preview.action{nodeSheet(source)}
        val update=row().apply {
            gravity=Gravity.CENTER;pad(10);background=pill(18,0x6a102949,0x40a2dfff)
            put(icon(R.drawable.ic_arrowclockwise,sky),d(17),d(17))
            put(updateLabel,WRAP,left=5)
            action {transfers.refresh(source)}
        }
        if(twoRows) {
            card.put(preview,MATCH,WRAP,top=4)
            actions.put(edit,0,actionHeight,1f)
        } else {
            actions.put(edit,WRAP,actionHeight)
            actions.put(preview,0,WRAP,1f,left=12)
        }
        actions.put(update,WRAP,actionHeight,left=12)
        card.put(actions)
        quota.addOnLayoutChangeListener {_,_,_,_,_,_,_,_,_-> resize()}
    } }
    private fun resize() {
        val feed=source.feed
        val ratio=if(feed?.used!=null && feed.total!=null) feed.used.toDouble()/feed.total else 0.0
        val w=(quota.width*ratio.coerceIn(0.0,1.0)).toInt()
        if(level.layoutParams.width!=w) level.layoutParams=level.layoutParams.apply{width=w}
    }
    fun bind(s:Source): Unit = with(a) {
        source=s;val color=tint(s);val nodes=catalog.items(s)
        name.text=s.name
        edit.contentDescription="编辑订阅，${s.name}"
        cloud.setColorFilter(color);cloud.background=pill(14,mix(0xff233b56.toInt(),color,.27f))
        card.background=glass(24,if(s.enabled) color else Color.TRANSPARENT)
        toggle.setOnCheckedChangeListener(null);toggle.isChecked=s.enabled;toggle.contentDescription="启用${s.name}"
        toggle.setOnCheckedChangeListener {_,checked->
            if(!checked && inUse(s)) {
                bind(s)
                confirmAction("停用当前订阅","停用将断开当前 VPN，并取消这份订阅的备用授权。节点和收藏会保留。","确认停用",true){
                    if(catalog.sources.any{it===s}){changeSource(s,false);refresh();changed()}
                }
            } else {changeSource(s,checked);bind(s);changed()}
        }
        val feed=s.feed
        if(feed!=null) {
            val local=feed.sealedLink.isEmpty()
            val date=java.text.SimpleDateFormat("yyyy-MM-dd",Locale.ROOT)
            val status=transfers.status(s)
            val issue=status?.takeUnless {it=="正在更新…"}
            failure.visibility=if(issue!=null) VISIBLE else GONE
            failure.text=issue.orEmpty()
            days.text=when {
                status!=null && issue==null -> status
                !s.enabled -> "已停用"
                feed.sealedNodes.isEmpty() -> if(local) "请重新导入配置" else "请先更新订阅"
                feed.expiry!=null -> "到期 · "+date.format(java.util.Date(feed.expiry*1000))
                else -> (if(local) "本地导入 · " else "更新于 ")+date.format(java.util.Date(feed.updated))
            }
            updateLabel.text=if(local) "替换配置" else "更新订阅"
            amount.text=when {
                feed.used!=null->"已用 ${bytes(feed.used)}"+(feed.total?.let {" / ${bytes(it)}"}?:"")
                feed.total!=null->"总量 ${bytes(feed.total)}"
                else->"未提供流量信息"
            }
            pct.text=if(feed.used!=null && feed.total!=null) quotaPercent(feed.used,feed.total) else ""
            quota.visibility=if(pct.text.isEmpty()) View.GONE else View.VISIBLE
        }
        pct.setTextColor(color)
        level.background=pill(4,color,0);resize();detail.text="${nodes.size} 个节点"
        preview.contentDescription="预览${s.name}，${detail.text}"
        flags.forEachIndexed {i,f-> f.visibility=if((wide || twoRows) && i<nodes.size) View.VISIBLE else View.GONE;nodes.getOrNull(i)?.let {f.showFlag(it.flag)}}
    }
}

fun RainActivity.subscriptionsPage():View {
    if(storageIssue)return emptyPage(R.drawable.ic_cloud,"订阅读取失败","原资料已保留，可点右上角重新读取")
    if(catalog.sources.isEmpty()) return emptyPage(R.drawable.ic_cloud,"还没有订阅",
        "点右上角的 ＋ 导入链接或粘贴订阅内容")
    val a=this;val list=list();val head=row(true).apply {setPadding(0,d(12),0,0)}
    pageList=list
    val title=row().apply{pad(5)}
    if(!stackLabels)title.put(txt("我的订阅",16,Color.WHITE,true),0,WRAP,1f)
    val countLabel=txt("",13,muted)
    fun updateCount() { countLabel.text="已启用 ${catalog.sources.count{it.enabled}} / ${catalog.sources.size}" }
    updateCount();title.put(countLabel,WRAP)
    head.put(title,MATCH,d(50),top=4)
    list.addHeaderView(head,null,false)
    list.adapter=object:BaseAdapter() {
        override fun getCount()=catalog.sources.size
        override fun getItem(i:Int)=catalog.sources[i]
        override fun getItemId(i:Int)=getItem(i).id.toLong()
        override fun hasStableIds()=true
        override fun getView(i:Int,v:View?,p:ViewGroup)=(v as? SourceRow ?: SourceRow(a,::updateCount)).apply{bind(getItem(i))}
    }
    return list
}
