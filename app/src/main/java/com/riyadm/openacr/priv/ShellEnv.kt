package com.riyadm.openacr.priv

import android.annotation.SuppressLint
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Gives a bare process that was started from a shell the identity of the system's own shell package.
 * The audio system checks that the caller's package belongs to its user id.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi")
object ShellEnv {
    const val SHELL = "com.android.shell"
    lateinit var context: Context
        private set

    private open class ShellContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName() = SHELL
        override fun getOpPackageName() = SHELL
        override fun getApplicationContext(): Context = this
        override fun createPackageContext(packageName: String?, flags: Int): Context = this
        @RequiresApi(31)
        override fun getAttributionSource(): AttributionSource = AttributionSource.Builder(Process.myUid()).setPackageName(SHELL).build()
    }

    @Synchronized
    fun init(): Context {
        if (::context.isInitialized) return context
        val cls = Class.forName("android.app.ActivityThread")
        val thread = cls.getMethod("currentActivityThread").invoke(null) ?: cls.getMethod("systemMain").invoke(null)!!
        val ctx = ShellContext(cls.getMethod("getSystemContext").invoke(thread) as Context)
        // Parts of the audio framework ask the process, not the context, who it is.
        runCatching {
            val app = Application()
            ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }.set(app, ctx)
            cls.getDeclaredField("mInitialApplication").apply { isAccessible = true }.set(thread, app)
            val data = Class.forName("android.app.ActivityThread\$AppBindData")
            val bind = data.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            val info = ApplicationInfo().apply { packageName = SHELL; processName = SHELL }
            data.getDeclaredField("appInfo").apply { isAccessible = true }.set(bind, info)
            cls.getDeclaredField("mBoundApplication").apply { isAccessible = true }.set(thread, bind)
        }.onFailure { Log.w(TAG, "identity", it) }
        context = ctx
        return ctx
    }

    private val activityManager by lazy { Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!! }

    /** Starts a service of the app in the foreground state, also while the app is asleep. */
    fun startForegroundService(intent: Intent, user: Int): Boolean = call("startService", intent, user) { it == Boolean::class.javaPrimitiveType }

    fun sendBroadcast(intent: Intent, user: Int): Boolean =
        call(if (Build.VERSION.SDK_INT >= 30) "broadcastIntentWithFeature" else "broadcastIntent", intent, user) { false } ||
            runCatching { context.sendBroadcast(intent) }.isSuccess

    /** These methods gained parameters over the years, so arguments are filled in by type. */
    private fun call(name: String, intent: Intent, user: Int, flag: (Class<*>) -> Boolean): Boolean = runCatching {
        val m = activityManager.javaClass.methods.filter { it.name == name }.maxBy { it.parameterCount }
        val types = m.parameterTypes
        var strings = 0
        val args = Array<Any?>(types.size) { i ->
            when {
                types[i] == Intent::class.java -> intent
                types[i] == Boolean::class.javaPrimitiveType -> flag(types[i])
                types[i] == Int::class.javaPrimitiveType -> if (i == types.lastIndex) user else -1
                // startService(caller, intent, type, foreground, callingPackage, callingFeature, user)
                types[i] == String::class.java -> if (name == "startService" && ++strings == 2) SHELL else null
                else -> null
            }
        }
        m.invoke(activityManager, *args)
        true
    }.onFailure { Log.w(TAG, name, it.cause ?: it) }.getOrDefault(false)

    const val TAG = "OpenACR.daemon"
}
