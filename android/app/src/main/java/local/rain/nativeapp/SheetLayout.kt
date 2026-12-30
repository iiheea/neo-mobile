package local.rain.nativeapp

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.widget.Adapter
import android.widget.LinearLayout
import android.widget.ListView

/** Reserve the handle, title and any pinned action before measuring the body. */
internal class SheetColumn(ctx:Context):LinearLayout(ctx) {
    lateinit var body:View
    init {
        orientation=VERTICAL
        gravity=Gravity.CENTER_HORIZONTAL
    }
    override fun onMeasure(w:Int,h:Int) {
        if(MeasureSpec.getMode(h)!=MeasureSpec.UNSPECIFIED) {
            var room=MeasureSpec.getSize(h)-paddingTop-paddingBottom
            val inner=(MeasureSpec.getSize(w)-paddingLeft-paddingRight).coerceAtLeast(0)
            for(i in 0 until childCount) {
                val child=getChildAt(i)
                if(child.visibility==GONE)continue
                val lp=child.layoutParams as LayoutParams
                room-=lp.topMargin+lp.bottomMargin
                if(child===body)continue
                measureChildWithMargins(child,w,0,h,0)
                room-=child.measuredHeight
            }
            body.measure(MeasureSpec.makeMeasureSpec(inner,MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(room.coerceAtLeast(0),MeasureSpec.AT_MOST))
            body.layoutParams.height=body.measuredHeight
        }else body.layoutParams.height=WRAP
        super.onMeasure(w,h)
    }
}

// Give short lists their natural height. For long lists stop at the last
// whole row that fits, using the actual font and the actual sheet width.
// Only rows in the first viewport are measured, even for a 3000-node feed.
internal class SheetList(ctx:Context):ListView(ctx) {
    init {
        divider=null
        dividerHeight=0
        selector=ColorDrawable(Color.TRANSPARENT)
        itemsCanFocus=true
        isVerticalFadingEdgeEnabled=false
        isVerticalScrollBarEnabled=true
        scrollBarStyle=SCROLLBARS_INSIDE_OVERLAY
    }
    override fun onMeasure(w:Int,h:Int) {
        val rows=adapter
        if(MeasureSpec.getMode(h)!=MeasureSpec.AT_MOST || rows==null || rows.count==0) {
            super.onMeasure(w,h)
            return
        }
        val limit=MeasureSpec.getSize(h)
        val width=MeasureSpec.getSize(w)-paddingLeft-paddingRight
        val exact=MeasureSpec.makeMeasureSpec(width.coerceAtLeast(0),MeasureSpec.EXACTLY)
        val free=MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED)
        var height=paddingTop+paddingBottom
        var reuse:View?=null
        var type=Adapter.IGNORE_ITEM_VIEW_TYPE
        for(i in 0 until rows.count) {
            val kind=rows.getItemViewType(i)
            val row=rows.getView(i,if(kind>=0 && kind==type)reuse else null,this)
            row.measure(exact,free)
            val next=height+row.measuredHeight.coerceAtLeast(1)
            if(next>limit) {
                // An exceptionally tall header or first row must remain scrollable.
                if(i<=headerViewsCount)height=limit
                break
            }
            height=next
            reuse=row
            type=kind
            if(height==limit)break
        }
        super.onMeasure(w,MeasureSpec.makeMeasureSpec(height,MeasureSpec.EXACTLY))
    }
}
