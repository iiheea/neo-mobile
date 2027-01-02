package local.rain.nativeapp

import org.json.JSONArray

// The ordinal is presentation data only. Keep the provider's label, flag,
// outbound index and node ID intact, even on the first run after an upgrade.
internal class NodeLabels(sources:List<Source>, saved:String?) {
    private val numbers=HashMap<Int,Int>()

    init {
        if(!saved.isNullOrBlank()) runCatching {
            val rows=JSONArray(saved)
            for(i in 0 until rows.length()-1 step 2) {
                val id=rows.getInt(i)
                val number=rows.getInt(i+1)
                if(id<0 && number>0)numbers[id]=number
            }
        }.onFailure {numbers.clear()}
        sync(sources)
    }

    fun pack():String {
        val rows=JSONArray()
        numbers.forEach {(id,number)->rows.put(id).put(number)}
        return rows.toString()
    }

    // A disabled feed is still visible in preview. A previous revision may
    // come back. Reserve both before assigning the smallest free numbers.
    fun sync(sources:List<Source>) {
        val seen=HashSet<Int>()
        val used=HashMap<String,MutableSet<Int>>()
        val pending=ArrayList<Pair<Int,String>>()
        fun visit(feed:Feed?) {
            for(server in feed?.servers.orEmpty()) {
                if(!seen.add(server.id))continue
                val flag=server.displayFlag
                val taken=used.getOrPut(flag){HashSet()}
                val number=numbers[server.id]
                if(number==null || !taken.add(number))pending.add(server.id to flag)
            }
        }
        sources.forEach {visit(it.feed)}
        sources.forEach {visit(it.previous?.feed)}
        numbers.keys.retainAll(seen)
        val next=HashMap<String,Int>()
        for((id,flag) in pending) {
            val taken=used.getValue(flag)
            var n=next[flag]?:1
            while(!taken.add(n))n++
            next[flag]=n+1
            numbers[id]=n
        }
    }

    fun nodes(source:Source)=source.feed?.servers.orEmpty().map {server->
        val flag=server.displayFlag
        val name=Regions.displayLabel(flag,numbers.getValue(server.id))
        Node(server.id,source,server.flag,name,server.protocol,sourceLabel=server.label,displayFlag=flag)
    }
}
