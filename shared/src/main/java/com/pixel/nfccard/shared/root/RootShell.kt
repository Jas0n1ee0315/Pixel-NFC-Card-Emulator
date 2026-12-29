package com.pixel.nfccard.shared.root

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
) {
    val isSuccess: Boolean get() = exitCode == 0
}

object RootShell {

    /**
     * Executes [script] inside a root shell (`su`).
     * Passing commands via stdin avoids nested quoting issues.
     */
    suspend fun exec(script: String): ShellResult = withContext(Dispatchers.IO) {
        try {
            val process = ProcessBuilder("su").start()
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(script)
                writer.write("\nexit\n")
                writer.flush()
            }

            val stdout = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
            val stderr = BufferedReader(InputStreamReader(process.errorStream)).use { it.readText() }
            val code = process.waitFor()
            ShellResult(code, stdout.trim(), stderr.trim())
        } catch (e: Exception) {
            ShellResult(-1, "", e.message ?: "Failed to execute su")
        }
    }

    suspend fun isRootAvailable(): Boolean {
        val res = exec("id -u")
        return res.isSuccess && res.stdout.lines().any { it.trim() == "0" }
    }

    /**
     * Runs [cmd] in PID 1 (init)'s mount namespace so bind mounts are visible
     * to com.android.nfc and vendor NFC HAL processes.
     */
    fun inGlobalMountNs(cmd: String): String {
        val escaped = cmd.replace("'", "'\\''")
        return "if command -v nsenter >/dev/null 2>&1; then " +
            "nsenter -t 1 -m -- sh -c '$escaped'; " +
            "elif [ -x /system/bin/nsenter ]; then " +
            "/system/bin/nsenter -t 1 -m -- sh -c '$escaped'; " +
            "else sh -c '$escaped'; fi"
    }

    fun shellQuote(path: String): String = "'" + path.replace("'", "'\\''") + "'"
}
