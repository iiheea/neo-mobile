package local.rain.nativeapp

import java.util.concurrent.atomic.AtomicInteger

// A candidate can be withdrawn right up to the point where the serial
// writer takes ownership. After that only the worker's reply decides.
internal class CommitGuard {
    private val state=AtomicInteger()
    fun sendOnce()=state.compareAndSet(0,1)
    fun withdraw()=state.compareAndSet(0,2) || state.get()==2
    val submitted get()=state.get()==1
}

internal fun resourceDescription(values:List<Long>):String {
    require(values.size==5 && values.all{it>=0})
    return "末次抽样（每分钟） · 未结束连接 ${values[0]} · 峰值 ${values[1]}\n"+
        "内核日志排队 ${values[2]} · 峰值 ${values[3]} · 旧线路待释放 ${values[4]}"
}
