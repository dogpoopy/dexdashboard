package com.dexdashboard

import android.app.Application
import android.os.Build
import com.dexdashboard.shizuku.ShizukuShell
import org.lsposed.hiddenapibypass.HiddenApiBypass

class DeXDashboardApp : Application() {

    override fun onCreate() {
        super.onCreate()
        allowHiddenApis()
        ShizukuShell.init(this)
        putBackLostAssistant()
    }

    /**
     * If the app was killed while the touchpad stood in for the assistant, the phone still opens
     * the touchpad from the assistant gesture. Put the old assistant back as soon as the app
     * comes up again, without waiting for anyone to open a screen.
     */
    private fun putBackLostAssistant() {
        if (!AssistantStorage.isPending(this)) return
        Thread {
            try {
                if (!ShizukuShell.isRunning() || !ShizukuShell.hasPermission()) return@Thread
                if (!ShizukuShell.awaitService(REPAIR_WAIT_MS)) return@Thread
                AssistantStorage.runIfIdle {
                    AssistantStorage.restore(this, TouchpadActivity.TOUCHPAD_COMPONENT)
                }
            } catch (e: Throwable) {
                // Shizuku is not ready yet; the touchpad screen tries again before it opens.
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * The system hides the helper we need from apps, so we have to ask for it in a special way.
     * Without this the touchpad never opens.
     */
    private fun allowHiddenApis() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            HiddenApiBypass.setHiddenApiExemptions("")
        } catch (e: Throwable) {
            // Only the touchpad needs this; its own screen reports any failure.
        }
    }

    private companion object {
        /** Long enough for Shizuku to hand the shell helper over on a busy phone. */
        const val REPAIR_WAIT_MS = 10_000L
    }
}
