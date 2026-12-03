package com.dexdashboard

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import com.dexdashboard.shizuku.ShizukuShell
import java.util.concurrent.locks.ReentrantLock

/**
 * Remembers which assistant the phone had before the touchpad borrowed it, and puts it back.
 *
 * The value reaches the disk before the assistant is switched, so a crash, a swipe from Recents
 * or the system killing the app cannot lose it. Until a restore is confirmed, what is saved here
 * is the truth: the assistant setting belongs to this app, not to the system.
 */
object AssistantStorage {

    private const val PREFS = "touchpad"
    private const val KEY_SAVED = "assistant_backup"

    /** Saved instead of a component when the phone had no assistant of its own. */
    private const val NO_ASSISTANT = ""

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** True while the phone may still point at the touchpad. */
    fun isPending(context: Context): Boolean = prefs(context).contains(KEY_SAVED)

    /** What has to be put back, or null when the phone had no assistant before. */
    fun saved(context: Context): String? =
        prefs(context).getString(KEY_SAVED, null)?.takeIf { it != NO_ASSISTANT }

    /**
     * Saves the assistant the phone had. This returns only once the value is on the disk, because
     * the assistant must not be switched before there is a way back.
     */
    @SuppressLint("ApplySharedPref") // On the disk before we return is the whole point here.
    fun save(context: Context, assistant: String?): Boolean =
        prefs(context).edit().putString(KEY_SAVED, assistant ?: NO_ASSISTANT).commit()

    /**
     * Puts the saved assistant back and forgets it only once the phone shows it took.
     * Returns false while the phone still has the touchpad as its assistant.
     */
    fun restore(context: Context, touchpad: String): Boolean {
        if (!isPending(context)) return true

        val current = try {
            storedAssistant()
        } catch (e: Exception) {
            return false // Could not even read it, so the saved value stays where it is.
        }
        if (current != null && !sameComponent(current, touchpad)) {
            // Somebody picked another assistant after us. That choice wins; ours is out of date.
            forget(context)
            return true
        }

        val wanted = saved(context)
        repeat(2) {
            runCatching { setAssistant(wanted) }
            val took = try {
                val now = storedAssistant()
                if (wanted == null) now == null else now != null && sameComponent(now, wanted)
            } catch (e: Exception) {
                false
            }
            if (took) {
                forget(context)
                return true
            }
        }
        return false
    }

    /**
     * Compares assistant components the way the system does, not as strings: the same component
     * is written either long (`pkg/pkg.Class`) or short (`pkg/.Class`) depending on who wrote it.
     */
    private fun sameComponent(a: String, b: String): Boolean {
        val left = ComponentName.unflattenFromString(a) ?: return a == b
        val right = ComponentName.unflattenFromString(b) ?: return a == b
        return left == right
    }

    /** True when the app is asking whether the value it holds is the touchpad itself. */
    fun isTouchpad(assistant: String?, touchpad: String): Boolean =
        assistant != null && sameComponent(assistant, touchpad)

    @SuppressLint("ApplySharedPref") // Forget only after the phone confirmed the restore.
    fun forget(context: Context) {
        prefs(context).edit().remove(KEY_SAVED).commit()
    }

    // Only one thing may change the assistant at a time. The launch holds this across its whole
    // borrow; the repair at startup skips instead of waiting, since the launch does its own repair.
    private val gate = ReentrantLock()

    fun <T> runExclusive(block: () -> T): T {
        gate.lock()
        try {
            return block()
        } finally {
            gate.unlock()
        }
    }

    /** Runs [block] only when nothing else is touching the assistant right now. */
    fun runIfIdle(block: () -> Unit) {
        if (!gate.tryLock()) return
        try {
            block()
        } finally {
            gate.unlock()
        }
    }

    /** The assistant the phone has right now, or null when it has none. */
    fun storedAssistant(): String? =
        ShizukuShell.execText("settings get secure assistant")
            .trim()
            .takeUnless { it.isEmpty() || it == "null" }

    fun setAssistant(assistant: String?) {
        val command = if (assistant == null) {
            "settings delete secure assistant"
        } else {
            "settings put secure assistant ${shellQuote(assistant)}"
        }
        ShizukuShell.execText(command)
    }

    /** Wraps a value in single quotes so the shell passes it through unchanged. */
    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
