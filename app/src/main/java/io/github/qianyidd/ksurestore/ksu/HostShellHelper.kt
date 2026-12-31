package io.github.qianyidd.ksurestore.ksu

import io.github.qianyidd.ksurestore.common.Constants
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Helper running strictly inside KernelSU Manager process for two narrow fallback tasks
 * (because me.weishu.kernelsu lacks storage permissions and QUERY_ALL_PACKAGES):
 *   1. Read/write backup JSON files under /sdcard/ksu-allowlist-backup/ when direct File I/O hits EACCES.
 *   2. Enumerate installed (packageName, uid) pairs via `pm list packages -U` on Android 11+.
 *
 * NOTE: Root authorization reads/writes NEVER go through this helper — they go exclusively through
 * KsuReflectionBridge calling KernelSU Manager's Natives methods.
 */
class HostShellHelper(
    private val nativeLibraryDir: String?,
    private val logger: (String) -> Unit = {}
) {
    private val safeFileNameRegex = Regex("^[A-Za-z0-9._-]+$")
    private val timeoutSeconds = 5L

    data class ShellResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    fun findRootShellCommands(): List<Array<String>> {
        return findRootShellCommands(nativeLibraryDir)
    }

    fun writeFileAsRoot(fileName: String, content: String): Boolean {
        if (!isSafeFileName(fileName)) {
            logger("拒绝写入非法文件名: $fileName")
            return false
        }
        val bytes = content.toByteArray(Charsets.UTF_8)
        for (dir in listOf(Constants.EXTERNAL_BACKUP_PATH, Constants.DATA_MEDIA_BACKUP_PATH)) {
            val script = "mkdir -p '$dir' && cat > '$dir/$fileName.tmp' && mv -f '$dir/$fileName.tmp' '$dir/$fileName' && chmod 664 '$dir/$fileName'"
            val res = runFirstWorkingShell(script, bytes)
            if (res != null && res.exitCode == 0) {
                return true
            }
            if (res != null) {
                logger("Root 写入 $dir/$fileName 失败 (exit=${res.exitCode}): ${res.stderr.trim()}")
            }
        }
        return false
    }

    fun readFileAsRoot(fileName: String): String? {
        if (!isSafeFileName(fileName)) {
            logger("拒绝读取非法文件名: $fileName")
            return null
        }
        for (dir in listOf(Constants.EXTERNAL_BACKUP_PATH, Constants.DATA_MEDIA_BACKUP_PATH)) {
            val script = "if [ -f '$dir/$fileName' ]; then cat '$dir/$fileName'; else exit 44; fi"
            val res = runFirstWorkingShell(script, null) ?: return null
            if (res.exitCode == 0) {
                return res.stdout
            }
        }
        return null
    }

    fun listInstalledPackagesAsRoot(): List<Pair<String, Int>> {
        val pmRes = runFirstWorkingShell("pm list packages -U", null)
        if (pmRes != null && pmRes.exitCode == 0) {
            val parsed = parsePmListPackagesU(pmRes.stdout)
            if (parsed.isNotEmpty()) {
                return parsed
            }
        }

        val listRes = runFirstWorkingShell("cat /data/system/packages.list", null)
        if (listRes != null && listRes.exitCode == 0) {
            val parsed = parsePackagesListFile(listRes.stdout)
            if (parsed.isNotEmpty()) {
                return parsed
            }
        }
        return emptyList()
    }

    private fun runFirstWorkingShell(script: String, stdinBytes: ByteArray?): ShellResult? {
        var lastResult: ShellResult? = null
        for (shellCmd in findRootShellCommands()) {
            val result = execShellCommand(shellCmd, script, stdinBytes) ?: continue
            if (result.exitCode == 0) {
                return result
            }
            // Exit 44 means shell worked cleanly and target file simply does not exist.
            if (result.exitCode == 44) {
                return result
            }
            lastResult = result
        }
        return lastResult
    }

    private fun execShellCommand(
        shellCmd: Array<String>,
        script: String,
        stdinBytes: ByteArray?
    ): ShellResult? {
        var process: Process? = null
        return try {
            val fullCmd = shellCmd + arrayOf("-c", script)
            process = ProcessBuilder(*fullCmd)
                .redirectErrorStream(false)
                .start()

            val stdoutBuf = ByteArrayOutputStream()
            val stderrBuf = ByteArrayOutputStream()

            val outThread = Thread {
                runCatching { process.inputStream.copyTo(stdoutBuf) }
            }.apply { isDaemon = true; start() }

            val errThread = Thread {
                runCatching { process.errorStream.copyTo(stderrBuf) }
            }.apply { isDaemon = true; start() }

            runCatching {
                process.outputStream.use { os ->
                    if (stdinBytes != null) {
                        os.write(stdinBytes)
                        os.flush()
                    }
                }
            }

            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                logger("Root Shell 执行超时 (${timeoutSeconds}s): ${shellCmd.joinToString(" ")}")
                return null
            }

            outThread.join(1000L)
            errThread.join(1000L)

            ShellResult(
                exitCode = process.exitValue(),
                stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
                stderr = stderrBuf.toString(Charsets.UTF_8.name())
            )
        } catch (_: Throwable) {
            runCatching { process?.destroyForcibly() }
            null
        }
    }

    private fun isSafeFileName(fileName: String): Boolean {
        return fileName.isNotBlank() &&
            !fileName.contains("..") &&
            safeFileNameRegex.matches(fileName)
    }

    companion object {
        fun findRootShellCommands(nativeLibraryDir: String?): List<Array<String>> {
            val commands = mutableListOf<Array<String>>()
            if (!nativeLibraryDir.isNullOrBlank()) {
                val ksud = File(nativeLibraryDir, "libksud.so")
                if (ksud.exists()) {
                    val path = ksud.absolutePath
                    commands.add(arrayOf(path, "debug", "su", "-g"))
                    commands.add(arrayOf(path, "debug", "su"))
                }
            }
            commands.add(arrayOf("su", "-mm"))
            commands.add(arrayOf("su"))
            return commands
        }

        /**
         * Parses `pm list packages -U` lines such as:
         *   `package:com.termux uid:10234`
         *   `package:com.example.shared uid:1000,101000` (takes first valid integer UID)
         */
        fun parsePmListPackagesU(output: String): List<Pair<String, Int>> {
            if (output.isBlank()) return emptyList()
            val seen = LinkedHashMap<String, Int>()
            for (rawLine in output.lineSequence()) {
                val line = rawLine.trim()
                if (!line.startsWith("package:")) continue
                val uidIdx = line.indexOf("uid:")
                if (uidIdx <= "package:".length) continue
                val pkg = line.substring("package:".length, uidIdx).trim()
                if (pkg.isEmpty() || pkg.contains(' ')) continue
                val uidRaw = line.substring(uidIdx + "uid:".length).trim()
                    .substringBefore(' ')
                    .substringBefore(',')
                val uid = uidRaw.toIntOrNull() ?: continue
                if (uid < 0) continue
                seen.putIfAbsent(pkg, uid)
            }
            return seen.entries.map { it.key to it.value }
        }

        /**
         * Parses `/data/system/packages.list` lines such as:
         *   `com.termux 10234 0 /data/user/0/com.termux default:targetSdkVersion=28 ...`
         */
        fun parsePackagesListFile(output: String): List<Pair<String, Int>> {
            if (output.isBlank()) return emptyList()
            val seen = LinkedHashMap<String, Int>()
            for (rawLine in output.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(Regex("\\s+"))
                if (parts.size < 2) continue
                val pkg = parts[0]
                if (!pkg.contains('.')) continue
                val uid = parts[1].toIntOrNull() ?: continue
                if (uid < 0) continue
                seen.putIfAbsent(pkg, uid)
            }
            return seen.entries.map { it.key to it.value }
        }
    }
}
