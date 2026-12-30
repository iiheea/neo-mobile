package local.rain.nativeapp

import android.annotation.TargetApi
import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewGroup

// All glass in one window samples the same landscape. Only the landscape is
// used, never a capture of the view hierarchy, text fields or system windows.
internal class GlassScene(private val host:RainActivity) {
    private val density=host.resources.displayMetrics.density
    private val optics=if(Build.VERSION.SDK_INT>=33) runCatching {Optics()}.getOrNull() else null
    private var frost:BitmapShader?=null
    private val matrix=Matrix()
    private val pos=IntArray(2)
    private var fw=1f
    private var fh=1f
    fun load(photo:Bitmap,blurred:Bitmap) {
        val clamp=Shader.TileMode.CLAMP
        frost=BitmapShader(blurred,clamp,clamp)
        fw=blurred.width.toFloat();fh=blurred.height.toFloat()
        if(Build.VERSION.SDK_INT>=33) optics?.load(photo,blurred)
    }

    fun surface(radius:Int,tint:Int=Color.TRANSPARENT,nav:Boolean=false,solid:Boolean=false):Drawable =
        Pane(radius*density,tint,nav,solid)

    // Sample at the laid-out position. A slide or a drag moves the whole glass
    // surface, including its texture. Only actual layout and scrolling change
    // the source coordinates. Dialogs have their own window origin.
    private fun locate(view:View,root:View) {
        var current=view
        var x=0
        var y=0
        while(true) {
            val parent=current.parent as? View ?: break
            x+=current.left-parent.scrollX
            y+=current.top-parent.scrollY
            current=parent
        }
        if(current!==root) {
            current.getLocationOnScreen(pos)
            x+=pos[0];y+=pos[1]
            root.getLocationOnScreen(pos)
            x-=pos[0];y-=pos[1]
        }
        pos[0]=x;pos[1]=y
    }

    // ListView repositions cached rows without redrawing their backgrounds.
    // Update the wallpaper coordinates only during a scroll or wallpaper change.
    fun reposition(view:View) {
        if(view.visibility!=View.VISIBLE) return
        (view.background as? Pane)?.invalidateSelf()
        if(view is ViewGroup) for(i in 0 until view.childCount) reposition(view.getChildAt(i))
    }

    private inner class Pane(val radius:Float,val tint:Int,val nav:Boolean,val solid:Boolean):Drawable() {
        private val paint=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val box=RectF()
        private val rim=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.STROKE;strokeWidth=density*.9f}
        private var glaze:Shader?=null
        private var opacity=255
        override fun onBoundsChange(b:Rect) {
            box.set(b)
            if(b.isEmpty) return
            val w=box.width();val h=box.height()
            rim.shader=LinearGradient(0f,0f,w,h,intArrayOf(0x88ffffff.toInt(),0x34ffffff,0x0effffff,0x67ffffff),
                floatArrayOf(0f,.32f,.65f,1f),Shader.TileMode.CLAMP)
            // A bright wallpaper must not wash out the text on pre-33 devices.
            val strength=if(solid)0xc80c223f.toInt() else 0x9c0c223f.toInt()
            glaze=LinearGradient(0f,0f,0f,h,strength,if(solid)0xd0071b33.toInt() else 0xa4081c36.toInt(),Shader.TileMode.CLAMP)
        }
        override fun getOutline(outline:Outline) = outline.setRoundRect(bounds,radius)
        override fun draw(c:Canvas) {
            val view=callback as? View ?: return
            val root=host.window.decorView
            if(box.isEmpty || root.width<=0 || root.height<=0) return
            locate(view,root)
            if(nav && host.stage.drawBehindBar(c,pos[0],pos[1],bounds.width(),bounds.height())) return
            val r=minOf(radius,box.width()*.5f,box.height()*.5f)
            paint.alpha=opacity
            if(Build.VERSION.SDK_INT>=33 && optics!=null && c.isHardwareAccelerated) {
                paint.shader=optics.bind(pos,root,box,r,density,tint,solid)
                c.drawRoundRect(box,r,r,paint)
                return
            }
            // Android 8–12: aligned frost, tinted body and a directional bevel.
            matrix.setScale(root.width/fw,root.height/fh)
            matrix.postTranslate(-pos[0].toFloat(),-pos[1].toFloat())
            frost?.setLocalMatrix(matrix);paint.shader=frost
            c.drawRoundRect(box,r,r,paint)
            paint.shader=glaze;c.drawRoundRect(box,r,r,paint)
            if(tint!=Color.TRANSPARENT) {
                paint.shader=null;paint.color=tint;paint.alpha=opacity/5;c.drawRoundRect(box,r,r,paint)
                paint.color=Color.WHITE
            }
            val inset=rim.strokeWidth*.5f
            rim.alpha=opacity;box.inset(inset,inset);c.drawRoundRect(box,r-inset,r-inset,rim);box.inset(-inset,-inset)
        }
        override fun setAlpha(value:Int) {opacity=value;invalidateSelf()}
        override fun setColorFilter(filter:ColorFilter?) {paint.colorFilter=filter;invalidateSelf()}
        @Deprecated("Deprecated in Android") override fun getOpacity()=PixelFormat.TRANSLUCENT
    }
}

internal fun RainActivity.glass(radius:Int,tint:Int=Color.TRANSPARENT,nav:Boolean=false,solid:Boolean=false) =
    scene.surface(radius,tint,nav,solid)

// One AGSL program per activity. Rendered as a rounded rectangle on demand;
// changing the particles in their separate surface never repaints these panels.
@TargetApi(33)
private class Optics {
    private val shader=RuntimeShader("""
        uniform shader landscape;
        uniform shader frost;
        uniform float2 offset;
        uniform float2 displaySize;
        uniform float2 imageSize;
        uniform float2 frostSize;
        uniform float2 size;
        uniform float radius;
        uniform float dp;
        uniform float opaque;
        layout(color) uniform half4 tint;

        half4 main(float2 p) {
            float2 local = p - 0.5 * size;
            float2 q = abs(local) - (0.5 * size - radius);
            float2 corner = max(q, float2(0.0));
            float len = length(corner);
            float depth = max(0.0, radius - len - min(max(q.x, q.y), 0.0)) / dp;
            float2 norm = sign(local) * corner / max(0.01, len);
            float2 uv = p / size;
            float side = 1.0 - smoothstep(0.0, min(10.0, radius/dp), depth);
            float2 bend = norm * 18.0 * dp * side * side;
            float2 at = (p + offset - bend - local*0.049) / displaySize;
            float3 soft = frost.eval(at*frostSize).rgb;
            float3 sharp = landscape.eval(at*imageSize).rgb;
            float3 scene = mix(soft, sharp, 0.265 + 0.68*side - 0.24*opaque);
            float lum = max(scene.r, max(scene.g, scene.b));
            float3 color = scene*(1.04-0.77*lum) + float3(0.038+0.027*opaque);
            color += 0.021*(1.0-uv.y);
            color = mix(color, tint.rgb, tint.a*(0.18 - 0.15*uv.x));
            float light = dot(norm, float2(-0.55,-0.83));
            float shine = light*light;
            float edge = 1.0 - smoothstep(0.15,1.14,depth);
            float spec = edge*(0.058 + shine*(0.61 + 0.15*light));
            float band = 1.0-smoothstep(0.0,3.6,depth);
            color *= 1.0 - 0.24*(side-band);
            spec += band*shine*shine*0.12;
            color = mix(color,float3(1.0),spec);
            float a = mix(0.84,1.0,opaque);
            return half4(min(color,float3(1.0))*a,a);
        }
    """)
    fun load(main:Bitmap,blur:Bitmap) {
        fun input(name:String,image:Bitmap) {
            val texture=BitmapShader(image,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP)
            texture.setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
            shader.setInputShader(name,texture)
        }
        input("landscape",main);input("frost",blur)
        shader.setFloatUniform("imageSize",main.width.toFloat(),main.height.toFloat())
        shader.setFloatUniform("frostSize",blur.width.toFloat(),blur.height.toFloat())
    }
    fun bind(pos:IntArray,root:View,box:RectF,r:Float,dp:Float,tint:Int,solid:Boolean):Shader {
        shader.setFloatUniform("offset",pos[0].toFloat(),pos[1].toFloat())
        shader.setFloatUniform("displaySize",root.width.toFloat(),root.height.toFloat())
        shader.setFloatUniform("size",box.width(),box.height())
        shader.setFloatUniform("radius",r);shader.setFloatUniform("dp",dp)
        shader.setFloatUniform("opaque",if(solid) 1f else 0f)
        shader.setColorUniform("tint",tint)
        return shader
    }
}
