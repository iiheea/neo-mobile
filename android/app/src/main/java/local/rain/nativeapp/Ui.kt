package local.rain.nativeapp

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.*
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import android.widget.*
import kotlin.math.abs
import kotlin.math.roundToInt

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
internal fun checkColumns(widthDp:Int,fontScale:Float)=minOf(560,widthDp-18)-34>=42+236*fontScale
// Cards keep a single row only while there is room for both the title
// and its value at the user's font size.
internal val Context.stackLabels get()=resources.configuration.let{
    it.fontScale>=1.30f || it.screenWidthDp<360
}
internal fun TextView.wrapLines(max:Int=Int.MAX_VALUE):TextView=apply{
    isSingleLine=false;maxLines=max
    ellipsize=if(max==Int.MAX_VALUE)null else TextUtils.TruncateAt.END
}
val sky = 0xff7ad1ff.toInt()
val muted = 0xffd1e1f4.toInt()
val mint = 0xff6ceac3.toInt()
val amber = 0xffffbd72.toInt()
val danger = 0xffff9795.toInt()
val material = 0xd829405d.toInt()
fun Context.d(n: Int) = (n * resources.displayMetrics.density).roundToInt()
fun Context.pill(radius: Int, fill: Int = material, stroke: Int = 0x23dfedff, end: Int? = null) =
    GradientDrawable().apply {
        cornerRadius = d(radius).toFloat()
        if (end == null) setColor(fill) else {
            orientation = GradientDrawable.Orientation.TL_BR
            colors = intArrayOf(fill, end)
        }
        if (stroke != 0) setStroke(maxOf(1,d(1)/2),stroke)
    }
fun Context.txt(label: String, sp: Int = 15, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
    text = label
    textSize = sp.toFloat()
    setTextColor(color)
    if (bold) typeface = Typeface.create("sans-serif-medium",Typeface.BOLD)
    includeFontPadding = false
    isSingleLine = true
    ellipsize = TextUtils.TruncateAt.END
    gravity = Gravity.CENTER_VERTICAL
}
fun Context.icon(id: Int, tint: Int = Color.WHITE, size: Int = 24) = ImageView(this).apply {
    setImageResource(id)
    setColorFilter(tint)
    scaleType = ImageView.ScaleType.FIT_CENTER
    minimumWidth = d(size); minimumHeight = d(size)
}
fun Context.row(vertical: Boolean = false) = LinearLayout(this).apply {
    orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    gravity = if (vertical) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
}
fun LinearLayout.put(view: View,w: Int = MATCH,h: Int = WRAP,weight: Float = 0f,top: Int = 0,left: Int = 0) {
    addView(view, LinearLayout.LayoutParams(w,h,weight).apply { topMargin = context.d(top); leftMargin = context.d(left) })
}
fun LinearLayout.space(px: Int = 0, weight: Float = 0f) = put(Space(context),px,px,weight)
fun View.pad(x: Int, y: Int = 0) = setPadding(context.d(x),context.d(y),context.d(x),context.d(y))
fun View.action(label: String? = null, block: () -> Unit) {
    contentDescription = label
    isFocusable = true
    setOnClickListener { block() }
    setOnTouchListener { view,event ->
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> view.alpha = .71f
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.alpha = 1f
        }
        false
    }
}
fun RainActivity.roundButton(id: Int, label: String, click: () -> Unit) = icon(id,Color.WHITE,22).apply {
    background = glass(25)
    pad(10,10); action(label,click)
}
fun Context.flag() = ImageView(this).apply {
    scaleType = ImageView.ScaleType.CENTER_CROP
    background = pill(24,0xff1c354e.toInt(),0); clipToOutline = true
}
private val flags by lazy {android.util.LruCache<String,android.graphics.Bitmap>(24)}
fun ImageView.showFlag(code:String) {
    val bitmap=if(!Regions.valid(code)) null else flags.get(code)?:runCatching {
        context.assets.open("flags/$code.webp").use {android.graphics.BitmapFactory.decodeStream(it)}?.also {flags.put(code,it)}
    }.getOrNull()
    if(bitmap==null) {setImageResource(R.drawable.ic_globe);setColorFilter(sky);pad(3,3)}
    else {setImageBitmap(bitmap);clearColorFilter();pad(0)}
}
val Node.delay get()=when {ms in 1..65535->"$ms ms";else->"—"}
val Node.delayColor get()=when {differentNetwork->muted;lastCode<0->danger;ms !in 1..65535 -> muted;ms>120 -> amber;else -> mint}
fun tint(source: Source) = Color.HSVToColor(floatArrayOf(sourceHue(source.id),
    floatArrayOf(.49f,.61f,.36f,.54f)[((source.id-1)/12)%4],1f))
fun mix(a: Int,b: Int,f: Float) = Color.rgb(
    (Color.red(a)*(1-f)+Color.red(b)*f).roundToInt(),
    (Color.green(a)*(1-f)+Color.green(b)*f).roundToInt(),
    (Color.blue(a)*(1-f)+Color.blue(b)*f).roundToInt())

fun Context.rainSwitch() = Switch(this).apply {
    background=null;showText=false;thumbTintList=null;trackTintList=null
    switchMinWidth=d(62);minHeight=d(48);splitTrack=false
    thumbDrawable=pill(18,0xffffffff.toInt(),0x36000000,0xffeef4fa.toInt()).apply {setSize(d(29),d(25))}
    val on=pill(18,0xff35ca82.toInt(),0).apply {setSize(d(62),d(29))}
    val off=pill(18,0xff57687f.toInt(),0).apply {setSize(d(62),d(29))}
    trackDrawable=android.graphics.drawable.InsetDrawable(android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_checked),on)
        addState(intArrayOf(),off)
    },0,0,0,0)
}

// Only one lens. Dragging updates its refraction and the cells it magnifies,
// while a cancelled gesture always returns to the original selection.
class LensBar(ctx: RainActivity, names: List<String>, initial: Int,
              icons: IntArray? = null, private val pick: (Int)->Unit) : FrameLayout(ctx) {
    private val nav = icons != null
    private val cells = ctx.row()
    private val labels = ArrayList<TextView>()
    private val symbols = ArrayList<ImageView>()
    private var updateDot:GradientDrawable?=null
    private val lens = View(ctx)
    private val liquid=if(Build.VERSION.SDK_INT>=33) runCatching {LiquidLens(this)}.getOrNull() else null
    private val margin = ctx.d(if(nav) 5 else 4)
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var finger = -1
    private var startX = 0f
    private var startY = 0f
    private var dragging = false
    private var vertical = false
    private var selected = initial
    val selection get() = selected
    private var offset = 0f
    private var travel:ValueAnimator?=null
    private var amount=0f
    private val cellWidth get() = (width - margin * 2).toFloat() / labels.size
    init {
        background = ctx.glass(40,nav=nav)
        if(liquid==null) lens.background = ctx.pill(38,0x2cffffff,0x23ffffff)
        addView(lens, LayoutParams(1,MATCH).apply {setMargins(margin,margin,margin,margin)})
        addView(cells,LayoutParams(MATCH,MATCH).apply {setMargins(margin,0,margin,0)})
        names.forEachIndexed { i, name ->
            val cell = ctx.row(true).apply { gravity = Gravity.CENTER; pad(3) }
            if (icons != null) {
                val image = ctx.icon(icons[i]); symbols.add(image)
                cell.put(image,ctx.d(26),ctx.d(26))
            }
            val text = ctx.txt(name,if(nav) 11 else 14).apply { gravity = Gravity.CENTER }
            labels.add(text); cell.put(text,top=if(nav) 2 else 0)
            cell.contentDescription=name;cell.isFocusable=true
            cell.setOnClickListener { select(i); pick(i) }
            cells.put(cell,0,MATCH,1f)
        }
        select(initial,false)
    }
    // The badge lives on the settings icon, outside the tab measurement and hit test.
    internal fun showUpdateDot(visible:Boolean) {
        if(!nav || visible==(updateDot!=null))return
        val icon=symbols.last()
        updateDot?.let {icon.overlay.remove(it)}
        updateDot=if(!visible)null else GradientDrawable().apply {
            shape=GradientDrawable.OVAL
            setColor(0xffff514d.toInt())
            val right=icon.layoutParams.width
            val size=context.d(7)
            setBounds(right-size,0,right,size)
            icon.overlay.add(this)
        }
        if(Build.VERSION.SDK_INT>=30)cells.getChildAt(symbols.lastIndex).stateDescription=if(visible)"有更新" else null
    }
    override fun onMeasure(w: Int,h: Int) {
        lens.layoutParams.width = ((MeasureSpec.getSize(w)-2*margin)/labels.size).coerceAtLeast(1)
        super.onMeasure(w,h)
    }
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        travel?.cancel();position(selected*cellWidth,0f)
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(expand);travel?.cancel();position(selected*cellWidth,0f);super.onDetachedFromWindow()
    }
    private fun position(x:Float,swell:Float) {
        amount=swell;lens.translationX=x
        if(cellWidth<=0f || height<=0) return
        val widthFactor=1f+.075f*swell;val heightFactor=1f+.14f*swell
        if(Build.VERSION.SDK_INT>=33 && liquid!=null) {
            liquid.place(margin+x+cellWidth*.5f,cellWidth*widthFactor,(height-2*margin)*heightFactor,swell)
            return
        }
        lens.scaleX=widthFactor;lens.scaleY=heightFactor
        for(i in labels.indices) {
            val strength=(1f-abs(x/cellWidth-i)).coerceIn(0f,1f)
            val zoom=1f+(.045f+.065f*swell)*strength
            val cell=cells.getChildAt(i)
            cell.scaleX=zoom;cell.scaleY=zoom
        }
    }
    fun select(index: Int, animate: Boolean = true) {
        selected = index
        labels.forEachIndexed { i,v ->
            val color = if (index == i && nav) 0xff73caff.toInt() else if(index==i) Color.WHITE else 0xffe2e9f3.toInt()
            v.setTextColor(color); symbols.getOrNull(i)?.setColorFilter(color)
            cells.getChildAt(i).isSelected = index == i
        }
        travel?.cancel()
        val from=lens.translationX;val target=index*cellWidth
        if(!animate || width==0) {position(target,0f);return}
        val start=amount
        travel=ValueAnimator.ofFloat(0f,1f).apply {
            duration=375;interpolator=LinearInterpolator()
            addUpdateListener {
                val t=it.animatedFraction
                val progress=lensTravel(t)
                val bulge=if(abs(target-from)<cellWidth*.15f) start*(1f-progress).coerceAtLeast(0f)
                    else maxOf(start*(1f-t),4f*t*(1f-t))
                position(from+(target-from)*progress,bulge)
            }
            start()
        }
    }
    private val expand=Runnable {
        if(dragging || vertical) return@Runnable
        travel?.cancel()
        val from=lens.translationX
        val to=if(abs(startX-margin-from-cellWidth*.5f)<cellWidth*.5f) from
            else (startX-margin-cellWidth*.5f).coerceIn(0f,(labels.size-1)*cellWidth)
        travel=ValueAnimator.ofFloat(amount,1f).apply {
            duration=150
            addUpdateListener {position(from+(to-from)*it.animatedFraction,it.animatedValue as Float)}
            start()
        }
    }
    override fun dispatchTouchEvent(e:MotionEvent):Boolean {
        when(e.actionMasked) {
            MotionEvent.ACTION_DOWN -> postDelayed(expand,75)
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL,MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(expand)
                if(!dragging && amount>0f) select(selected)
            }
        }
        return super.dispatchTouchEvent(e)
    }
    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when(e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX=e.x; startY=e.y; finger=e.getPointerId(0); dragging=false; vertical=false
                val delta = e.x-margin-lens.translationX-cellWidth*.5f
                offset = if(abs(delta)<=cellWidth*.5f) delta else 0f
            }
            MotionEvent.ACTION_MOVE -> if (!vertical) {
                val dx = abs(e.x-startX); val dy=abs(e.y-startY)
                if (dy>slop && dy>dx) {vertical=true;removeCallbacks(expand)}
                else if (dx>slop) {
                    dragging=true; parent.requestDisallowInterceptTouchEvent(true)
                    removeCallbacks(expand);travel?.cancel()
                    follow(e.x); return true
                }
            }
        }
        return false
    }
    private fun follow(x: Float) {
        position((x-margin-cellWidth*.5f-offset).coerceIn(0f,(labels.size-1)*cellWidth),1f)
    }
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!dragging) return false
        val i = e.findPointerIndex(finger)
        when {
            i<0 || e.actionMasked==MotionEvent.ACTION_CANCEL || e.actionMasked==MotionEvent.ACTION_POINTER_DOWN -> {
                dragging=false; select(selected)
            }
            e.actionMasked==MotionEvent.ACTION_MOVE -> follow(e.getX(i))
            e.actionMasked==MotionEvent.ACTION_UP -> {
                dragging=false
                val target = ((e.getX(i)-margin-offset)/cellWidth).toInt().coerceIn(labels.indices)
                val changed = selected != target
                select(target); if (changed) pick(target)
            }
        }
        return true
    }
}
