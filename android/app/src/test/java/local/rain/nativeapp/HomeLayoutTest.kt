package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class HomeLayoutTest {
    @Test fun fitEveryHeightAfterSystemBarsAcrossFractionalDensities() {
        for(density in listOf(1f,1.5f,2f,2.125f,2.625f,2.75f,3f,3.125f,3.5f,4f)) {
            fun px(dp:Int)=(density*dp).roundToInt()
            for(hasNode in listOf(true,false))for(height in 0..px(1024)){
                val count=if(hasNode)3 else 1
                val cards=if(hasNode)2 else 1
                val fixed=px(if(hasNode)246 else 92)
                val graph=px(60)
                val plan=homeDimensions(height,px(284),fixed,graph,hasNode,::px)
                val actual=fixed+graph+plan.diameter+plan.chartExtra+plan.cardExtra*cards+
                    plan.gap*count+plan.beforeChart+plan.beforeOrb
                val minimum=fixed+graph+px(48)+count*px(4)
                assertTrue(plan.diameter in px(48)..px(192))
                assertTrue(plan.gap>=px(4))
                if(height<minimum)assertEquals(minimum,actual)
                else assertTrue(height-actual in 0..count)
            }
        }
    }
}
