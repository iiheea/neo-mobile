package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger

class AndroidRootsTest {
    @Test fun legacySerialDoesNotInvalidateOtherSystemIssuers(){
        val positive=BigInteger.ONE.shiftLeft(158)
        val roots=listOf(0 to positive,Int.MAX_VALUE to positive.negate(),5 to BigInteger.TEN,-1 to BigInteger.ONE)
        assertEquals(listOf(positive,BigInteger.TEN),
            roots.filter{(c,n)->eligibleSystemIssuer(c,n)}.map{it.second})
    }
    @Test fun noImplicitTrustOrSignedOverflow(){
        for(n in listOf(BigInteger.ONE,BigInteger.ONE.shiftLeft(63),BigInteger.ONE.shiftLeft(256))){
            assertFalse(eligibleSystemIssuer(-1,n))
            assertFalse(eligibleSystemIssuer(Int.MAX_VALUE,n.negate()))
            assertTrue(eligibleSystemIssuer(0,n))
        }
    }
}
