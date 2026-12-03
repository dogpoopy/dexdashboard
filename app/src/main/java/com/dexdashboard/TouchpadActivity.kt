package com.dexdashboard

import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import com.dexdashboard.databinding.ActivityTouchpadBinding
import com.dexdashboard.shizuku.ShizukuGate
import com.dexdashboard.shizuku.ShizukuShell
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TouchpadActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTouchpadBinding
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private val logText = StringBuilder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var launchedFromDialog = false

    /** Tells one run's leftovers apart from the next run's, so a late timer cannot unlock it. */
    private val runTokens = AtomicInteger(0)

    companion object {
        /** The hidden screen the touchpad lives in; the repair after a crash needs it too. */
        const val TOUCHPAD_COMPONENT =
            "com.android.systemui/com.android.systemui.dextouchpad.activity.TouchpadActivity"
        private const val TOUCHPAD_WAIT_MS = 4000L
        private const val POLL_INTERVAL_MS = 150L
        private const val SERVICE_WAIT_MS = 20000L

        /** Every shell command has its own 15 second limit; this is the backstop over all of them. */
        private const val WATCHDOG_MS = 45000L
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityTouchpadBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
        // The screen is drawn edge to edge, so the app bar makes room for the status bar itself.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollView.updatePadding(bottom = bars.bottom)
            insets
        }

        ShizukuShell.init(this)

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.startButton.setOnClickListener { startTouchpad() }
        binding.devOptionsButton.setOnClickListener { openDeveloperOptions() }
        binding.copyLogButton.setOnClickListener { copyLog() }

        log("Ready.")
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        updateButtons()
        if (!launchedFromDialog && ShizukuGate.state(this) != ShizukuGate.State.READY) {
            launchedFromDialog = true
            ShizukuGate.showDialog(this, onReady = { startTouchpad() }, onDenied = ::refreshState)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        ShizukuShell.releasePermissionCallback(this)
        worker.shutdownNow()
        super.onDestroy()
    }

    /** After Shizuku answers (or refuses), show where things really stand. */
    private fun refreshState() {
        updateStatus()
        updateButtons()
    }

    private fun updateStatus() {
        val text = when (ShizukuGate.state(this)) {
            ShizukuGate.State.NOT_INSTALLED -> R.string.touchpad_status_not_installed
            ShizukuGate.State.NOT_RUNNING -> R.string.touchpad_status_not_running
            ShizukuGate.State.NO_PERMISSION -> R.string.touchpad_status_no_permission
            ShizukuGate.State.READY -> R.string.touchpad_status_ready
        }
        binding.statusText.setText(if (busy.get()) R.string.touchpad_status_working else text)
    }

    private fun updateButtons() {
        binding.startButton.isEnabled = !busy.get()
    }

    private fun startTouchpad() {
        // Shizuku asks for permission the first time; after that every tap just works.
        if (busy.get()) return
        if (ShizukuGate.state(this) != ShizukuGate.State.READY) {
            ShizukuGate.showDialog(this, onReady = { startTouchpad() }, onDenied = ::refreshState)
            return
        }
        if (busy.getAndSet(true)) return
        val runId = runTokens.incrementAndGet()
        updateStatus()
        updateButtons()
        // The screen never stays locked on "Working…" longer than this, whatever happens.
        val releaseWhenStuck = Runnable {
            if (runTokens.get() != runId) return@Runnable
            if (busy.getAndSet(false)) {
                log(getString(R.string.touchpad_took_too_long))
                updateStatus()
                updateButtons()
            }
        }
        mainHandler.postDelayed(releaseWhenStuck, WATCHDOG_MS)
        worker.execute {
            try {
                log("Connecting to Shizuku…")
                waitForService()
                launchWithShell()
            } catch (e: Throwable) {
                log(friendlyError(e))
            } finally {
                runOnUiThread {
                    mainHandler.removeCallbacks(releaseWhenStuck)
                    // An abandoned run must not unlock the run that replaced it.
                    if (runTokens.get() == runId) {
                        busy.set(false)
                        updateStatus()
                        updateButtons()
                    }
                }
            }
        }
    }

    /** Opens the touchpad through Shizuku. */
    private fun launchWithShell() {
        log("Asking Shizuku to open the touchpad…")
        val output = execTrimmed("am start -n $TOUCHPAD_COMPONENT")
        if (output.isBlank()) throw IOException("Shizuku returned no output")
        if (output.contains("Error", ignoreCase = true) || output.contains("Exception")) {
            if (looksLikeBlockedActivity(output)) {
                log("One UI blocks that, so opening it another way…")
                launchViaAssistant()
                return
            }
            if (looksLikeMissingActivity(output)) {
                throw IOException(getString(R.string.touchpad_error_no_activity))
            }
            throw IOException(output)
        }
        log(getString(R.string.touchpad_started))
    }

    /**
     * Only the system may open a hidden app screen, so this asks the system's assistant to do it
     * for us, then puts the old assistant back.
     */
    private fun launchViaAssistant() = AssistantStorage.runExclusive {
        val component = ComponentName.unflattenFromString(TOUCHPAD_COMPONENT)
            ?: throw IOException("Malformed touchpad component")
        val target = component.flattenToShortString()

        // An earlier attempt may have been killed while the touchpad was the assistant. Put that
        // back first, so what gets saved below is really what the phone had.
        putAssistantBack()

        if (!AssistantStorage.isPending(this)) {
            val current = AssistantStorage.storedAssistant()
            val previous = current.takeUnless { AssistantStorage.isTouchpad(it, target) }
            if (!AssistantStorage.save(this, previous)) {
                throw IOException("Could not save your assistant, so the touchpad was not opened")
            }
            if (previous != current) {
                // The touchpad was already the assistant and nobody remembers what was there
                // before it, so hand the gesture back to the phone's own assistant afterwards.
                log("The touchpad was left as your assistant. Clearing that first.")
                AssistantStorage.setAssistant(null)
            }
        }

        try {
            AssistantStorage.setAssistant(target)
            if (!AssistantStorage.isTouchpad(AssistantStorage.storedAssistant(), target)) {
                throw IOException("The system did not switch its assistant")
            }
            triggerAssist()
            if (!awaitTouchpad()) {
                log("Not open yet. Trying once more…")
                triggerAssist()
                if (!awaitTouchpad()) {
                    throw IOException("The system did not open the touchpad")
                }
            }
            log("Touchpad opened.")
        } finally {
            putAssistantBack()
        }
    }

    /** Puts the phone's own assistant back, and says so only when the phone confirms it. */
    private fun putAssistantBack() {
        if (!AssistantStorage.isPending(this)) return
        if (AssistantStorage.restore(this, TOUCHPAD_COMPONENT)) {
            log(getString(R.string.touchpad_assistant_back))
        } else {
            log(getString(R.string.touchpad_assistant_stuck))
        }
    }

    /**
     * Waits for the touchpad to reach the front. Polls instead of sleeping a fixed second, and
     * gives each run its own budget, so a fast open is noticed at once and a slow one still wins.
     */
    private fun awaitTouchpad(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + TOUCHPAD_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isTouchpadRunning()) return true
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
        return isTouchpadRunning()
    }

    /**
     * True when the touchpad is the screen in front. Asks for the focused window, not for any
     * window: a closed touchpad still leaves stale window entries and a task snapshot behind.
     */
    private fun isTouchpadRunning(): Boolean =
        execTrimmed("dumpsys window | grep -m1 mCurrentFocus").contains("dextouchpad")

    private fun triggerAssist() {
        val searchManager = getSystemService(Context.SEARCH_SERVICE) as SearchManager
        try {
            SearchManager::class.java
                .getMethod("launchAssist", Bundle::class.java)
                .invoke(searchManager, Bundle())
        } catch (e: NoSuchMethodException) {
            throw IOException("This phone does not support the assistant shortcut the touchpad needs")
        } catch (e: InvocationTargetException) {
            throw IOException(e.targetException.message ?: e.targetException.javaClass.simpleName)
        }
    }

    /** Waits until Shizuku is ready to run commands. */
    private fun waitForService() {
        if (ShizukuShell.isServiceBound()) return
        if (!ShizukuShell.awaitService(SERVICE_WAIT_MS)) {
            throw IOException(getString(R.string.touchpad_error_service))
        }
    }

    private fun execTrimmed(command: String): String = ShizukuShell.execText(command).trim()

    private fun friendlyError(e: Throwable): String = when {
        e is SecurityException -> getString(R.string.error_permission)
        e is IOException && e.message != null -> e.message!!
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun looksLikeMissingActivity(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("does not exist") || lower.contains("unable to find explicit") ||
            lower.contains("not found")
    }

    private fun looksLikeBlockedActivity(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("not exported") || lower.contains("permission denial") ||
            lower.contains("securityexception")
    }

    private fun log(line: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            logText.append(line).append('\n')
            binding.logText.text = logText.toString().trimEnd('\n')
        }
    }

    private fun copyLog() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(
            ClipData.newPlainText(getString(R.string.touchpad_title), logText.toString())
        )
        Toast.makeText(this, getString(R.string.touchpad_copied), Toast.LENGTH_SHORT).show()
    }

    private fun openDeveloperOptions() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.error_unavailable), Toast.LENGTH_SHORT).show()
        }
    }
}
