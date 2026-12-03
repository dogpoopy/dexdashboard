package com.dexdashboard.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import com.dexdashboard.shell.IShellService
import com.dexdashboard.shell.ShellService
import rikka.shizuku.Shizuku
import rikka.shizuku.Shizuku.UserServiceArgs
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Keeps track of Shizuku for the whole app: whether it is installed and running,
 * the helper that runs commands, and the answer when the user allows or blocks us.
 */
object ShizukuShell {

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    private const val PERMISSION_REQUEST_CODE = 7001
    private const val SERVICE_TAG = "dexdashboard_shell"

    // Shizuku restarts its helper only when this number changes.
    private const val SERVICE_VERSION = 2

    private var appContext: Context? = null
    private var userServiceArgs: UserServiceArgs? = null
    private var listenersAdded = false
    private var bindStarted = false

    private val lock = Any()
    private var serviceBinder: IBinder? = null

    /** Who is waiting for the helper; they get null on success or the reason it failed. */
    private val waiters = mutableListOf<(Throwable?) -> Unit>()

    /**
     * A screen waiting for Shizuku's answer. The screen is held weakly: an answer that turns up
     * late must never keep a closed screen in memory.
     */
    private class PermissionRequest(owner: Any, val onResult: (Boolean) -> Unit) {
        val owner = WeakReference(owner)
    }

    private var permissionRequest: PermissionRequest? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) {
                synchronized(lock) { bindStarted = false }
                settleWaiters(IllegalStateException("Shizuku did not hand over the shell helper"))
                return
            }
            synchronized(lock) { serviceBinder = binder }
            settleWaiters(null)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) {
                serviceBinder = null
                bindStarted = false
            }
            settleWaiters(IllegalStateException("Shizuku dropped the shell helper"))
        }

        override fun onBindingDied(name: ComponentName?) {
            synchronized(lock) {
                serviceBinder = null
                bindStarted = false
            }
            settleWaiters(IllegalStateException("Shizuku dropped the shell helper"))
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        // Shizuku came up after we asked: answer whoever is still waiting.
        if (hasWaiters()) {
            runCatching { startService() }
        }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        synchronized(lock) {
            serviceBinder = null
            bindStarted = false
            permissionRequest = null // The answer can never arrive now.
        }
        settleWaiters(IllegalStateException("Shizuku stopped running"))
    }

    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PERMISSION_REQUEST_CODE) {
                val request = synchronized(lock) {
                    permissionRequest.also { permissionRequest = null }
                }
                // Nobody is left to tell once the screen that asked has gone away.
                if (request != null && request.owner.get() != null) {
                    request.onResult(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
        }

    fun init(context: Context) {
        appContext = context.applicationContext
        // Shizuku loads the helper by this exact class name, so give it the class and not the
        // package name (debug builds install under a different app id).
        userServiceArgs = UserServiceArgs(ComponentName(context, ShellService::class.java))
            .processNameSuffix("shell")
            .version(SERVICE_VERSION)
            .tag(SERVICE_TAG)
            .daemon(false)
        synchronized(lock) {
            if (!listenersAdded) {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionListener)
                listenersAdded = true
            }
        }
    }

    fun isInstalled(context: Context): Boolean =
        context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) != null

    fun isRunning(): Boolean = Shizuku.getBinder() != null && Shizuku.pingBinder()

    fun hasPermission(): Boolean {
        if (!isRunning()) return false
        if (Shizuku.isPreV11()) return true
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (e: IllegalStateException) {
            false
        }
    }

    fun isServiceBound(): Boolean = synchronized(lock) { serviceBinder != null }

    fun requestPermission(owner: Any, onResult: (Boolean) -> Unit) {
        synchronized(lock) { permissionRequest = PermissionRequest(owner, onResult) }
        try {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (e: IllegalStateException) {
            synchronized(lock) { permissionRequest = null }
            onResult(false)
        }
    }

    /** Called when a screen closes: an answer that arrives later has nobody to tell. */
    fun releasePermissionCallback(owner: Any) {
        synchronized(lock) {
            if (permissionRequest?.owner?.get() === owner) permissionRequest = null
        }
    }

    /**
     * Waits until Shizuku hands over the helper. Returns false when it did not arrive in
     * time; throws when Shizuku says why it cannot start it at all.
     */
    @Throws(IllegalStateException::class)
    fun awaitService(timeoutMs: Long): Boolean {
        if (isServiceBound()) return true

        val latch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val waiter: (Throwable?) -> Unit = { error ->
            failure.compareAndSet(null, error)
            latch.countDown()
        }

        synchronized(lock) {
            if (serviceBinder != null) return true
            waiters.add(waiter)
        }

        try {
            startService()
        } catch (e: Throwable) {
            synchronized(lock) { waiters.remove(waiter) }
            throw e
        }

        val delivered = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        synchronized(lock) { waiters.remove(waiter) }

        if (!delivered) {
            // No answer from the server: clean up so the next try starts fresh.
            synchronized(lock) { bindStarted = false }
        }

        failure.get()?.let { throw it }
        return delivered && isServiceBound()
    }

    /** Runs one shell command as the shell user. Call from a background thread. */
    fun exec(command: String): Bundle {
        val binder = synchronized(lock) { serviceBinder }
            ?: throw IllegalStateException("Shizuku shell service is not bound")
        return IShellService.Stub.asInterface(binder).exec(command)
    }

    /** Runs a command and returns its output; throws when the shell helper cannot answer at all. */
    @Throws(IOException::class)
    fun execText(command: String): String {
        val result = try {
            exec(command)
        } catch (e: Exception) {
            throw IOException(e.message ?: "Shizuku is not answering", e)
        }
        val code = result.getInt(ShellService.KEY_CODE, 0)
        if (code == ShellService.CODE_TIMEOUT || code == ShellService.CODE_FAILED) {
            val reason = result.getString(ShellService.KEY_ERR).orEmpty()
            throw IOException(reason.ifBlank { "Shizuku did not answer in time. Try again." })
        }
        return result.getString(ShellService.KEY_OUT).orEmpty()
    }

    private fun startService() {
        val args = userServiceArgs
            ?: throw IllegalStateException("Shizuku is not set up yet")
        synchronized(lock) {
            if (serviceBinder != null || bindStarted) return
            bindStarted = true
        }
        try {
            Shizuku.bindUserService(args, serviceConnection)
        } catch (e: IllegalStateException) {
            synchronized(lock) { bindStarted = false }
            throw IllegalStateException(
                e.message ?: "Shizuku refused to start the shell helper", e
            )
        }
    }

    private fun hasWaiters(): Boolean = synchronized(lock) { waiters.isNotEmpty() }

    private fun settleWaiters(error: Throwable?) {
        val waiting = synchronized(lock) {
            val snapshot = waiters.toList()
            waiters.clear()
            snapshot
        }
        waiting.forEach { it(error) }
    }
}
