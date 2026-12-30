package local.rain.nativeapp

import java.net.URI

private const val REPO="https://github.com/iiheea/neo-mobile/releases"
private const val FEED="Rain-Android.rainapp"
internal const val GITHUB_FEED="$REPO/latest/download/$FEED"
private val versionTag=Regex("""v[0-9]+\.[0-9]+\.[0-9]+""")
private val assetName=Regex("""Rain-[0-9]+\.[0-9]+\.[0-9]+-arm64-v8a\.apk""")
private val assetPath=Regex("""/github-production-release-asset/1431926042/[a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12}""")

// Pin the APK to the signed version even if Latest changes between the
// user's check and their download. Other HTTPS feeds remain same-directory.
internal fun releaseAsset(feed:URI,release:AppRelease):URI {
    if(feed.toString()!=GITHUB_FEED)return feed.resolve(release.name)
    require(versionTag.matches("v"+release.version) && release.name=="Rain-"+release.version+"-arm64-v8a.apk")
    return URI("$REPO/download/v"+release.version+"/"+release.name)
}

// Only Latest -> this repo's versioned manifest -> this repo's asset CDN.
// No ambient redirects, arbitrary mirrors, cleartext, credentials or ports.
internal fun approvedReleaseRedirect(source:URI,location:String):URI {
    require(location.length in 1..8192 && location.none{it.isISOControl() || it=='\\'})
    val next=URI(location)
    require(next.scheme=="https" && next.rawUserInfo==null && next.port==-1 && next.rawFragment==null)
    if(source.toString()==GITHUB_FEED) {
        val tag=next.rawPath.orEmpty().substringBeforeLast('/').substringAfterLast('/')
        require(versionTag.matches(tag) && next.toString()=="$REPO/download/$tag/$FEED")
    } else {
        val path=source.rawPath.orEmpty()
        val tag=path.substringBeforeLast('/').substringAfterLast('/')
        val file=path.substringAfterLast('/')
        require(versionTag.matches(tag) && (file==FEED || (assetName.matches(file) &&
            file=="Rain-"+tag.drop(1)+"-arm64-v8a.apk")))
        require(source.toString()=="$REPO/download/$tag/$file")
        require(next.rawAuthority=="release-assets.githubusercontent.com" &&
            assetPath.matches(next.rawPath.orEmpty()) && !next.rawQuery.isNullOrBlank())
    }
    return next
}
