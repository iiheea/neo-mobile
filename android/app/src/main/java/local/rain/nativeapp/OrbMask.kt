package local.rain.nativeapp

import kotlin.math.*

// Integrate angular velocity over elapsed time, independently of frame rate.
// The UI changes the target; RainMotion samples the same orbit across views.
internal class OrbRotation(private var start:Long) {
    private companion object {
        const val TURN=2.0*PI
        const val IDLE=TURN/48_000.0
        const val CONNECTED=TURN/6_000.0
        const val RAMP_MS=360.0
    }
    private var origin=0.0
    private var from=IDLE
    private var target=IDLE

    private fun speed(t:Double)=from+(target-from)*(t/RAMP_MS).coerceAtMost(1.0)
    private fun position(t:Double):Double {
        val ramp=min(t,RAMP_MS)
        return (origin+ramp*(from+speed(ramp))*.5+(t-ramp)*target)%TURN
    }

    @Synchronized fun setPhase(phase:Catalog.Phase,now:Long) {
        val next=when(phase) {
            Catalog.Phase.OFF,Catalog.Phase.WAIT -> IDLE
            Catalog.Phase.CONNECTED -> CONNECTED
        }
        if(target==next) return
        val t=(now-start).coerceAtLeast(0).toDouble()
        origin=position(t)
        from=speed(t)
        target=next
        start=now
    }
    @Synchronized fun angle(now:Long)=position((now-start).coerceAtLeast(0).toDouble()).toFloat()
}

// The outside of the switch glyph is 0.30 globe radii from its centre.
// Fade across a wide annulus on both hemispheres, keeping every orbit intact.
internal fun orbOpacity(distance:Float):Float {
    val t=((distance-.285f)/.335f).coerceIn(0f,1f)
    return t*t*(3f-2f*t)
}

// Dots span at most four texels per axis. Rasterise their circular coverage
// directly, avoiding a gradient evaluation and an AA path per point in Skia.
internal class ParticleField {
    companion object {const val SIZE=224}
    private val points=FloatArray(280*3)
    private val output=IntArray(SIZE*SIZE)
    init {
        for(i in 0 until points.size/3) {
            val y=1f-2f*(i+.5f)/(points.size/3)
            val r=sqrt(1f-y*y)
            points[3*i]=r*cos(i*2.399963f);points[3*i+1]=y;points[3*i+2]=r*sin(i*2.399963f)
        }
    }
    fun frame(angle:Float):IntArray {
        val center=(SIZE-1)*.5f;val r=SIZE*.412f
        val co=cos(angle);val si=sin(angle)
        output.fill(0)
        for(i in points.indices step 3) {
            val x=points[i];val y=points[i+1];val z=points[i+2]
            val u=x*co+z*si;val depth=z*co-x*si
            val dx=.93f*(u*.95f+y*.312f);val dy=.93f*(y*.95f-u*.312f)
            val alpha=(118f+64f*depth)*orbOpacity(sqrt(dx*dx+dy*dy))
            if(alpha<.5f) continue
            val cx=center+r*dx;val cy=center+r*dy
            val reach=.5f+r*(.0105f+.004f*depth)
            for(py in cy.toInt()-1..cy.toInt()+2) {
                val yy=(py-cy)*(py-cy)
                for(px in cx.toInt()-1..cx.toInt()+2) {
                    val dd=yy+(px-cx)*(px-cx)
                    if(dd>=reach*reach) continue
                    val a=(alpha*minOf(1f,reach-sqrt(dd))).roundToInt()
                    val index=py*SIZE+px
                    val old=output[index] ushr 24
                    output[index]=((a+old*(255-a)/255) shl 24) or 0xffffff
                }
            }
        }
        return output
    }
}
