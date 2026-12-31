package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class WorkerWatchTest{
    @Test fun stalledUpdateReportsNetworkTimeout() {
        lateinit var fire:Runnable
        val watch=WorkerWatch({task,_->fire=task},{},{})
        watch.arm(20000)
        fire.run()
        assertThrows(java.net.SocketTimeoutException::class.java){watch.requireReply("update")}
    }
    @Test fun lateTimerNeverClosesReusedWorker(){
        val queue=mutableListOf<Pair<Runnable,Long>>()
        val removed=mutableListOf<Runnable>()
        var stops=0
        val guard=WorkerWatch({r,m->queue.add(r to m)},{removed.add(it)},{stops++})
        repeat(3000){
            guard.arm(20000)
            assertEquals(20000L,queue.last().second)
            if(it>0)queue[it-1].first.run()
            guard.requireReply("probe")
        }
        guard.clear()
        queue.last().first.run()
        assertEquals(3000,removed.size)
        assertFalse(guard.expired)
        assertEquals(0,stops)
    }
    @Test fun timeoutIsNotANodeVerdictAndIsConsumedOnce(){
        for(op in listOf("start","probe","sites","inspect","eligibility")){
            lateinit var task:Runnable
            var stops=0
            val guard=WorkerWatch({r,_->task=r},{},{stops++})
            guard.arm(20000)
            task.run()
            guard.arm(1000)
            task.run()
            guard.clear()
            assertEquals(1,stops)
            val issue=assertThrows(ImportFailure::class.java){guard.requireReply(op)}
            assertTrue(issue.reason.contains("超时"))
            assertFalse(issue.reason.contains("节点"))
        }
    }
    @Test fun simultaneousReplyAndDeadlineAgree(){
        val workers=Executors.newFixedThreadPool(2)
        try{
            repeat(150){
                val calls=AtomicInteger()
                lateinit var timer:Runnable
                val guard=WorkerWatch({r,_->timer=r},{},{calls.incrementAndGet()})
                guard.arm(20000)
                val barrier=CountDownLatch(1)
                val left=workers.submit{barrier.await();guard.clear()}
                val right=workers.submit{barrier.await();timer.run()}
                barrier.countDown()
                left.get()
                right.get()
                timer.run()
                assertEquals(if(guard.expired)1 else 0,calls.get())
                assertEquals(guard.expired,runCatching{guard.requireReply("start")}.isFailure)
            }
        }finally{workers.shutdownNow()}
    }
}
