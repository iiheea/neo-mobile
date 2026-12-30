package local.rain.nativeapp

import android.annotation.TargetApi
import android.graphics.*
import android.os.Build
import android.view.View
import android.widget.FrameLayout

// The bottom navigation strip is reserved by every page. Only the
// wallpaper is behind it. Keep the live page (timer, rates, memory and
// page animations) out of the second render pass used for the lens.
internal class GlassStage(ctx:RainActivity):FrameLayout(ctx) {
    private val layers=if(Build.VERSION.SDK_INT>=33) runCatching {StageLayers(resources.displayMetrics.density)}.getOrNull() else null
    override fun drawChild(canvas:Canvas,child:View,drawingTime:Long):Boolean {
        if(child!==getChildAt(0) || Build.VERSION.SDK_INT<33 || layers==null || !canvas.isHardwareAccelerated)
            return super.drawChild(canvas,child,drawingTime)
        val scene=layers.scene
        scene.setPosition(0,0,width,height)
        val target=scene.beginRecording()
        val more=try {super.drawChild(target,child,drawingTime)} finally {scene.endRecording()}
        canvas.drawRenderNode(scene)
        return more
    }
    fun drawBehindBar(c:Canvas,x:Int,y:Int,w:Int,h:Int):Boolean {
        if(Build.VERSION.SDK_INT<33 || layers==null || !c.isHardwareAccelerated) return false
        return layers.refract(c,x,y,w,h)
    }
}

@TargetApi(33)
private class StageLayers(private val dp:Float) {
    val scene=RenderNode("Rain wallpaper")
    private val sample=RenderNode("Rain navigation backdrop")
    private val pad=(dp*12).toInt()
    private val shader=RuntimeShader("""
        uniform shader backdrop;
        uniform float2 size;
        uniform float pad;
        uniform float dp;
        half4 main(float2 p) {
            float2 q=p-pad-size*0.5;
            float r=size.y*0.5;
            q.x-=clamp(q.x,r-size.x*0.5,size.x*0.5-r);
            float distance=length(q);
            float d=(r-distance)/dp;
            if (d < -0.5) return half4(0.0);
            float2 n=q/max(0.01,distance);
            float roll=1.0-smoothstep(0.0,9.0,d);
            float3 base=backdrop.eval(p-n*dp*11.0*roll*roll).rgb;
            float3 glass=base*0.89+float3(0.046);
            float glint=dot(n,float2(-0.52,-0.855));
            float edge=1.0-smoothstep(0.15,1.08,d);
            float shine=glint*glint;
            glass*=1.0-0.16*roll;
            glass=mix(glass,float3(1.0),edge*(0.075+0.6*shine)+roll*shine*shine*0.08);
            float a=smoothstep(-0.5,0.5,d*dp);
            return half4(glass*a,a);
        }
    """)
    fun refract(c:Canvas,x:Int,y:Int,w:Int,h:Int):Boolean {
        if(!scene.hasDisplayList()) return false
        if(sample.setPosition(-pad,-pad,w+pad,h+pad)) {
            shader.setFloatUniform("size",w.toFloat(),h.toFloat())
            shader.setFloatUniform("pad",pad.toFloat());shader.setFloatUniform("dp",dp)
            val blur=RenderEffect.createBlurEffect(3.8f*dp,3.8f*dp,Shader.TileMode.CLAMP)
            val lens=RenderEffect.createRuntimeShaderEffect(shader,"backdrop")
            sample.setRenderEffect(RenderEffect.createChainEffect(lens,blur))
        }
        val rec=sample.beginRecording()
        try {rec.translate((pad-x).toFloat(),(pad-y).toFloat());rec.drawRenderNode(scene)}
        finally {sample.endRecording()}
        c.drawRenderNode(sample)
        return true
    }
}

// Apply the optics after drawing real labels and vector icons. Only the
// capsule's interior redirects samples. Outside it everything stays in place.
@TargetApi(33)
internal class LiquidLens(private val view:View) {
    private val shader=RuntimeShader("""
        uniform shader content;
        uniform float2 center;
        uniform float2 halfSize;
        uniform float amount;
        uniform float dp;
        half4 main(float2 p) {
            float2 q=p-center;
            float2 normal=q;
            float r=halfSize.y;
            float span=max(0.0,halfSize.x-r);
            normal.x-=clamp(normal.x,-span,span);
            float len=length(normal);
            float d=(r-len)/dp;
            half4 original=content.eval(p);
            if (d < -0.5) return original;
            float2 n=normal/max(0.01,len);
            float roll=1.0-smoothstep(0.0,7.5,d);
            // Bring displacement continuously back to zero at the rim. A
            // discontinuity here makes strokes split and echo at the edges.
            float2 uv=p-(1.0-roll)*(q*(0.034+0.124*amount)+n*dp*roll*(3.6+amount*1.25));
            half4 image=content.eval(uv);
            float light=dot(n,float2(-0.59,-0.805));
            float edge=1.0-smoothstep(0.15,1.08,d);
            float shine=(0.035+light*light*0.65)*edge;
            float film=mix(0.072,0.032,amount);
            film+=shine*(0.74+0.26*amount)+(0.097+0.052*amount)*roll*light*light;
            image.rgb*=1.0-0.21*roll*(1.0-edge);
            half4 glass=mix(image,half4(1.0),film);
            return mix(original,glass,smoothstep(-0.5,0.5,d*dp));
        }
    """)
    fun place(center:Float,width:Float,height:Float,swell:Float) {
        shader.setFloatUniform("center",center,view.height*.5f)
        shader.setFloatUniform("halfSize",width*.5f,height*.5f)
        shader.setFloatUniform("dp",view.resources.displayMetrics.density)
        shader.setFloatUniform("amount",swell)
        view.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader,"content"))
    }
}
