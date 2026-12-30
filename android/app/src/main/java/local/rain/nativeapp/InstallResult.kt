package local.rain.nativeapp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.lang.ref.WeakReference

// The online distribution is the only variant declaring this receiver. Neither
// a public URI nor a shared-storage file ever contains a downloaded package.
class InstallResult : BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val id=intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-1)
        if(id<0 || intent.action!=action(context,id))return
        val state=intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE)
        val owner=listener?.get()
        if(owner==null || !owner.receiveInstall(id,state,intent)) {
            if(state==PackageInstaller.STATUS_PENDING_USER_ACTION)
                runCatching{context.packageManager.packageInstaller.abandonSession(id)}
        }
    }
    companion object {
        internal fun action(c:Context,id:Int)=c.packageName+".UPDATE."+id
        internal var listener:WeakReference<UpdateCheck>?=null
    }
}

internal interface Installer {
    fun stage(file:File,release:AppRelease,alive:()->Boolean):Int
    fun submit(id:Int)
    fun abandon(id:Int)
}

internal class SystemInstaller(private val context:Context) : Installer {
    private val service get()=context.packageManager.packageInstaller

    override fun stage(file:File,release:AppRelease,alive:()->Boolean):Int {
        check(release.id==context.packageName && release.code>BuildConfig.VERSION_CODE && alive())
        val params=PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply{
            setAppPackageName(context.packageName)
            setSize(release.size)
            if(Build.VERSION.SDK_INT>=31)setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id=service.createSession(params)
        try {
            service.openSession(id).use{session->
                val expected=release.size to release.sha
                session.openWrite("base.apk",0,release.size).use{out->
                    file.inputStream().use{check(streamPackage(it,out,release.size,alive)==expected)}
                    session.fsync(out)
                }
                session.openRead("base.apk").use{check(streamPackage(it,null,release.size,alive)==expected)}
                check(alive())
            }
            return id
        }catch(t:Throwable){
            abandon(id)
            throw t
        }
    }
    override fun submit(id:Int) {
        // Android supplies status and its confirmation Intent on each delivery.
        // This mutable PendingIntent exclusively addresses our private receiver.
        val intent=Intent(context,InstallResult::class.java).setAction(InstallResult.action(context,id))
        val flags=PendingIntent.FLAG_CANCEL_CURRENT or (if(Build.VERSION.SDK_INT>=31)PendingIntent.FLAG_MUTABLE else 0)
        val result=PendingIntent.getBroadcast(context,id,intent,flags)
        service.openSession(id).use{it.commit(result.intentSender)}
    }
    override fun abandon(id:Int) {
        runCatching{service.abandonSession(id)}
    }
}
