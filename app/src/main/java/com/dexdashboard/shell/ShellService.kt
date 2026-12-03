package com.dexdashboard.shell

import android.content.Context
import android.os.Bundle
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Runs inside Shizuku as the shell user. Started by ShizukuShell when needed,
 * one command at a time.
 */
class ShellService(private val context: Context?) : IShellService.Stub() {

    override fun exec(command: String?): Bundle {
        if (command.isNullOrBlank()) return result("", "No command given", CODE_FAILED)

        // Put errors in the same output as everything else, so the caller can read what happened.
        val process = try {
            ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        } catch (e: IOException) {
            return result("", e.message ?: "Could not run the command", CODE_FAILED)
        }

        // Reading and waiting have to run at the same time: a command that writes more than the
        // pipe holds would otherwise wait forever for a reader that is busy waiting for it.
        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { stream ->
                    val buffer = CharArray(READ_CHUNK)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        synchronized(output) {
                            // Keep draining after the cap, so the command never blocks on a full pipe.
                            val room = MAX_OUTPUT_CHARS - output.length
                            if (room > 0) output.appendRange(buffer, 0, minOf(read, room))
                        }
                    }
                }
            } catch (ignored: IOException) {
                // The process went away under us; what was read so far is still worth returning.
            }
        }.apply {
            isDaemon = true
            start()
        }

        val finished = try {
            process.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!finished) {
            process.destroyForcibly()
            reader.join(READER_JOIN_MS)
            return result(
                snapshot(output),
                "The command ran longer than ${COMMAND_TIMEOUT_MS / 1000} seconds",
                CODE_TIMEOUT
            )
        }

        reader.join(READER_JOIN_MS)
        return result(snapshot(output), "", process.exitValue())
    }

    private fun result(out: String, err: String, code: Int): Bundle = Bundle().apply {
        putString(KEY_OUT, out)
        putString(KEY_ERR, err)
        putInt(KEY_CODE, code)
    }

    private fun snapshot(output: StringBuilder): String = synchronized(output) { output.toString() }

    companion object {
        const val KEY_OUT = "out"
        const val KEY_ERR = "err"
        const val KEY_CODE = "code"

        /** Not a real exit code: the command was still running when the time limit ran out. */
        const val CODE_TIMEOUT = -2

        /** Not a real exit code: the command never started. */
        const val CODE_FAILED = -1

        private const val COMMAND_TIMEOUT_MS = 15_000L
        private const val READER_JOIN_MS = 200L
        private const val READ_CHUNK = 4096

        /** A binder call carries so much; a runaway command must not take the app down with it. */
        private const val MAX_OUTPUT_CHARS = 64_000
    }
}
