package local.rain.nativeapp

import android.app.Dialog
import android.graphics.*
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.view.*
import android.widget.*
import local.rain.nativeapp.Catalog.Phase

fun RainActivity.primary(text:String, destructive:Boolean=false, click:()->Unit)=txt(text,16,0xff09243e.toInt(),true).apply {
    background=pill(28,if(destructive) danger else sky,0);gravity=Gravity.CENTER;action(text,click)
}

fun RainActivity.sheet(name:String,inner:View,headerExtra:View?=null,footer:View?=null) {
    networkPanel?.pause();networkPanel=null
    updateNodeSheet=null
    backups.redraw=null;backups.refreshStatus=null
    dialog?.dismiss()
    val a=this
    val popup=Dialog(a,R.style.RainSheet)
    val window=popup.window!!
    window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    window.setDimAmount(.48f)
    if(inner.tag=="private") window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    if(Build.VERSION.SDK_INT>=30) {
        window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
    } else @Suppress("DEPRECATION") window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    window.setWindowAnimations(R.style.RainSheetMotion)
    val box=SheetColumn(a).apply {
        background=glass(32,solid=true)
        setPadding(d(17),d(7),d(17),d(16))
    }
    box.put(View(a).apply {background=pill(4,0x7ec0d3ed,0)},d(38),d(5))
    val head=row()
    if(headerExtra==null) {
        val title=txt(name,18,Color.WHITE,true)
        val wide=title.paint.measureText(name)>d(minOf(resources.configuration.screenWidthDp-18,560)-34-96)
        if(!wide)head.space(d(48))
        title.gravity=if(wide)Gravity.START or Gravity.CENTER_VERTICAL else Gravity.CENTER
        head.put(title.wrapLines(),0,WRAP,1f)
    } else {
        head.put(txt(name,17,Color.WHITE,true),WRAP,MATCH)
        head.put(headerExtra,0,MATCH,1f,left=12)
    }
    head.minimumHeight=d(60)
    head.put(roundButton(R.drawable.ic_x,"关闭"){popup.dismiss()},d(48),d(48));box.put(head)
    val scroll=if(inner is ListView || inner is ScrollView || inner is LogViewport) null else ScrollView(a).apply {
        isVerticalScrollBarEnabled=true;addView(inner,MATCH,WRAP)
    }
    box.body=scroll?:inner
    box.put(box.body)
    if(footer!=null)box.put(footer,top=8)
    var y0=0f
    head.setOnTouchListener {_,e ->
        when(e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {box.animate().cancel();y0=e.rawY-box.translationY}
            MotionEvent.ACTION_MOVE -> box.translationY=maxOf(0f,e.rawY-y0)
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> {
                if(e.actionMasked==MotionEvent.ACTION_UP && box.translationY>d(65)) popup.dismiss()
                else box.animate().translationY(0f).setDuration(192).start()
            }
        };true
    }
    // Own a full-window viewport so that OEM floating-dialog defaults cannot
    // impose a different width, or place the editor behind a docked IME.
    // The activity is recreated on density changes. Compute these once per
    // window, outside the frequent layout and keyboard callbacks.
    val edge=d(9)
    val gap=d(10)
    val maxPanelWidth=d(560)
    val inset=FrameLayout(a).apply {
        setPadding(edge,0,edge,gap)
        addView(box,FrameLayout.LayoutParams(MATCH,WRAP,Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        setOnClickListener {popup.dismiss()}
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    box.isClickable=true
    fun reveal() {
        val edit=inner.findFocus() as? EditText?:return
        if(!edit.isAttachedToWindow) return
        edit.requestRectangleOnScreen(Rect(0,-gap,edit.width,edit.height+gap),true)
    }
    val showEditor=Runnable{if(dialog===popup && inset.isAttachedToWindow)reveal()}
    fun requestReveal(){
        inset.removeCallbacks(showEditor)
        inset.post(showEditor)
    }
    var top=0;var bottom=0;var left=0;var right=0
    val visible=Rect();val location=IntArray(2)
    fun fit() {
        if(dialog!==popup || !inset.isAttachedToWindow || inset.width==0 || inset.height==0) return
        inset.getWindowVisibleDisplayFrame(visible);inset.getLocationOnScreen(location)
        val covered=(location[1]+inset.height-visible.bottom).coerceAtLeast(0)
        val lower=maxOf(bottom,if(visible.height()>0 && covered<inset.height) covered else 0)
        val side=maxOf(edge,(inset.width-left-right-maxPanelWidth)/2)
        val below=lower+gap
        // Some devices resize the window instead of reporting IME insets.
        // Intersect with the visible display frame, accounting for its origin.
        val above=maxOf(top,(visible.top-location[1]).coerceIn(0,inset.height))
        if(inset.paddingBottom!=below || inset.paddingTop!=above || inset.paddingLeft!=left+side || inset.paddingRight!=right+side) {
            inset.setPadding(left+side,above,right+side,below);requestReveal()
        }
    }
    if(Build.VERSION.SDK_INT>=30) inset.setOnApplyWindowInsetsListener {_,i->
        val safe=i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        top=safe.top;left=safe.left;right=safe.right;bottom=maxOf(safe.bottom,i.getInsets(WindowInsets.Type.ime()).bottom)
        fit();i
    }
    val layoutListener=ViewTreeObserver.OnGlobalLayoutListener{fit()}
    val focusListener=ViewTreeObserver.OnGlobalFocusChangeListener{_,next->
        if(next is EditText && dialog===popup)requestReveal()
    }
    val scrollListener=ViewTreeObserver.OnScrollChangedListener{if(dialog===popup)scene.reposition(box)}
    scroll?.addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->if(dialog===popup)reveal()}
    inset.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener{
        override fun onViewAttachedToWindow(v:View){
            val tree=v.viewTreeObserver
            tree.addOnGlobalLayoutListener(layoutListener)
            tree.addOnGlobalFocusChangeListener(focusListener)
            tree.addOnScrollChangedListener(scrollListener)
        }
        override fun onViewDetachedFromWindow(v:View){
            v.removeCallbacks(showEditor)
            val tree=v.viewTreeObserver
            if(!tree.isAlive)return
            tree.removeOnGlobalLayoutListener(layoutListener)
            if(scroll!=null)tree.removeOnGlobalFocusChangeListener(focusListener)
            tree.removeOnScrollChangedListener(scrollListener)
        }
    })
    popup.setContentView(inset);popup.setCanceledOnTouchOutside(true)
    popup.setOnDismissListener {
        transfers.dismiss(popup)
        if(dialog===popup) {
            backups.redraw=null;backups.refreshStatus=null
            closeUpdate(popup)
            if(showChecks!=null && checks.running) checks.cancel()
            networkPanel?.pause();networkPanel=null;dialog=null;showChecks=null;checkRates=null;updateNodeSheet=null
        }
    }
    window.setLayout(MATCH,MATCH)
    dialog=popup;popup.show();inset.requestApplyInsets()
}

// System back goes up one level. The close control dismisses the whole sheet.
internal fun RainActivity.parentSheet(open:()->Unit) {
    val origin=dialog?:return
    origin.setOnCancelListener{
        if(!isFinishing && !isDestroyed && foreground && (dialog===origin || dialog==null))open()
    }
}

fun RainActivity.form(source:Source?) {
    if(storageIssue){notice("订阅读取失败，已保护原资料。请重新打开 Rain");return}
    val a=this;val box=row(true)
    fun field(label:String) = EditText(a).apply {
        setSingleLine();textSize=16f;hint=label;setHintTextColor(muted);setTextColor(Color.WHITE)
        gravity=Gravity.START or Gravity.CENTER_VERTICAL;includeFontPadding=false
        imeOptions=android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        background=pill(17,0x287faeda);pad(14);importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled=false
    }
    val url=field("https://…").apply {inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS}
    val title=field("留空使用域名").apply {filters=arrayOf(InputFilter.LengthFilter(24));setText(source?.name.orEmpty())}
    val error=txt("",14,danger).apply {
        isSingleLine=false;ellipsize=null;minimumHeight=d(32);pad(0,5)
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val toggle=txt("粘贴内容",14,sky)
    val clearFeedback=object:android.text.TextWatcher {
        override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
        override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){}
        override fun afterTextChanged(s:android.text.Editable?) {
            if(error.text.isNotEmpty())error.text=""
        }
    }
    url.addTextChangedListener(clearFeedback)
    title.addTextChangedListener(clearFeedback)
    var pasted=false
    val enabled=a.rainSwitch().apply {isChecked=true;contentDescription="导入后启用"}
    run {
        box.tag="private"
        url.inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        url.imeOptions=url.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
        url.filters=arrayOf(InputFilter.LengthFilter(MAX_FEED))
        val head=row();val caption=txt("订阅链接",14,muted)
        fun updateInput() {
            error.text=""
            val local=source?.feed?.sealedLink?.isEmpty()==true
            caption.text=if(pasted) "节点或配置内容" else "HTTPS 订阅链接"
            toggle.text=if(pasted) "使用链接" else "粘贴内容"
            url.hint=when {source!=null->"留空仅修改名称";pasted->"粘贴节点、Base64、YAML 或 JSON";else->"https://…"}
            title.hint=if(pasted || local) "自定义订阅名称" else "留空使用域名"
        }
        toggle.action {
            if(pasted){pasted=false;url.text.clear();updateInput()}
            else {
                val value=runCatching {
                    val clip=getSystemService(android.content.ClipboardManager::class.java).primaryClip
                    if(clip!=null && clip.itemCount>0)clip.getItemAt(0).text?.toString()?.trim().orEmpty() else ""
                }.getOrDefault("")
                when {
                    value.isEmpty()->{pasted=true;updateInput();notice("剪贴板没有文字，可在输入框手动粘贴")}
                    value.length>MAX_FEED || value.toByteArray().size>MAX_FEED -> notice("内容超过 2 MiB")
                    else->{
                        pasted=httpsAddress(value)==null
                        if(value.startsWith("http://",true))notice("订阅链接需使用 HTTPS")
                        updateInput();url.setText(value);url.setSelection(url.length())
                    }
                }
            }
        }
        pasted=source?.feed?.sealedLink?.isEmpty()==true;updateInput()
        head.put(caption.wrapLines(),0,WRAP,1f)
        head.put(toggle,WRAP,d(48),left=6)
        box.put(head)
        box.put(url,MATCH,maxOf(d(50),url.lineHeight+d(12)))
    }
    box.put(txt("订阅名称",14,muted).apply{minimumHeight=d(39)},top=7);box.put(title,MATCH,maxOf(d(50),title.lineHeight+d(12)))
    if(source==null) {
        val enable=row();enable.put(txt("导入后启用").wrapLines(),0,WRAP,1f);enable.put(enabled,WRAP,d(48))
        enable.minimumHeight=d(52);box.put(enable,top=5)
    }
    box.put(error,MATCH,WRAP)
    lateinit var submit:TextView
    val submitTitle=if(source==null)"导入订阅" else "保存修改"
    // The background task owns the submitted values until it finishes.
    // Closing the sheet still cancels it, including when waiting for I/O.
    fun reading(busy:Boolean){
        url.isEnabled=!busy
        title.isEnabled=!busy
        enabled.isEnabled=!busy
        toggle.isEnabled=!busy
        submit.isEnabled=!busy
        submit.text=when { !busy->submitTitle; pasted->"正在解析…"; else->"正在下载…" }
        submit.contentDescription=submit.text
    }
    submit=primary(submitTitle){
        val input=url.text.toString().trim()
        val link=if(pasted) null else httpsAddress(input)
        val name=title.text.toString().trim().ifEmpty {link?.host?.take(24).orEmpty()}
        when {
            source==null && pasted && input.isBlank()->error.text="请先粘贴完整的订阅内容"
            !pasted && (source==null || input.isNotEmpty()) && link==null->error.text="请输入完整的 HTTPS 订阅链接"
            name.isEmpty()->error.text="请填写名称"
            catalog.duplicate(name,source)->error.text="这个名称已被使用"
            input.isNotEmpty()-> {
                reading(true);error.text=""
                transfers.load(source,name,enabled.isChecked,input,pasted,dialog) {message->
                    reading(false);error.text=message
                }
            }
            else -> {
                source?.name=name
                save(true);dialog?.dismiss();refresh()
            }
        }
    }
    box.put(submit,MATCH,d(50))
    if(source?.previous!=null)box.put(choice("恢复上一版订阅"){restoreFeed(source)},top=8)
    if(source!=null) box.put(txt("删除订阅",16,danger).apply {
        gravity=Gravity.CENTER;action {
            val confirm=row(true)
            val disconnect=inUse(source)
            confirm.put(txt("确定删除「${source.name}」和关联收藏？"+if(disconnect)"当前连接也会断开。" else "",15,muted).apply {isSingleLine=false;gravity=Gravity.CENTER},top=8)
            confirm.put(primary("确认删除",true){dialog?.dismiss();changeSource(source,false,true)},MATCH,d(50),top=22)
            confirm.put(txt("取消",16,sky).apply {gravity=Gravity.CENTER;action{form(source)}},MATCH,d(50))
            sheet("删除订阅",confirm)
        }
    },MATCH,d(50),top=8)
    sheet(if(source==null)"添加订阅" else "编辑订阅",box)
}

fun RainActivity.groupSheet(active:List<Source>) {
    val a=this
    val all=Source(0,"全部节点")
    val groups=SheetList(a).apply {
        adapter=object:BaseAdapter() {
            override fun getCount()=active.size+1
            override fun getItem(i:Int)=if(i==0) all else active[i-1]
            override fun getItemId(i:Int)=getItem(i).id.toLong()
            override fun getView(i:Int,reuse:View?,parent:ViewGroup):View {
                val line=reuse as? LinearLayout ?: row().apply {
                    minimumHeight=d(50)
                    put(txt("●"),d(26));put(txt("").wrapLines(),0,WRAP,1f)
                    put(icon(R.drawable.ic_check,sky),d(20),d(20))
                }
                val s=getItem(i)
                (line.getChildAt(0) as TextView).setTextColor(if(i==0)muted else tint(s))
                (line.getChildAt(1) as TextView).text=s.name
                line.getChildAt(2).visibility=if(catalog.group==s.id) View.VISIBLE else View.GONE
                line.action(s.name){catalog.group=s.id;go(1,true)}
                return line
            }
        }
        setSelection(active.indexOfFirst{it.id==catalog.group}+1)
    }
    sheet("订阅分组",groups)
}

fun RainActivity.checkSheet() {
    val box=row(true);val status=txt("",14,muted);val count=txt("",14,sky,true).wrapLines()
    // The sheet covers the home graph. Mirror the same session sample in
    // its existing header; showing it never starts a network request.
    val rates=if(catalog.phase==Phase.CONNECTED && !stackLabels) row().also {line->
        checkRates=Array(2) {i->RateValue(this,i).also {
            it.setRate(Tunnel.rates.rate(i));line.put(it,0,MATCH,1f,left=if(i==1) 6 else 0)
        }}
    } else null
    val head=row(stackLabels).apply {pad(4,4);minimumHeight=d(44)}
    if(stackLabels){head.put(status.wrapLines());head.put(count,top=3)}
    else {head.put(status.wrapLines(),0,WRAP,1f);head.put(count,WRAP,left=6)}
    box.put(head)
    val routes=note(checks.explanation(),muted,12)
    box.put(routes)
    val labels=mutableListOf<TextView>()
    val columns=if(checkColumns(resources.configuration.screenWidthDp,resources.configuration.fontScale)) 2 else 1
    for(i in 0 until siteNames.size/columns) {
        val line=row()
        for(j in 0 until columns) {
            val cell=row().apply {pad(9);background=pill(14,0x5b324e6c)}
            cell.minimumHeight=d(45)
            cell.put(txt(siteNames[i*columns+j],13).wrapLines(),0,WRAP,1f)
            val label=txt("",12,mint);labels.add(label);cell.put(label,WRAP,left=3)
            line.put(cell,0,WRAP,1f,left=if(j==1)6 else 0)
        }
        box.put(line,top=6)
    }
    val retry=primary("重新检测"){if(checks.running) checks.cancel() else checks.start()}
    val failed=txt("仅重测未通过站点",14,sky).apply {gravity=Gravity.CENTER;action {checks.start(true)}}
    box.put(retry,MATCH,d(50),top=20);box.put(failed,MATCH,d(48),top=5)
    run {
        showChecks={
            rates?.visibility=if(catalog.phase==Phase.CONNECTED) View.VISIBLE else View.INVISIBLE
            val info=(checks.timeInfo()+checks.explanation()).trim()
            routes.text=info
            routes.visibility=if(info.isEmpty())View.GONE else View.VISIBLE
            status.text=if(checks.viaNode) (if(catalog.phase==Phase.CONNECTED) "当前节点" else "所选节点")+" · "+catalog.current?.name else "直连 · ${device.network.transport.ifEmpty {"离线"}}"
            count.text=summary();count.setTextColor(checkColor())
            labels.forEachIndexed {i,v->
                v.text=checks.label(i)
                v.contentDescription=checks.description(i)
                v.setTextColor(when(v.text.toString()) {"可达"->mint;"…"->sky;"—"->muted;else->amber})
            }
            retry.text=if(checks.running) "停止检测" else if(checks.done==0) "开始检测" else "全部重测"
            retry.contentDescription=retry.text
            retry.isEnabled=checks.running || checks.available
            retry.alpha=if(retry.isEnabled) 1f else .5f
            failed.visibility=if(!checks.running && checks.available && checks.done>checks.ok && checks.ok>0) View.VISIBLE else View.GONE
        }
        checks.sync(details=true,opening=true);sheet("连通性检测",box,rates)
    }
}

fun RainActivity.settingsPage(): View {
    val a=this
    val compact=stackLabels && resources.configuration.screenHeightDp<640
    val box=row(true).apply {
        setPadding(d(pageInset),d(if(compact)4 else 12),d(pageInset),d(if(compact)6 else 18))
    }
    fun group()=row(true).apply {
        background=glass(24)
        box.put(this,top=if(compact){if(box.childCount==0)0 else 10}else if(box.childCount==0)8 else 18)
    }
    fun item(parent:LinearLayout,iconId:Int,color:Int,label:String,value:TextView?=null,action:()->Unit) {
        val line=row().apply{pad(15,if(compact)4 else 9);minimumHeight=d(if(compact)50 else 56)}
        line.put(icon(iconId).apply{pad(5,5);background=pill(8,color,0)},d(30),d(30))
        if(stackLabels && value!=null) {
            val words=row(true)
            words.put(txt(label,16).wrapLines())
            words.put(value,top=3)
            line.put(words,0,WRAP,1f,left=12)
        }else{
            line.put(txt(label,16).wrapLines(),0,WRAP,1f,left=12)
            if(value!=null)line.put(value,WRAP,left=6)
        }
        line.put(icon(R.drawable.ic_caretright,muted),d(16),d(16),left=6)
        line.action {
            action()
            if(value!=null && dialog==null)line.post {
                if(line.isShown)line.requestRectangleOnScreen(Rect(0,0,line.width,line.height))
            }
        }
        if(parent.childCount>0)parent.put(View(a).apply{setBackgroundColor(0x24ffffff)},MATCH,1,left=58)
        parent.put(line)
    }
    val support=group()
    // Preserve an exit for profiles restricted by an earlier preview.
    if(AppScopes.hasSaved(this))item(support,R.drawable.ic_gearsix,0xff208881.toInt(),"已选应用"){appScopePage()}
    item(support,R.drawable.ic_waveform,0xff00a991.toInt(),"日志"){history()}
    item(support,R.drawable.ic_globe,0xff398cf8.toInt(),"本机网络状态"){networkSheet()}
    val look=group()
    item(look,R.drawable.ic_imagesquare,0xff398cf8.toInt(),"壁纸",txt(if(water)"水光" else "星湖",14,muted).wrapLines()) {
        val choices=row()
        listOf("星湖","水光").forEachIndexed {i,label->
            val cell=row(true);cell.put(ImageView(a).apply{setImageResource(if(i==0)R.drawable.alpine else R.drawable.water);scaleType=ImageView.ScaleType.CENTER_CROP;background=pill(16);clipToOutline=true},MATCH,d(225))
            cell.put(txt(label+if(water==(i==1))" ✓" else "",15,sky).apply{gravity=Gravity.CENTER},MATCH,d(48))
            cell.action(label){chooseWallpaper(i==1)};choices.put(cell,0,WRAP,1f,left=i*12)
        };sheet("壁纸",choices)
    }
    item(look,R.drawable.ic_info,0xff636da3.toInt(),"连接通知"){notificationPage()}
    val version=txt(BuildConfig.VERSION_NAME,14,muted).wrapLines().apply {
        accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    item(look,R.drawable.ic_arrowclockwise,0xff398cf8.toInt(),"应用更新",version){updates.open(version)}
    return ScrollView(a).apply{isVerticalScrollBarEnabled=false;addView(box,MATCH,WRAP)}
}
