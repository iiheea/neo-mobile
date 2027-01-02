package local.rain.nativeapp

import java.text.Normalizer
import java.util.Locale

/** Display metadata only: never resolve server addresses or call a geolocation service. */
internal object Regions {
    private val aliases="""
        hk|香港|中国香港|中國香港|Hong Kong|HongKong|HKG|港岛|九龙|九龍
        mo|澳门|澳門|中国澳门|中國澳門|Macao|Macau|MFM
        tw|台湾|臺灣|台灣|中国台湾|中國台灣|台北|臺北|高雄|台中|新北|TPE|Taipei
        cn|北京|上海|广州|深圳|杭州|武汉|成都|重庆|大陆|中国大陆|中國大陸|Shanghai|Guangzhou|Shenzhen
        jp|东京|東京|大阪|福冈|福岡|横滨|名古屋|京都|札幌|Osaka|Fukuoka|Nagoya|NRT|KIX|TYO|JPN
        kr|韩国|韓國|南韩|首尔|首爾|釜山|仁川|Busan|Incheon|ICN|KOR|Korea
        sg|新加坡|狮城|獅城|新国|SGP|SIN
        us|美国|美國|美西|美东|美東|美中|洛杉矶|洛杉磯|西雅图|西雅圖|纽约|紐約|芝加哥|达拉斯|圣何塞|聖荷西|圣克拉拉|旧金山|舊金山|硅谷|矽谷|华盛顿|迈阿密|波特兰|拉斯维加斯|洛城|USA|United States|Los Angeles|New York|Chicago|Dallas|San Jose|San Francisco|Seattle|Miami|Portland|Ashburn|Las Vegas|LAX|SJC|SEA|NYC|SFO|DFW|ORD
        gb|英国|英國|伦敦|倫敦|曼彻斯特|Manchester|UK|GBR|LHR
        ca|加拿大|多伦多|多倫多|温哥华|溫哥華|蒙特利尔|Toronto|Vancouver|Montreal|YVR|YYZ
        at|维也纳|維也納|Wien|VIE
        de|法兰克福|法蘭克福|柏林|慕尼黑|杜塞尔多夫|Frankfurt|Munich|Dusseldorf|FRA|DEU
        nl|阿姆斯特丹|鹿特丹|荷兰|荷蘭|Holland|Rotterdam|AMS
        fr|巴黎|马赛|Marseille|CDG
        au|悉尼|雪梨|墨尔本|墨爾本|布里斯班|珀斯|Sydney|Melbourne|Brisbane|Perth|SYD|MEL
        ru|俄国|俄罗斯|俄羅斯|莫斯科|圣彼得堡|海参崴|Vladivostok|Russia
        ch|苏黎世|蘇黎世|日内瓦|Zurich|Zürich|Geneva|ZRH
        pl|华沙|華沙|Warszawa|WAW
        fi|赫尔辛基|赫爾辛基|HEL
        se|斯德哥尔摩|斯德哥爾摩|STO
        es|马德里|巴塞罗那|Barcelona|MAD
        it|意大利|義大利|米兰|米蘭|罗马|Milan|MIL
        tr|土耳其|伊斯坦布尔|Istanbul|Turkey|IST
        ae|阿联酋|阿聯酋|迪拜|杜拜|Dubai|UAE|DXB
        in|孟买|孟買|新德里|班加罗尔|Mumbai|Bangalore|BOM
        my|马来西亚|馬來西亞|大马|吉隆坡|KUL
        th|曼谷|BKK
        vn|河内|胡志明|Ho Chi Minh|Hanoi
        id|印尼|雅加达|雅加達|Jakarta
        ph|菲律宾|菲律賓|马尼拉|馬尼拉|MNL
        nz|奥克兰|奧克蘭|Auckland
        br|圣保罗|聖保羅|Sao Paulo|São Paulo|GRU
        za|约翰内斯堡|开普敦|Johannesburg|Cape Town
        mx|墨西哥城
        ie|都柏林
        cz|布拉格
        hu|布达佩斯
        ua|基辅|基輔
    """.trimIndent()
    private val codes=regionData.lineSequence().filter {it.isNotEmpty()}.map {it.take(2)}.toSet()
    private val names=mutableMapOf<String,String>()
    private val country=mutableMapOf<String,String>()
    private val displayNames=mutableMapOf<String,String>()
    private fun normalize(text:String)=Normalizer.normalize(text,Normalizer.Form.NFKC).uppercase(Locale.ROOT)
    init {
        for(line in (regionData+aliases).lineSequence().filter {it.isNotBlank()}) {
            val parts=line.split('|');val code=parts.first()
            require(code in codes)
            country.putIfAbsent(code,parts.drop(1).joinToString(" "))
            parts.drop(1).firstOrNull {alias->alias.any {it in '\u3400'..'\u9fff'}}?.let {
                displayNames.putIfAbsent(code,it)
            }
            for(alias in parts.drop(1)) {
                val key=normalize(alias)
                names[key]=code
            }
        }
    }
    fun valid(code:String)=code in codes
    fun search(code:String)=country[code].orEmpty()
    fun displayLabel(flag:String,number:Int):String {
        val region=when(flag) {
            "hk"->"香港"
            "mo"->"澳门"
            "tw"->"台湾"
            "ae"->"阿联酋"
            else->displayNames[flag]?:"节点"
        }
        return "$region ${number.toString().padStart(2,'0')}"
    }
    // Keep the matching used by the subscription identity stable. Some older
    // feeds interpreted transfer units or transport tags as two-letter flags.
    private val noise=Regex("""(?i)(?<![a-z])(?:\d+(?:\.\d+)?\s*(?:[kmgt]i?b(?:ps)?|ms)|CN2|CF|WS|SS|AI|TV|IP|No\.?\s*(?=\d))(?![a-z])""")
    private val arrows=Regex("""(?:[⇒⟶➝➞➟➠➤▶›»>]|转至|轉至|直达|直達)""")
    private val dotted=Regex("""(?i)(?:[a-z\d-]+\.)+[a-z]{2,}(?:/[^ ]*)?""")
    fun displayFlag(label:String,stored:String):String {
        val original=stored.takeIf(::valid).orEmpty()
        // A leading flag may already have been stripped by the importer.
        val normalized=Normalizer.normalize(label,Normalizer.Form.NFKC)
        val clean=dotted.replace(noise.replace(normalized," ")," ")
        val text=arrows.replace(clean,"→")
        if(text==normalized && original.isNotEmpty())return original
        if(original.isNotEmpty() && match(label)!=original)return original
        return match(text)
    }
    private val pairs=Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")
    private fun emojiCode(emoji:String)=listOf(0,2).map { ('a'.code+emoji.codePointAt(it)-0x1f1e6).toChar() }.joinToString("")
    fun title(text:String):String {
        val prefix=pairs.find(text)?.takeIf {it.range.first==0 && valid(emojiCode(it.value))}?:return text
        return text.drop(prefix.value.length).trim().ifEmpty {text}
    }
    private val words=Regex("[A-Z]+")
    private val separators=Regex("[→➜➡]|->|=>|中转至?|中轉至?|落地[:：]?|出口[:：]?")
    private val ambiguous=setOf("NO","IN","IS","IT","TO","AS","BY","AT","BE","ME","AM","MY","DO","SO","IM","PM","AD","IO")
    private val serviceTags=setOf("SS","WS","AI","ID","TV")
    private fun Char?.latin()=this!=null && (this in 'A'..'Z' || this in 'À'..'Þ')
    private val indexed by lazy {names.keys.groupBy {it.first()}.mapValues {(_,keys)->keys.sortedByDescending {it.length}}}
    fun match(label:String):String {
        val text=Normalizer.normalize(label,Normalizer.Form.NFKC)
        for(part in separators.split(text).asReversed()) {
            pairs.findAll(part).map {emojiCode(it.value)}.lastOrNull(::valid)?.let {return it}
            val s=normalize(part)
            for(i in s.indices) {
                if(s[i].latin() && s.getOrNull(i-1).latin()) continue
                for(key in indexed[s[i]].orEmpty()) {
                    if(key.last().latin() && s.getOrNull(i+key.length).latin()) continue
                    if(s.startsWith(key,i)) return names.getValue(key)
                }
            }
            for(word in words.findAll(s)) {
                val code=word.value.lowercase(Locale.ROOT)
                if(!valid(code)) continue
                val numbered=s.getOrNull(word.range.last+1)?.isDigit()==true
                if(word.value in serviceTags && s.length>2 && !numbered) continue
                if(word.value in ambiguous && !numbered && part.getOrNull(word.range.first)?.isLowerCase()==true && s.length>2) continue
                if(code=="gb" && s.getOrNull(word.range.first-1)?.isDigit()==true) continue
                return code
            }
        }
        return ""
    }
}
