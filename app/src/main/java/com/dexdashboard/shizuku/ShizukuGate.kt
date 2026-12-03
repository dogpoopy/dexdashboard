package com.dexdashboard.shizuku

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.dexdashboard.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Shows the Shizuku dialog when the touchpad cannot run yet, and explains why
 * a helper app is needed.
 */
object ShizukuGate {

    enum class State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

    private const val STORE_URL =
        "https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api"
    private const val GITHUB_URL = "https://github.com/RikkaApps/Shizuku/releases"

    fun state(context: Context): State = when {
        !ShizukuShell.isInstalled(context) -> State.NOT_INSTALLED
        !ShizukuShell.isRunning() -> State.NOT_RUNNING
        !ShizukuShell.hasPermission() -> State.NO_PERMISSION
        else -> State.READY
    }

    fun showDialog(activity: AppCompatActivity, onReady: () -> Unit, onDenied: () -> Unit = {}) {
        val state = state(activity)
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.shizuku_dialog_title)
            .setMessage(R.string.shizuku_dialog_message)
            .setNegativeButton(R.string.shizuku_dialog_not_now, null)

        when (state) {
            State.NOT_INSTALLED -> builder.setPositiveButton(R.string.shizuku_action_install) { _, _ ->
                openStore(activity)
            }
            State.NOT_RUNNING -> builder.setPositiveButton(R.string.shizuku_action_open) { _, _ ->
                openShizuku(activity)
            }
            State.NO_PERMISSION -> {
                builder.setPositiveButton(R.string.shizuku_action_grant, null)
                val dialog = builder.create()
                dialog.setOnShowListener {
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener {
                            dialog.dismiss()
                            ShizukuShell.requestPermission(activity) { granted ->
                                if (granted) onReady() else refuse(activity, onDenied)
                            }
                        }
                }
                dialog.show()
                return
            }
            State.READY -> {
                onReady()
                return
            }
        }
        builder.show()
    }

    /**
     * Shizuku said no, or the ask could not be made at all. Say so instead of
     * leaving the screen looking as if nothing was wrong.
     */
    private fun refuse(activity: AppCompatActivity, onDenied: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        Toast.makeText(
            activity.applicationContext,
            R.string.shizuku_permission_denied,
            Toast.LENGTH_LONG
        ).show()
        onDenied()
    }

    fun openShizuku(context: Context) {
        val intent = context.packageManager
            .getLaunchIntentForPackage(ShizukuShell.SHIZUKU_PACKAGE)
        if (intent == null) {
            Toast.makeText(context, R.string.shizuku_toast_missing, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(context, R.string.shizuku_toast_missing, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openStore(context: Context) {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${ShizukuShell.SHIZUKU_PACKAGE}"))
        try {
            context.startActivity(market)
        } catch (e: Exception) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(STORE_URL)))
            } catch (ignored: Exception) {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)))
                } catch (ignoredToo: Exception) {
                    Toast.makeText(context, R.string.shizuku_toast_missing, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
