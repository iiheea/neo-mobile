package local.rain.nativeapp

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class CommitGuardTest {
    @Test fun cancelAndSubmitHaveOneWinner() {
        val pool=Executors.newFixedThreadPool(2)
        try {
            repeat(1000) {
                val gate=CommitGuard()
                val barrier=CyclicBarrier(2)
                val send=pool.submit<Boolean>{barrier.await();gate.sendOnce()}
                val stop=pool.submit<Boolean>{barrier.await();gate.withdraw()}
                val accepted=send.get(3,TimeUnit.SECONDS)
                assertNotEquals(accepted,stop.get(3,TimeUnit.SECONDS))
                assertEquals(accepted,gate.submitted)
                assertFalse(gate.sendOnce())
                assertEquals(!accepted,gate.withdraw())
            }
        } finally {pool.shutdownNow()}
    }
    @Test fun queuedSupersededAndHandedOff() {
        repeat(30) {
            val old=CommitGuard()
            assertTrue(old.withdraw())
            assertTrue(old.withdraw())
            assertFalse(old.sendOnce())
            val fresh=CommitGuard()
            assertTrue(fresh.sendOnce())
            assertFalse(fresh.withdraw())
            assertFalse(fresh.sendOnce())
        }
    }
}
