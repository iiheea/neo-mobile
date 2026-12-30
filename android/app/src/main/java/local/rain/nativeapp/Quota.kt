package local.rain.nativeapp

import java.util.Locale

private val byteUnits=arrayOf("B","KiB","MiB","GiB","TiB","PiB","EiB")
fun quotaPercent(used:Long,total:Long):String {
    val value=used.toDouble()/total*100
    return when {
        used==0L->"0%"
        value<.1->"<0.1%"
        used<total && value>=99.95->">99.9%"
        else->String.format(Locale.ROOT,"%.1f%%",value)
    }
}
fun bytes(value:Long):String {
    var n=value.toDouble();var i=0
    while(n>=1024 && i<byteUnits.lastIndex) {n/=1024;i++}
    val format=when {i==0 || n>=100->"%.0f";n>=10->"%.1f";else->"%.2f"}
    return String.format(Locale.ROOT,format,n)+" "+byteUnits[i]
}
