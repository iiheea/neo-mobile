package local.rain.nativeapp

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.os.Handler
import android.os.HandlerThread
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import kotlin.math.*

// The refracted background and rim stay static as the particles turn.
class Globe(ctx: Context, private val texture:Bitmap): View(ctx) {
    private val photo = BitmapShader(texture, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var rim: Shader? = null
    private var shading: Shader? = null
    private var halo: Shader? = null
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        val c = w*.5f; val r = w*.412f
        photo.setLocalMatrix(Matrix().apply {
            setScale((r*2+4)/texture.width,(r*2+4)/texture.height)
            postTranslate(c-r-2,c-r-2)
        })
        rim = LinearGradient(0f,0f,w.toFloat(),h.toFloat(),intArrayOf(0xf0ffffff.toInt(),0x55c7e9ff,0xdda9ebff.toInt()),null,Shader.TileMode.CLAMP)
        shading = RadialGradient(c*.81f,c*.48f,r*1.64f,intArrayOf(0x65d7faff,0x454dacf4,0x660b52b2,0x9676dfff.toInt()),null,Shader.TileMode.CLAMP)
        halo = RadialGradient(c,c,c,intArrayOf(0x004fbaff,0x5852baff,0x004fbaff),floatArrayOf(0f,.8f,1f),Shader.TileMode.CLAMP)
    }
    override fun onDraw(canvas: Canvas) {
        val c = width*.5f; val r=width*.412f
        paint.style=Paint.Style.FILL; paint.alpha=255; paint.shader=halo
        canvas.drawCircle(c,c,c,paint)
        paint.shader=photo
        canvas.drawCircle(c,c,r,paint)
        paint.shader=shading; canvas.drawCircle(c,c,r,paint)
        paint.shader=rim; paint.style=Paint.Style.STROKE; paint.strokeWidth=resources.displayMetrics.density*1.3f
        canvas.drawCircle(c,c,r,paint)
    }
}

private fun particleBitmap()=Bitmap.createBitmap(ParticleField.SIZE,ParticleField.SIZE,Bitmap.Config.ARGB_8888)
private fun Bitmap.render(field:ParticleField,angle:Float)=setPixels(field.frame(angle),0,width,0,0,width,height)

// A home page has one drawing thread, even when both surfaces are visible.
class MotionClock {
    private var worker:HandlerThread?=null
    private var users=0
    fun attach(): Handler {
        if(users++==0) worker=HandlerThread("RainMotion").apply{start()}
        return Handler(worker!!.looper)
    }
    fun detach() {
        if(--users==0) {worker?.quit();worker=null}
    }
}

abstract class MotionSurface(ctx:Context,private val clock:MotionClock,w:Int,h:Int):SurfaceView(ctx),SurfaceHolder.Callback {
    private val guard=Any()
    private var queue:Handler?=null
    private var moving=false
    private var ready=false
    private var inBounds=true
    private var pageVisible=true
    init {
        setZOrderOnTop(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        holder.setFixedSize(w,h)
        holder.addCallback(this)
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    fun play(run:Boolean) = synchronized(guard) {
        if(moving!=run) {
            moving=run
            queue?.removeCallbacks(drawFrame)
            if(run) queue?.post(drawFrame)
        }
    }
    fun pageOpacity(value:Float) {
        if(android.os.Build.VERSION.SDK_INT>=34) alpha=value
        else {pageVisible=value>=.55f;syncVisibility()}
    }
    // An on-top SurfaceView does not always inherit an ancestor's clip.
    // Never paint particles over the page header or the navigation controls.
    fun inViewport(inside:Boolean) {
        if(inBounds==inside)return
        inBounds=inside
        syncVisibility()
    }
    private fun syncVisibility() {
        visibility=if(pageVisible && inBounds) VISIBLE else INVISIBLE
    }
    protected abstract fun drawAt(now:Long)
    protected inline fun present(draw:(Canvas)->Unit) {
        val canvas=holder.lockCanvas() ?: return
        try {draw(canvas)} finally {holder.unlockCanvasAndPost(canvas)}
    }
    private val drawFrame=object:Runnable {
        override fun run() {
            synchronized(guard) {
                if(!moving || !ready || queue==null || !holder.surface.isValid) return
                drawAt(SystemClock.elapsedRealtime())
                queue?.postDelayed(this,FlowClock.nextDelay(SystemClock.elapsedRealtime()))
            }
        }
    }
    override fun surfaceCreated(h:SurfaceHolder) {
        synchronized(guard) {queue=clock.attach()}
    }
    override fun surfaceChanged(h:SurfaceHolder,format:Int,w:Int,height:Int) {
        synchronized(guard) {
            ready=true
            queue?.removeCallbacks(drawFrame)
            if(moving) queue?.post(drawFrame)
        }
    }
    override fun surfaceDestroyed(h:SurfaceHolder) {
        synchronized(guard) {
            ready=false;queue?.removeCallbacks(drawFrame);queue=null;clock.detach()
        }
    }
}

class ParticleLayer(ctx:RainActivity,clock:MotionClock):MotionSurface(ctx,clock,ParticleField.SIZE,ParticleField.SIZE) {
    private val particles=ParticleField()
    private val orbit=ctx.orbit
    private val pixels=particleBitmap()
    private val canvas=Canvas(pixels)
    @Volatile private var ring=ConnectionRing(ParticleField.SIZE,192)
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        if(w>0)ring=ConnectionRing(ParticleField.SIZE,(w/resources.displayMetrics.density).roundToInt().coerceAtLeast(1))
    }
    @Volatile private var pendingSince=-1L
    fun connecting(pending:Boolean) {
        if(!pending)pendingSince=-1L
        else if(pendingSince<0L)pendingSince=if(android.animation.ValueAnimator.areAnimatorsEnabled())
            SystemClock.elapsedRealtime() else 0L
    }
    private val copy=Paint().apply{xfermode=PorterDuffXfermode(PorterDuff.Mode.SRC)}
    override fun drawAt(now:Long) {
        pixels.render(particles,orbit.angle(now))
        val start=pendingSince
        if(start>=0L)ring.draw(canvas,if(start==0L)0L else (now-start).coerceAtLeast(0L))
        present {it.drawBitmap(pixels,0f,0f,copy)}
    }
}

class FlowStrip(ctx:Context,clock:MotionClock,private val origin:Long):MotionSurface(ctx,clock,FlowClock.WIDTH,66) {
    private val crisp=TraceLayer(false)
    private val soft=TraceLayer(true)
    private val upload=Curve(crisp.image,soft.image,amber,0)
    private val download=Curve(crisp.image,soft.image,sky,1)
    private val framePixels=Bitmap.createBitmap(FlowClock.WIDTH,66,Bitmap.Config.ARGB_8888)
    private val composite=Canvas(framePixels)
    private val copy=Paint().apply{xfermode=PorterDuffXfermode(PorterDuff.Mode.SRC)}
    private var sample=-1L
    private var revision=-1L
    override fun drawAt(now:Long) {
        val frame=FlowClock.frame(now-origin)
        val index=frame/FlowClock.STEP
        val changed=Tunnel.rates.revision
        if(index!=sample || changed!=revision) {
            sample=index;revision=changed
            crisp.image.eraseColor(Color.TRANSPARENT);soft.image.eraseColor(Color.TRANSPARENT)
            upload.sample(index);download.sample(index)
        }
        val offset=(frame%FlowClock.STEP).toFloat()
        // Blend only in cached memory. Do not read a display buffer to blend
        // glows, or hold a surface lock while performing the compositing.
        crisp.draw(composite,offset);soft.draw(composite,offset)
        present {it.drawBitmap(framePixels,0f,0f,copy)}
    }
}

// Scroll the texture only. Its mask stays fixed to the two card interiors,
// so no glow can cross the gutter or jump at a half-second sample boundary.
private class TraceLayer(private val blurred:Boolean) {
    val image=Bitmap.createBitmap(FlowClock.WIDTH+FlowClock.STEP,66,Bitmap.Config.ARGB_8888)
    private val tile=Shader.TileMode.CLAMP
    private val texture=BitmapShader(image,tile,tile)
    private val scroll=Matrix()
    private val paint=Paint().apply {
        val stops=IntArray(FlowClock.WIDTH){(FlowClock.opacity(it,blurred)*255).roundToInt() shl 24}
        val mask=BitmapShader(Bitmap.createBitmap(stops,stops.size,1,Bitmap.Config.ARGB_8888),tile,tile)
        shader=ComposeShader(texture,mask,PorterDuff.Mode.DST_IN)
        if(!blurred) xfermode=PorterDuffXfermode(PorterDuff.Mode.SRC)
    }
    fun draw(c:Canvas,offset:Float) {
        scroll.setTranslate(-offset,0f);texture.setLocalMatrix(scroll)
        if(!blurred) c.drawPaint(paint) else {
            for(i in 0..1) {
                val start=i*(FlowClock.WIDTH-FlowClock.BAND)
                val end=start+FlowClock.BAND
                c.drawRect(start.toFloat(),0f,(start+FlowClock.FEATHER).toFloat(),66f,paint)
                c.drawRect((end-FlowClock.FEATHER).toFloat(),0f,end.toFloat(),66f,paint)
            }
        }
    }
}

private class Curve(bitmap:Bitmap,haze:Bitmap,color:Int,private val series:Int) {
    private val values=FloatArray(28){.09f}
    private val width=FlowClock.BAND
    private val height=bitmap.height
    private val line=Path(); private val area=Path()
    private val stroke=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE; strokeWidth=2.85f;this.color=color }
    private val fill=Paint(Paint.ANTI_ALIAS_FLAG)
    private val blur=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.STROKE;strokeWidth=5.2f;this.color=color;maskFilter=BlurMaskFilter(2.8f,BlurMaskFilter.Blur.NORMAL)}
    private val step=FlowClock.STEP.toFloat()
    private val image=Canvas(bitmap)
    private val soft=Canvas(haze)
    init {
        val w=width+FlowClock.STEP;val h=height
        for(layer in listOf(image,soft)) {
            layer.translate((FlowClock.WIDTH-width)*series.toFloat(),0f)
            layer.clipRect(0,0,w,h)
        }
        val transparent = color and 0xffffff
        fill.shader=LinearGradient(0f,0f,0f,h.toFloat(),transparent or 0x65_000000,transparent,Shader.TileMode.CLAMP)
    }
    fun sample(index:Long) {
        Tunnel.rates.window(series,index,values,edgePadding=6)
        fun y(i:Int) = height * (1f-values[i])
        fun sample(i:Int) = (y(i-1)+4*y(i)+y(i+1))/6
        line.rewind(); line.moveTo(-step,sample(1))
        for(i in 1 until values.size-2) {
            val x=(i-2)*step
            line.cubicTo(x+step/3,(2*y(i)+y(i+1))/3,x+step*2/3,(y(i)+2*y(i+1))/3,x+step,sample(i+1))
        }
        area.set(line);area.lineTo(width+step*2,height.toFloat()); area.lineTo(-step,height.toFloat());area.close()
        image.drawPath(area,fill);soft.drawPath(line,blur);image.drawPath(line,stroke)
    }
}
