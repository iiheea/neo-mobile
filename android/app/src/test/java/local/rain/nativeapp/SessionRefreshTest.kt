package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test

class SessionRefreshTest {
    @Test fun credentialsAndDuplicateLabelsMatter() {
        val old=listOf(Server("A","VLESS","US",-1),Server("B","VLESS","US",-2),Server("A","VLESS","US",-3))
        val new=listOf(old[1],old[0],old[2])
        val before=listOf("first","second","third")
        val after=listOf("second","changed","third")
        assertEquals(setOf(-2,-3),retainedNodeIds(old,new){i,j->before[i]==after[j]})
        assertEquals(setOf(-2),retainedNodeIds(old,new.take(1)){_,_->true})
        assertTrue(retainedNodeIds(old,listOf(old.first().copy(protocol="VMess"))){_,_->true}.isEmpty())
    }
}
