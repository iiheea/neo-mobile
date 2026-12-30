package local.rain.nativeapp

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout

// The header and body travel together. Wallpaper and bottom lens stay in place.
internal class PageLayer(a:RainActivity, body:View, private val home:Home?):FrameLayout(a) {
    init {addView(body,MATCH,MATCH)}
    var retiring=false
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        setLayerType(LAYER_TYPE_NONE,null)
        retiring=false;importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_AUTO
        descendantFocusability=FOCUS_BEFORE_DESCENDANTS
        place(0f,1f)
    }
    override fun dispatchTouchEvent(ev:MotionEvent)=!retiring && super.dispatchTouchEvent(ev)
    fun place(x:Float,opacity:Float) {
        translationX=x;alpha=opacity
        // SurfaceViews in front of the window do not inherit parent alpha.
        home?.surfaceOpacity(opacity)
    }
}

internal class PageHost(a:RainActivity):FrameLayout(a) {
    private var motion:ValueAnimator?=null
    private val cacheLayers=!a.getSystemService(ActivityManager::class.java).isLowRamDevice
    fun settle() {motion?.end()}

    fun show(next:PageLayer,direction:Int) {
        // A rapid second tap continues from the more visible page, without
        // snapping the intermediate screen to full opacity or queuing taps.
        motion?.cancel()
        val old=(0 until childCount).map {getChildAt(it) as PageLayer}.maxByOrNull {it.alpha}
        if(old==null || direction==0 || !isLaidOut || !ValueAnimator.areAnimatorsEnabled()) {
            removeAllViews();addView(next,MATCH,MATCH);return
        }
        for(i in childCount-1 downTo 0) if(getChildAt(i)!==old) removeViewAt(i)
        old.retiring=true;old.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        old.descendantFocusability=FOCUS_BLOCK_DESCENDANTS;old.clearFocus()
        val startX=old.translationX;val startAlpha=old.alpha
        val delta=minOf(context.d(64),width/5).coerceAtLeast(1)*direction.toFloat()
        next.place(delta,0f);addView(next,MATCH,MATCH)
        // Composite each glass layout once while it moves. Re-running the
        // panel shaders on both pages every frame stalls high-refresh screens.
        if(cacheLayers && isHardwareAccelerated) {
            old.setLayerType(LAYER_TYPE_HARDWARE,null)
            next.setLayerType(LAYER_TYPE_HARDWARE,null)
        }
        val animator=ValueAnimator.ofFloat(0f,1f)
        motion=animator
        animator.duration=320
        animator.interpolator=LinearInterpolator()
        animator.addUpdateListener {
            val t=it.animatedFraction
            val exit=pageFade(t/.46f)
            val enter=pageFade((t-.19f)/.61f)
            val travel=lensTravel(t)
            old.place(startX-delta*.48f*exit,startAlpha*(1f-exit))
            next.place(delta*(1f-travel),enter)
        }
        animator.addListener(object:AnimatorListenerAdapter(){
            override fun onAnimationCancel(animation:Animator) {motion=null}
            override fun onAnimationEnd(animation:Animator) {
                if(motion!==animation) return
                motion=null;removeView(old);next.place(0f,1f)
                next.setLayerType(LAYER_TYPE_NONE,null)
            }
        })
        animator.start()
    }
}

internal fun pageFade(value:Float):Float {
    val t=value.coerceIn(0f,1f)
    return t*t*(3f-2f*t)
}
