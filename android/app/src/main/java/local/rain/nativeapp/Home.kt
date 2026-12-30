package local.rain.nativeapp

import android.graphics.*
import android.view.Gravity
import android.view.View
import android.widget.*
import local.rain.nativeapp.Catalog.Phase
import java.util.Locale

// Only the ink changes. Keep the measured width fixed when the number of
// digits changes so that neither card nor scroll container needs remeasurement.
internal class RateValue(a:RainActivity,private val compactSeries:Int?=null):View(a) {
    private val prefix=when(compactSeries) {0->"↑ ";1->"↓ ";else->""}
    private val scale=resources.configuration.fontScale.coerceAtMost(1.15f)*resources.displayMetrics.density
    private val text=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color=when(compactSeries) {0->amber;1->sky;else->Color.WHITE};typeface=Typeface.DEFAULT_BOLD
        textSize=(if(compactSeries!=null) 13 else if(resources.configuration.screenWidthDp<370) 20 else 25)*scale
    }
    private val unit=Paint(Paint.ANTI_ALIAS_FLAG).apply {color=muted;textSize=12f*scale}
    private var suffix="B/s"
    private var amount="0"
    val readoutHeight=maxOf(a.d(25),kotlin.math.ceil(text.descent()-text.ascent()).toInt()+a.d(1))
    private val gap=a.d(if(compactSeries!=null) 3 else 5)
    init { contentDescription="$prefix$amount $suffix" }
    fun setRate(perSecond:Float) {
        val units=if(perSecond>=1f) "MB/s" else if(perSecond>=1f/1024) "KB/s" else "B/s"
        val value=when(units) {
            "MB/s" -> String.format(Locale.ROOT,"%.2f",perSecond)
            "KB/s" -> String.format(Locale.ROOT,"%.1f",perSecond*1024)
            else -> (perSecond*1048576).toInt().toString()
        }
        if(amount==value && suffix==units) return
        amount=value;suffix=units;contentDescription="$prefix$amount $suffix";invalidate()
    }
    override fun onDraw(c:Canvas) {
        val y=(height-text.ascent()-text.descent())*.5f
        val label=prefix+amount
        val x=text.measureText(label)+gap
        val fit=minOf(1f,width/(x+unit.measureText(suffix)))
        c.save();c.scale(fit,fit,0f,height*.5f)
        c.drawText(label,0f,y,text);c.drawText(suffix,x,y,unit);c.restore()
    }
}

// A fixed-size readout. Only the ink changes, so a new memory value
// cannot trigger a second layout of the ScrollView or a font-size search.
internal class MemoryValue @JvmOverloads constructor(a:android.content.Context,total:Boolean=false):View(a) {
    private val ink=Paint(Paint.ANTI_ALIAS_FLAG).apply{
        color=if(total)mint else Color.WHITE
        textSize=android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
            16f,resources.displayMetrics)
        typeface=Typeface.create("sans-serif-medium",Typeface.BOLD)
        textAlign=Paint.Align.CENTER
        fontFeatureSettings="tnum"
    }
    private val lineHeight=ink.descent()-ink.ascent()
    private var value="…"
    private var span=ink.measureText(value)
    init {
        // The card exposes one complete, named reading for accessibility.
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    fun show(text:String) {
        if(value==text)return
        value=text
        span=ink.measureText(value)
        invalidate()
    }
    override fun onDraw(c:Canvas) {
        if(width<=0 || height<=0)return
        val fit=minOf(1f,(width-2).coerceAtLeast(1)/maxOf(span,1f),height/lineHeight)
        val x=width*.5f
        val y=height*.5f
        val save=c.save()
        c.scale(fit,fit,x,y)
        c.drawText(value,x,y-(ink.ascent()+ink.descent())*.5f,ink)
        c.restoreToCount(save)
    }
}

class Home(private val a:RainActivity) {
    private val box=a.row(true).apply {pad(a.pageInset)}
    val view:ScrollView=object:ScrollView(a) {
        init {
            isFillViewport=true
            isVerticalScrollBarEnabled=false
            overScrollMode=OVER_SCROLL_NEVER
            addView(box,MATCH,WRAP)
        }
        override fun onMeasure(w:Int,h:Int) {
            // This viewport is measured *after* the page header, navigation,
            // safe insets and any keyboard. Screen metrics include those areas.
            fit(MeasureSpec.getSize(w),MeasureSpec.getSize(h))
            super.onMeasure(w,h)
        }
        private fun clipMotion() {
            val start=scrollY
            val end=start+height
            particles.inViewport(orb.top>=start && orb.bottom<=end)
            strip?.inViewport(graph.top>=start && graph.bottom<=end)
        }
        override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
            super.onLayout(changed,l,t,r,b)
            clipMotion()
        }
        override fun onScrollChanged(x:Int,y:Int,oldX:Int,oldY:Int) {
            super.onScrollChanged(x,y,oldX,oldY)
            clipMotion()
        }
    }
    private val active get()=a.catalog.phase==Phase.CONNECTED
    private val type=HomeText(a)
    private val clock=MotionClock()
    private val orb=FrameLayout(a)
    private val status=type.track(a.txt("",22,Color.WHITE,true),22).apply {
        gravity=Gravity.CENTER
        setShadowLayer(a.d(5).toFloat(),0f,2f,0xde071832.toInt())
    }
    private val timer=Chronometer(a).apply {
        gravity=Gravity.CENTER
        includeFontPadding=false
        setTextColor(0xffd8fff3.toInt())
        typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
        textSize=15f
        setShadowLayer(a.d(4).toFloat(),0f,2f,0xef061637.toInt())
        fontFeatureSettings="tnum"
        visibility=View.GONE
    }
    private val sessionLine=FrameLayout(a)
    private val mainIcon=a.icon(R.drawable.ic_power)
    private var showing=false
    private var measuredPhase:Phase?=null
    private val globe=Globe(a,a.orbBitmap)
    private val particles=ParticleLayer(a,clock)
    private val memoryValues=List(3){MemoryValue(a,it==0)}
    private val memoryCard=a.row().apply {
        background=a.glass(23)
        pad(5,4)
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription="内存占用"
        val h=(a.txt("0",16).lineHeight+a.d(2)).coerceIn(a.d(21),a.d(29))
        for((i,name) in listOf("内存占用","软件进程","内核进程").withIndex()){
            if(i>0)put(View(a).apply{setBackgroundColor(0x30ceeaff)},1,a.d(32))
            val line=a.row(true)
            line.put(type.track(a.txt(name,13,muted),13).wrapLines().apply{gravity=Gravity.CENTER})
            // Leave clear gutters even when a large system font uses every pixel.
            val value=FrameLayout(a).apply {pad(4);addView(memoryValues[i],MATCH,MATCH)}
            line.put(value,MATCH,h,top=2)
            put(line,0,WRAP,1f)
        }
    }
    private var pendingMemory:MemorySample?=null
    private var firstMemory=true
    private fun showMemory(value:MemorySample){
        if(memoryCard.contentDescription!=value.description) {
            memoryValues[0].show(value.text)
            memoryValues[1].show(value.mainText)
            memoryValues[2].show(value.coreText)
            memoryCard.contentDescription=value.description
        }
    }
    // Commit both changes in the same frame. Keep the first sample and
    // state transitions immediate, and keep the clock independent of I/O.
    private val memory=MemoryWatch(a,clockElapsed={
        if(timer.visibility==View.VISIBLE)android.os.SystemClock.elapsedRealtime()-timer.base else null
    }){value->
        if(firstMemory || timer.visibility!=View.VISIBLE) {
            firstMemory=false
            showMemory(value)
        }else pendingMemory=value
    }
    private fun resetMemoryFrame(){
        firstMemory=true
        pendingMemory=null
    }
    fun focusChanged(focused:Boolean) {
        val watch=focused && showing && a.foreground && a.page==0
        if(!watch)resetMemoryFrame()
        memory.visible(watch)
        particles.play(watch)
        strip?.play(watch)
        if(watch && timer.visibility==View.VISIBLE)timer.start() else timer.stop()
    }
    private val summary=type.track(a.txt("",14,mint),14)
    private val latency=type.track(a.txt("",14,muted),14)
    private val nodeName=type.track(a.txt("",16,Color.WHITE,true),16)
    private val nodeInfo=type.track(a.txt("",13,muted),13)
    private val nodeFlag=a.flag()
    private val inset=if(a.resources.configuration.screenWidthDp<360)12 else 16
    private val endpoint=a.row().apply {pad(inset,4)}
    private val panel=a.row(true).apply {background=a.glass(27)}
    private val checkTarget=a.row()
    private val modes=LensBar(a,a.routes,Tunnel.pending?.mode?:a.mode) {a.chooseMode(it)}
    private val numbers=Array(2){RateValue(a)}
    private val rates=a.row()
    private val baselines=Array(numbers.size){View(a)}
    private val graph=FrameLayout(a)
    private var strip:FlowStrip?=null
    fun surfaceOpacity(value:Float) {
        particles.pageOpacity(value);strip?.pageOpacity(value)
    }
    private val updateRates:()->Unit={
        for(i in 0..1) {
            val rate=Tunnel.rates.rate(i)
            numbers[i].setRate(rate)
            a.checkRates?.get(i)?.setRate(rate)
        }
    }
    fun running(visible:Boolean) {
        showing=visible
        focusChanged(a.hasWindowFocus())
        particles.connecting(visible && (a.catalog.phase==Phase.WAIT || Tunnel.pending!=null))
        if(visible && active) {
            Tunnel.onRates=updateRates
            updateRates()
        } else if(Tunnel.onRates===updateRates) Tunnel.onRates=null
    }
    // Keep the globe's surface attached through connect, cancel and disconnect.
    fun updateConnection() {
        val phase=a.catalog.phase
        if(measuredPhase!=phase){
            measuredPhase=phase
            resetMemoryFrame()
            memory.changed()
        }
        val setup=when {
            a.storageIssue -> "重新读取订阅"
            a.catalog.sources.isEmpty() -> "添加订阅"
            else -> "管理订阅"
        }
        if(a.catalog.current==null)mainIcon.setImageResource(when {
            phase!=Phase.OFF -> R.drawable.ic_power
            a.storageIssue -> R.drawable.ic_arrowclockwise
            a.catalog.sources.isEmpty() -> R.drawable.ic_plus
            else -> R.drawable.ic_cloud
        })
        orb.contentDescription=when(phase) {
            Phase.OFF -> if(a.catalog.current==null) setup else "连接"
            Phase.WAIT -> "取消连接"
            Phase.CONNECTED -> "断开连接"
        }
        val pending=Tunnel.pending
        val desired=pending?.mode?:a.mode
        if(modes.selection!=desired) modes.select(desired)
        val newNode=pending?.takeIf {it.nodeId!=a.catalog.current?.id}
        val switching=pending!=null
        status.text=when(phase) {
            Phase.OFF -> if(a.catalog.current==null) setup else "未连接"
            Phase.WAIT -> "正在连接"
            Phase.CONNECTED -> when {switching->"正在切换";Tunnel.networkBusy->"正在恢复";!Tunnel.networkReady->"等待网络";else->"已连接"}
        }
        status.setTextColor(if(active && !switching) 0xffb1ffe0.toInt() else Color.WHITE)
        val timing=active && !switching
        if(!timing)resetMemoryFrame()
        if(timing && timer.base!=Tunnel.rates.origin) timer.base=Tunnel.rates.origin
        timer.visibility=if(timing) View.VISIBLE else View.GONE
        if(timing && showing && a.hasWindowFocus()) timer.start() else timer.stop()
        particles.connecting(showing && (phase==Phase.WAIT || switching))
        a.catalog.current?.let {
            latency.text=it.delay;latency.setTextColor(it.delayColor)
            nodeName.text=it.name;nodeFlag.showFlag(it.flag)
            nodeInfo.text=when {
                pending?.checkingCommit==true -> "正在核实当前线路，可点上方断开"
                newNode!=null -> "切换至 ${a.catalog.enabledNode(newNode.nodeId)?.name?:newNode.feed.servers[newNode.index].label}"
                active && Tunnel.networkMessage!=null -> Tunnel.networkMessage
                active && Tunnel.flags and 8!=0 -> "多个网站连接失败 · 点此检查"
                a.connectionIssue!=null -> a.connectionIssue
                active && Tunnel.apps.limited -> Tunnel.apps.label+if(a.mode==2)" · 直连中" else " · "+a.routes[a.mode]+"模式"
                a.mode==2 -> if(active)"直连中 · 未使用节点" else "直连模式 · 不使用节点"
                it.measuredAt>0 -> it.probeLabel()
                else -> "${it.source.name} · ${it.protocol}"
            }
            nodeInfo.setTextColor(if(a.connectionIssue==null) muted else amber)
            val hideDelay=switching || a.connectionIssue!=null || active && (Tunnel.networkMessage!=null || Tunnel.flags and 8!=0)
            latency.visibility=if(hideDelay || a.mode==2 || active && Tunnel.apps.limited || it.ms !in 1..65535) View.GONE else View.VISIBLE
            val action=when {
                active && Tunnel.flags and 8!=0 -> "检查当前节点"
                a.mode==2 -> "直连模式，选择节点"
                active -> "切换节点，使用中"
                else -> "切换节点，已选择"
            }
            endpoint.contentDescription=listOfNotNull(action,it.name,nodeInfo.text.toString(),
                latency.text.toString().takeIf{latency.visibility==View.VISIBLE}).joinToString("，")
        }
        val chart=graph
        if(!active) numbers.forEach {it.setRate(0f)}
        if(active) {
            if(strip==null) {
                val flow=FlowStrip(a,clock,Tunnel.rates.origin)
                strip=flow
                chart.addView(flow,FrameLayout.LayoutParams(MATCH,1,Gravity.BOTTOM).apply {bottomMargin=a.d(3)})
            }
        } else {
            strip?.let {it.play(false);chart.removeView(it)}
            strip=null
        }
        baselines.forEach {it.visibility=if(strip==null) View.VISIBLE else View.INVISIBLE}
    }
    fun updateChecks() {
        summary.text=a.summary()
        summary.setTextColor(a.checkColor())
        checkTarget.contentDescription="连通性检测"
        if(android.os.Build.VERSION.SDK_INT>=30)checkTarget.stateDescription=summary.text
    }
    private fun buildGraph(chart:FrameLayout) = with(a) {
        for(i in 0..1) {
            val card=row(true).apply {background=glass(24);clipToOutline=true}
            val tag=row().apply {pad(inset)}
            val color=if(i==0) amber else sky
            tag.put(icon(if(i==0) R.drawable.ic_arrowup else R.drawable.ic_arrowdown,color),d(16),d(16))
            tag.put(type.track(txt(if(i==0) "上传" else "下载",14,color),14),0,WRAP,1f,left=5)
            card.space(d(4),.19f)
            card.put(tag,MATCH,WRAP)
            val value=row().apply {pad(inset)}
            value.put(numbers[i],MATCH,numbers[i].readoutHeight)
            card.put(value);card.space(d(4),.69f)
            baselines[i].background=android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.TRANSPARENT,color,color,Color.TRANSPARENT))
            card.put(baselines[i],MATCH,d(2));card.space(d(4),.12f)
            rates.put(card,0,MATCH,1f, left=if(i==1)12 else 0)
        }
        chart.addView(rates,MATCH,MATCH)
    }
    // Reserve real text and touch heights first. Share only the remaining
    // pixels among decoration, padding and the chart. If the minimum cannot
    // fit (e.g. split screen), the unchanged column scrolls to its last item.
    private fun fit(width:Int,height:Int) {
        val inner=(width-box.paddingLeft-box.paddingRight).coerceAtLeast(1)
        val exact=View.MeasureSpec.makeMeasureSpec(inner,View.MeasureSpec.EXACTLY)
        val free=View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED)
        fun View.natural():Int {
            measure(exact,free)
            return measuredHeight
        }
        val hasNode=panel.parent===box
        type.window(inner,height)
        var graphMin:Int
        var fixed:Int
        do {
            val timerHeight=maxOf(a.d(18),timer.lineHeight)
            if(sessionLine.minimumHeight!=timerHeight)sessionLine.minimumHeight=timerHeight
            graphMin=rates.natural()
            fixed=0
            for(i in 0 until box.childCount) {
                val child=box.getChildAt(i)
                if(child===orb || child===graph || child is Space || child.visibility==View.GONE)continue
                val lp=child.layoutParams as LinearLayout.LayoutParams
                if(child===memoryCard || child===panel)lp.height=WRAP
                fixed+=if(lp.height>=0)lp.height else child.natural()
            }
            val minimum=fixed+graphMin+a.d(48)+(if(hasNode)3 else 1)*a.d(4)
        } while(minimum>height && type.tighten())
        val plan=homeDimensions(height,inner,fixed,graphMin,hasNode,a::d)
        orb.layoutParams.apply { this.width=plan.diameter;this.height=plan.diameter }
        mainIcon.layoutParams.apply {
            this.width=maxOf(a.d(23),plan.diameter/3)
            this.height=this.width
        }
        graph.layoutParams.height=graphMin+plan.chartExtra
        strip?.layoutParams?.height=a.d(7)+(plan.chartExtra*.69f).toInt()
        memoryCard.layoutParams.height=memoryCard.measuredHeight+plan.cardExtra
        if(hasNode) {
            panel.layoutParams.height=panel.measuredHeight+plan.cardExtra
            (panel.layoutParams as LinearLayout.LayoutParams).topMargin=plan.gap
            (modes.layoutParams as LinearLayout.LayoutParams).topMargin=plan.gap
        }
        (memoryCard.layoutParams as LinearLayout.LayoutParams).topMargin=plan.gap
        (graph.layoutParams as LinearLayout.LayoutParams).topMargin=plan.beforeChart
        (orb.layoutParams as LinearLayout.LayoutParams).topMargin=plan.beforeOrb
    }
    init { with(a) {
        val size=d(192)
        orb.addView(globe,MATCH,MATCH)
        orb.addView(particles,MATCH,MATCH)
        orb.addView(mainIcon,FrameLayout.LayoutParams((size*.33).toInt(),(size*.33).toInt(),Gravity.CENTER))
        orb.action{
            when {
                catalog.phase!=Phase.OFF -> toggleConnection()
                storageIssue -> recreate()
                catalog.sources.isEmpty() -> form(null)
                else -> toggleConnection()
            }
        }
        box.put(orb,size,size)
        status.minimumHeight=d(28)
        box.put(status)
        type.track(timer,15)
        timer.setOnChronometerTickListener{
            pendingMemory?.let{value->pendingMemory=null;showMemory(value)}
        }
        sessionLine.addView(timer,MATCH,WRAP)

        // Reserve the clock row to keep every action in place while connecting.
        sessionLine.minimumHeight=maxOf(d(18),timer.lineHeight)
        box.put(sessionLine,MATCH,WRAP)
        buildGraph(graph)
        box.put(graph,MATCH,WRAP)
        updateConnection()
        fun addMemory(){ box.put(memoryCard) }
        val n=catalog.current
        if(n!=null) {
            endpoint.put(nodeFlag,d(35),d(35))
            val names=row(true)
            names.put(ReadingRow(a,nodeName,latency))
            names.put(nodeInfo.wrapLines(),top=2)
            endpoint.put(names,0,WRAP,1f,left=12)
            endpoint.action("当前为${n.name}，查看线路"){if(active && Tunnel.flags and 8!=0)backupPage() else nodeSheet(null)}
        } else {
            // The main action already opens the only relevant next step.
            val caption=when {
                storageIssue->"订阅读取失败，已保留原资料"
                catalog.sources.isEmpty()->null
                else->"请先启用一份订阅"
            }
            if(caption!=null)box.put(note(caption,if(storageIssue)amber else muted).apply{gravity=Gravity.CENTER})
            addMemory()
            return@with
        }
        endpoint.put(icon(R.drawable.ic_caretright,muted),d(16),d(16),left=8)
        endpoint.minimumHeight=d(52);panel.put(endpoint,MATCH,WRAP,.67f);panel.put(View(a).apply {setBackgroundColor(0x25ceeaff)},MATCH,1,left=65)
        val checks=checkTarget.apply {pad(inset,3);minimumHeight=d(48);action("连通性检测"){checkSheet()}}
        checks.put(icon(R.drawable.ic_globe,0xffd5eaff.toInt()),d(24),d(24),left=5)
        val pair=ReadingRow(a,type.track(txt("连通性检测",15),15),summary)
        checks.put(pair,0,WRAP,1f,left=18)
        checks.put(icon(R.drawable.ic_caretright,muted),d(16),d(16),left=8)
        panel.put(checks,MATCH,WRAP,.33f);box.put(panel);updateChecks()
        box.put(modes,MATCH,maxOf(d(48),summary.lineHeight+d(12)))
        addMemory()
    } }
}
