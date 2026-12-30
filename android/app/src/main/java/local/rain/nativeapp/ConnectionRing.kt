package local.rain.nativeapp

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.SweepGradient

// The handshake indicator shares the particle surface. Rotating a separate
// View makes the entire full-resolution window acquire frames while waiting.
internal class ConnectionRing(private val size:Int,diameterDp:Int) {
    private val center=size*.5f
    private val radius=size*.443f
    private val stroke=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style=Paint.Style.STROKE
        strokeCap=Paint.Cap.ROUND
        strokeWidth=2.3f*size/diameterDp
        shader=SweepGradient(center,center,
            intArrayOf(0x007ad1ff,0x007ad1ff,0x777ad1ff,0xffbcfff0.toInt()),
            floatArrayOf(0f,.25f,.75f,1f))
    }

    fun draw(canvas:Canvas,elapsed:Long) {
        val saved=canvas.save()
        canvas.rotate((elapsed%1180L)*(360f/1180f),center,center)
        canvas.drawArc(center-radius,center-radius,center+radius,center+radius,90f,268f,false,stroke)
        canvas.restoreToCount(saved)
    }
}
