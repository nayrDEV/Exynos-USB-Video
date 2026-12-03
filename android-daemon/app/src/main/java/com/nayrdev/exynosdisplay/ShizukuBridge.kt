package com.nayrdev.exynosdisplay

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Manages Binder IPC lifecycle to PrivilegedDisplayService running under Shizuku (uid=2000).
 */
class ShizukuBridge(private val packageName: String) {
    companion object {
        private const val TAG = "ShizukuBridge"
        const val SHIZUKU_PERMISSION_REQ_CODE = 2001
    }

    @Volatile
    var service: IPrivilegedDisplayService? = null
        private set

    private var bound = false
    private var connectLatch: CountDownLatch? = null

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, PrivilegedDisplayService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("priv_display")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                service = IPrivilegedDisplayService.Stub.asInterface(binder)
                Log.i(TAG, "Connected to Shizuku PrivilegedDisplayService (uid=2000)")
            } else {
                service = null
                Log.e(TAG, "Received dead binder from Shizuku UserService")
            }
            connectLatch?.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Disconnected from Shizuku PrivilegedDisplayService")
            service = null
            bound = false
        }
    }

    fun isShizukuRunning(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasPermission(): Boolean {
        if (!isShizukuRunning()) return false
        return try {
            if (Shizuku.isPreV11()) false
            else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestPermission() {
        if (!isShizukuRunning()) return
        try {
            if (!Shizuku.isPreV11() && !hasPermission()) {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQ_CODE)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to request Shizuku permission", t)
        }
    }

    /**
     * Waits briefly for ShizukuProvider to deliver the Shizuku binder on cold start,
     * then synchronously binds the Shizuku UserService (call from a background thread).
     */
    fun bindBlocking(timeoutMs: Long = 5000L): IPrivilegedDisplayService? {
        service?.let { existing ->
            if (existing.asBinder().pingBinder()) {
                return existing
            }
        }

        if (!waitForBinder(3000L)) {
            Log.e(TAG, "Shizuku binder is not running — start Shizuku via Wireless Debugging / ADB first")
            return null
        }
        if (!hasPermission()) {
            Log.e(TAG, "Shizuku permission not granted yet — open app once to grant")
            return null
        }

        val latch = CountDownLatch(1)
        connectLatch = latch

        try {
            Shizuku.bindUserService(userServiceArgs, connection)
            bound = true
        } catch (t: Throwable) {
            Log.e(TAG, "Shizuku.bindUserService failed", t)
            bound = false
            return null
        }

        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return service
    }

    private fun waitForBinder(waitMs: Long): Boolean {
        if (isShizukuRunning()) return true
        val latch = CountDownLatch(1)
        val listener = Shizuku.OnBinderReceivedListener {
            latch.countDown()
        }
        return try {
            Shizuku.addBinderReceivedListenerSticky(listener)
            latch.await(waitMs, TimeUnit.MILLISECONDS)
            isShizukuRunning()
        } catch (_: Throwable) {
            isShizukuRunning()
        } finally {
            try {
                Shizuku.removeBinderReceivedListener(listener)
            } catch (_: Throwable) {
            }
        }
    }

    fun unbind() {
        try {
            service?.stopMirroring()
        } catch (_: Throwable) {
        }
        if (bound) {
            try {
                Shizuku.unbindUserService(userServiceArgs, connection, true)
            } catch (t: Throwable) {
                Log.w(TAG, "unbindUserService warning: ${t.message}")
            }
        }
        service = null
        bound = false
    }
}
