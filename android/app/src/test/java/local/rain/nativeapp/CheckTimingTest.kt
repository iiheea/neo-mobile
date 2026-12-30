package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test

class CheckTimingTest {
    private fun text(wire:String,direct:Boolean=false):String {
        val words=wire.split(' ')
        return describePreflight(words.drop(1),words[0].toInt(),direct)
    }
    @Test fun timingsBelongToSuccessfulProbeOnly(){
        val ordinary=text("115 1 115 0 442 0 161 166")
        assertTrue(ordinary.contains("主站 响应 115 ms · 备站 未启动"))
        assertTrue(ordinary.contains("主站 · 建连 161 ms · TLS 握手 166 ms · 等待响应 115 ms"))
        val delayed=text("230 2 -12 230 1500 800 260 210")
        assertTrue(delayed.contains("主站 未完成 (-12) · 备站 响应 230 ms"))
        assertTrue(delayed.contains("备站 · 晚 800 ms 发起，建连 260 ms"))
        val blocked=text("-16 0 -16 -3 12000 0 -1 -1")
        assertTrue(blocked.contains("代理网关异常 (-16)"))
        assertTrue(blocked.contains("超时 (-3)"))
        assertFalse(blocked.contains("握手"))
        assertFalse(blocked.contains("等待响应"))
        assertTrue(text("700 1 700 0 701 0 -1 -1",true).contains("主站 可达 700 ms"))
        assertTrue(text("1 1 1 0 0 0 0 0").isNotEmpty())
    }
    @Test fun oldRecordsAndInconsistentBreakdownsAreNotGuessed(){
        listOf("505","0","-12","100 1 100 0 300 0 90","100 1 100 0 300 0 90 2147483647",
           "100 2 100 0 300 0 90 30","-3 1 100 -3 400 0 -1 -1","5 1 5 0 400 0 80 -1",
           "200 1 200 0 150 0 100 120","100 2 0 100 200 80 -1 -1","100 1 100 0 1500 0 0 ?",
           "200 1 200 201 500 0 0 0","100 3 100 0 450 10 30 60").forEach{assertEquals(it,"",text(it))}
    }
}
