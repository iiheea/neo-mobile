package local.rain.nativeapp

import android.content.Context
import android.view.ViewGroup
import android.widget.TextView

internal data class HomeDimensions(
    val diameter:Int, val chartExtra:Int, val cardExtra:Int, val gap:Int,
    val beforeChart:Int, val beforeOrb:Int
)

// All sizes are absolute pixels. Round the shared pool down so conversion
// between dp and pixels cannot leave a one-pixel scroll range.
internal fun homeDimensions(height:Int,width:Int,fixed:Int,graphMin:Int,hasNode:Boolean,dp:(Int)->Int):HomeDimensions {
    val gaps=if(hasNode)3 else 1
    val cards=if(hasNode)2 else 1
    val small=minOf(width,dp(48))
    val large=minOf(width,dp(192))
    val minGap=dp(4)
    val extra=(height-fixed-graphMin-small-gaps*minGap).coerceAtLeast(0)
    val range=large-small+dp(48)+cards*dp(17)+gaps*dp(10)+dp(10)
    val fraction=(extra.toFloat()/range.coerceAtLeast(1)).coerceIn(0f,1f)
    val orb=small+((large-small)*fraction).toInt()
    val chart=(dp(48)*fraction).toInt()
    val card=(dp(17)*fraction).toInt()
    val gap=minGap+(dp(10)*fraction).toInt()
    val above=(dp(10)*fraction).toInt()
    val spare=(height-fixed-graphMin-orb-chart-card*cards-gap*gaps-above).coerceAtLeast(0)
    val top=spare/3
    val between=(spare-top)/(gaps+1)
    return HomeDimensions(orb,chart,card,gap+between,above+between,top)
}

// Let the measured text decide when the reading must move to a second line.
// Status changes can be wider than the idle text on the very same screen.
internal class ReadingRow(ctx:Context,private val label:TextView,private val reading:TextView):ViewGroup(ctx) {
    private var stacked=false
    private val horizontal=ctx.d(6)
    private val vertical=ctx.d(2)
    init {
        addView(label.wrapLines())
        addView(reading.wrapLines())
    }
    override fun onMeasure(w:Int,h:Int) {
        val width=MeasureSpec.getSize(w)
        val cap=MeasureSpec.makeMeasureSpec(width,MeasureSpec.AT_MOST)
        val free=MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED)
        label.measure(cap,free)
        if(reading.visibility==GONE) {
            stacked=false
            setMeasuredDimension(width,resolveSize(label.measuredHeight,h))
            return
        }
        reading.measure(cap,free)
        stacked=label.measuredWidth+reading.measuredWidth+horizontal>width
        val height=if(stacked)label.measuredHeight+vertical+reading.measuredHeight
            else maxOf(label.measuredHeight,reading.measuredHeight)
        setMeasuredDimension(width,resolveSize(height,h))
    }
    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int) {
        val y=if(stacked)0 else (height-label.measuredHeight)/2
        label.layout(0,y,label.measuredWidth,y+label.measuredHeight)
        if(reading.visibility==GONE)return
        val x=if(stacked)0 else width-reading.measuredWidth
        val v=if(stacked)label.bottom+vertical else (height-reading.measuredHeight)/2
        reading.layout(x,v,x+reading.measuredWidth,v+reading.measuredHeight)
    }
}

// Respect the device's text size while it fits. Only on an overflowing
// dashboard, reduce enlarged labels in steps, never below the design size.
// Text in lists, controls and sheets retains its system size. Do not rerun
// the search for each new traffic sample or timer tick.
internal class HomeText(ctx:Context) {
    private val density=ctx.resources.displayMetrics.density
    private val settings=floatArrayOf(Float.MAX_VALUE,1.65f,1.45f,1.3f,1.15f,1f)
    private val labels=ArrayList<Label>()
    private var lastWidth=-1
    private var lastHeight=-1
    private var step=0
    private class Label(val text:TextView,val unit:Float,val original:Float)
    fun <T:TextView> track(text:T,sp:Int):T {
        labels.add(Label(text,sp*density,text.textSize))
        return text
    }
    fun window(width:Int,height:Int) {
        if(lastWidth==width && lastHeight==height)return
        lastWidth=width
        lastHeight=height
        if(step>0)applyStep(0)
    }
    private fun applyStep(i:Int):Boolean {
        step=i
        var changed=false
        for(label in labels) {
            val size=minOf(label.original,label.unit*settings[i])
            if(kotlin.math.abs(label.text.textSize-size)>.01f) {
                label.text.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,size)
                changed=true
            }
        }
        return changed
    }
    fun tighten():Boolean {
        while(step<settings.lastIndex)if(applyStep(step+1))return true
        return false
    }
}
