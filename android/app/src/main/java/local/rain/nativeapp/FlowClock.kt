package local.rain.nativeapp

import kotlin.math.ln

// 22 visible sample intervals per card, two samples per second. Scheduling
// against elapsed time keeps both values and traces in sync after a pause.
object FlowClock {
    const val STEP = 12
    const val BAND = STEP * 22
    const val WIDTH = 2 * BAND + 20
    const val FEATHER=52
    private const val FPS = STEP * 2
    fun frame(ms:Long) = ms * FPS / 1000
    fun nextDelay(ms:Long) = ((frame(ms)+1)*1000 + FPS-1)/FPS - ms

    // Distance is in viewport pixels, independent of the scrolling sample buffer.
    fun opacity(x:Int,blurred:Boolean):Float {
        val edge=if(x<WIDTH/2) minOf(x,BAND-1-x) else minOf(x-(WIDTH-BAND),WIDTH-1-x)
        fun ramp(start:Float,end:Float):Float {
            val t=((edge-start)/(end-start)).coerceIn(0f,1f)
            return t*t*(3-2*t)
        }
        val focus=ramp(12f,FEATHER.toFloat())
        return if(blurred) ramp(4f,26f)*(1f-focus) else focus
    }
}

// One real rolling rate per half-second, scoped to this VPN process.
// Never extrapolate a missing sample or read system traffic counters.
class TunnelRates {
    private val times=LongArray(40){-1}
    private val heights=Array(2){FloatArray(40)}
    private val latest=FloatArray(2)
    @Volatile var origin=0L
        private set
    @Volatile var revision=0L
        private set
    @Synchronized fun reset(now:Long) {times.fill(-1);latest.fill(0f);origin=now;revision++}
    @Synchronized fun push(now:Long,up:Long,down:Long) {
        if(now<origin || origin==0L) return
        val step=(now-origin+250)/500
        val slot=(step%times.size).toInt();times[slot]=step
        for(series in 0..1) {
            val bytes=(if(series==0) up else down).coerceAtLeast(0L)
            latest[series]=bytes/1048576f
            heights[series][slot]=traceHeight((ln(1.0+bytes/64.0)/14.0).toFloat())
        }
        revision++
    }
    @Synchronized fun rate(series:Int)=latest[series]
    @Synchronized fun window(series:Int,end:Long,values:FloatArray,edgePadding:Int=0) {
        // Keep the current point inside the feathered edge. The rightmost
        // drawing control points clamp to it; they aren't stored samples.
        for(i in values.indices) {
            val t=end-(values.lastIndex-i-edgePadding).coerceAtLeast(0)
            val slot=(t.coerceAtLeast(0)%times.size).toInt()
            values[i]=if(t>=0 && times[slot]==t) heights[series][slot] else traceHeight(0f)
        }
    }
}

fun traceHeight(value:Float)=.09f+.83f*value.coerceIn(0f,1f)
