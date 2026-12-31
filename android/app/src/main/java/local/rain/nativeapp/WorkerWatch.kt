package local.rain.nativeapp

// A delayed message can already have been dequeued when a reply arrives.
// Bind each timer to just one wait, including when reusing a warm worker.
internal class WorkerWatch(
    private val schedule:(Runnable,Long)->Unit,
    private val remove:(Runnable)->Unit,
    private val stop:()->Unit
) {
    private var pending:Runnable?=null
    @Volatile var expired=false
        private set

    @Synchronized private fun claim(job:Runnable):Boolean {
        if(job!==pending)return false
        pending=null
        expired=true
        return true
    }
    @Synchronized fun clear(){
        pending?.let(remove)
        pending=null
    }
    @Synchronized fun arm(ms:Long){
        clear()
        if(expired)return
        val job=object:Runnable{
            override fun run(){if(claim(this))stop()}
        }
        pending=job
        schedule(job,ms)
    }
    fun requireReply(op:String) {
        if(!expired)return
        if(op=="update")throw java.net.SocketTimeoutException()
        throw ImportFailure(when(op){
            "start"->"连接启动超时，未能确认"
            "probe"->"测速等待超时，请重试"
            "sites"->"站点检测等待超时"
            else->"本机检查超时，请重试"
        })
    }
}
