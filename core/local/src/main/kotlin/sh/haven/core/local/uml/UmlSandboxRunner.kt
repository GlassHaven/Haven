package sh.haven.core.local.uml

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import sh.haven.core.local.LocalSession
import sh.haven.core.local.egress.EgressGateProxy
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Network isolation posture for headless [UmlSandboxRunner] executions.
 */
enum class UmlNetworkMode(val id: String) {
    /**
     * Default: boots `libvmlinux.so` without spawning `libuml-passt.so` or
     * attaching `vec0`. The guest kernel has zero external NICs (air-gapped).
     */
    OFFLINE("offline"),

    /**
     * Routes outbound guest HTTP/HTTPS proxy traffic (`169.254.2.2:<port>`)
     * exclusively into an ephemeral [EgressGateProxy] loopback listener while
     * `uml_net.c` confines `passt` via `-4 --no-udp --no-icmp -o 127.0.0.1` and
     * a host syscall filter allowing only `127.0.0.1:<port>`. Every destination
     * passes SSRF checks and `AgentConsentManager.requestEgressConsent`.
     */
    EGRESS_CONSENT("egress_consent"),

    /**
     * Standard `passt` networking with `--no-map-gw` enforced so guest code can
     * reach the internet while host `127.0.0.1` services (such as Haven's MCP
     * port and SSH local forwards) remain unreachable via `169.254.2.2`.
     */
    ONLINE("online"),
    ;

    companion object {
        fun fromRaw(raw: String?): UmlNetworkMode? {
            if (raw.isNullOrBlank()) return OFFLINE
            return entries.firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) }
        }
    }
}

/**
 * Headless kernel-isolated command runner on User-Mode Linux (`libvmlinux.so`).
 *
 * Isolation properties:
 * - Guest commands execute inside UML's own Linux kernel rather than host
 *   Android userland syscalls.
 * - `hostfs=` is confined per job to a fresh `0700` scratch directory under
 *   `cacheDir/uml/exec-<jobId>` (never Haven's shared `filesDir/uml/share`),
 *   keeping any saved `endpoint.env` / `haven-mcp.env` or user files out of
 *   sight.
 * - Ephemeral mode (`persistent = false`, default) mounts `rootfs.ext4`
 *   read-only behind a disposable UML Copy-On-Write overlay (`rootfs.cow`) that
 *   is unlinked on job teardown. `persistent = true` writes directly to
 *   `rootfs.ext4` only when no other UML session holds the image open.
 */
@Singleton
class UmlSandboxRunner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val umlGuestManager: UmlGuestManager,
    private val egressGateProxy: EgressGateProxy,
) {

    data class SandboxJobSnapshot(
        val jobId: String,
        val running: Boolean,
        val exitCode: Int?,
        val networkMode: UmlNetworkMode,
        val persistent: Boolean,
        val output: String,
        val timedOut: Boolean,
        val errorMessage: String?,
    )

    internal class RunningJob(
        val jobId: String,
        val networkMode: UmlNetworkMode,
        val persistent: Boolean,
        val jobDir: File,
        val outFile: File,
        val rcFile: File,
    ) {
        val consoleBuffer = StringBuilder()
        @Volatile var running: Boolean = true
        @Volatile var exitCode: Int? = null
        @Volatile var finalOutput: String? = null
        @Volatile var timedOut: Boolean = false
        @Volatile var errorMessage: String? = null
        @Volatile var localSession: LocalSession? = null
        @Volatile var proxyHandle: EgressGateProxy.SandboxProxyHandle? = null
        @Volatile var workerJob: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, RunningJob>()

    /**
     * Prevents concurrent writable (`persistent = true`) and COW (`persistent = false`)
     * mounts against `rootfs.ext4`: UML verifies the backing image's `mtime`
     * against active COW headers, so mutating `rootfs.ext4` while a COW guest is
     * live would invalidate the COW mapping.
     */
    private val diskMutex = Mutex()
    private var activeCowCount = 0
    private var activePersistent = false

    fun isAvailable(): Boolean = umlGuestManager.isAvailable()

    /**
     * Launch [command] inside a headless UML guest and return its `jobId`.
     * Throws [IllegalStateException] if UML is unavailable on this build/ABI or
     * if `persistent = true` conflicts with an active UML session.
     */
    suspend fun startJob(
        command: String,
        networkMode: UmlNetworkMode = UmlNetworkMode.OFFLINE,
        persistent: Boolean = false,
        timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
        clientHint: String? = null,
    ): String {
        check(umlGuestManager.isAvailable()) {
            "Linux Guest (UML) is not available on this build or device architecture (requires arm64 full build)"
        }
        val clampedTimeoutSec = timeoutSeconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

        // Ensure the 2 GiB Alpine ext4 rootfs is staged before acquiring disk slots.
        umlGuestManager.ensureRootfs()

        diskMutex.withLock {
            if (persistent) {
                if (umlGuestManager.activeSessions.isNotEmpty() || activePersistent || activeCowCount > 0) {
                    throw IllegalStateException(
                        "Cannot run persistent=true while another UML guest or sandbox job is active; " +
                            "close active UML sessions first or use persistent=false (ephemeral COW).",
                    )
                }
                activePersistent = true
            } else {
                if (umlGuestManager.activeSessions.isNotEmpty() || activePersistent) {
                    throw IllegalStateException(
                        "Cannot start UML COW sandbox while a writable UML guest holds rootfs.ext4 open; " +
                            "close the interactive UML tab first.",
                    )
                }
                activeCowCount++
            }
        }

        val jobId = "uml-" + UUID.randomUUID().toString().take(8)
        val jobDir = File(context.cacheDir, "uml/exec-$jobId").apply {
            deleteRecursively()
            mkdirs()
        }
        val cmdFile = File(jobDir, ".haven-cmd.sh")
        val runFile = File(jobDir, ".haven-run.sh")
        val outFile = File(jobDir, ".haven-out")
        val rcFile = File(jobDir, ".haven-rc")
        // Note: cowFile MUST NOT be pre-created as an empty file; UML creates
        // it with O_CREAT and writes its V3 COW header on boot.
        val cowFile = File(context.cacheDir, "uml/exec-$jobId.cow").apply { delete() }

        val job = RunningJob(
            jobId = jobId,
            networkMode = networkMode,
            persistent = persistent,
            jobDir = jobDir,
            outFile = outFile,
            rcFile = rcFile,
        )
        jobs[jobId] = job

        val proxyHandle = if (networkMode == UmlNetworkMode.EGRESS_CONSENT) {
            egressGateProxy.openSandboxProxy(
                sandboxId = "uml-sandbox:$jobId",
                clientHint = clientHint,
            )
        } else {
            null
        }
        job.proxyHandle = proxyHandle

        try {
            cmdFile.writeText(command + "\n", StandardCharsets.UTF_8)
            runFile.writeText(
                buildGuestRunnerScript(proxyHandle?.umlGuestProxyUrl, persistent),
                StandardCharsets.UTF_8,
            )
        } catch (e: Exception) {
            proxyHandle?.close()
            releaseDiskSlot(persistent)
            jobDir.deleteRecursively()
            cowFile.delete()
            jobs.remove(jobId)
            throw e
        }

        job.workerJob = scope.launch {
            runJobLifecycle(
                job = job,
                cowFile = cowFile,
                timeoutMs = clampedTimeoutSec * 1000L,
            )
        }

        // Prune finished jobs beyond MAX_RETAINED_JOBS so memory stays bounded.
        pruneOldFinishedJobs()
        return jobId
    }

    fun snapshotJob(jobId: String, maxOutputChars: Int = 8000): SandboxJobSnapshot? {
        val job = jobs[jobId] ?: return null
        val cap = maxOutputChars.coerceIn(200, 200_000)
        val rawOutput = job.finalOutput ?: readLiveOutput(job)
        val trimmed = if (rawOutput.length > cap) rawOutput.takeLast(cap) else rawOutput
        return SandboxJobSnapshot(
            jobId = job.jobId,
            running = job.running,
            exitCode = job.exitCode,
            networkMode = job.networkMode,
            persistent = job.persistent,
            output = trimmed,
            timedOut = job.timedOut,
            errorMessage = job.errorMessage,
        )
    }

    suspend fun cancelJob(jobId: String): SandboxJobSnapshot? {
        val job = jobs[jobId] ?: return null
        if (job.running) {
            job.errorMessage = "Cancelled by caller"
            runCatching { job.localSession?.close() }
            job.workerJob?.join()
        }
        return snapshotJob(jobId)
    }

    private suspend fun runJobLifecycle(
        job: RunningJob,
        cowFile: File,
        timeoutMs: Long,
    ) {
        val readyTriggered = AtomicBoolean(false)
        val exitedSignal = kotlinx.coroutines.CompletableDeferred<Int>()

        try {
            val (cmd, args, env) = buildSandboxLaunchCommand(
                jobId = job.jobId,
                jobDir = job.jobDir,
                cowFile = cowFile,
                persistent = job.persistent,
                networkMode = job.networkMode,
                proxyPort = job.proxyHandle?.port,
            )
            File(context.cacheDir, "uml").mkdirs()

            val ls = LocalSession(
                sessionId = job.jobId,
                profileId = "uml-sandbox",
                label = "UML Sandbox (${job.jobId})",
                command = cmd,
                args = args,
                env = env,
                rawTermios = true,
                onDataReceived = { buf, offset, count ->
                    val chunk = String(buf, offset, count, StandardCharsets.UTF_8)
                    var triggerNow = false
                    synchronized(job.consoleBuffer) {
                        if (job.consoleBuffer.length > MAX_CONSOLE_RING_CHARS) {
                            job.consoleBuffer.delete(0, job.consoleBuffer.length - MAX_CONSOLE_RING_CHARS / 2)
                        }
                        job.consoleBuffer.append(chunk)
                        if (!readyTriggered.get() && UmlDesktopManager.atPrompt(job.consoleBuffer.toString().takeLast(160))) {
                            if (readyTriggered.compareAndSet(false, true)) {
                                triggerNow = true
                            }
                        }
                    }
                    if (triggerNow) {
                        scope.launch {
                            delay(150)
                            runCatching {
                                job.localSession?.sendInput(GUEST_TRIGGER_LINE.toByteArray(StandardCharsets.UTF_8))
                            }
                        }
                    }
                },
                onExited = { code ->
                    exitedSignal.complete(code)
                },
            )
            job.localSession = ls
            ls.start(rows = 24, cols = 120)

            // Fallback trigger if console ring missed the prompt check.
            val fallbackLaunch = scope.launch {
                delay(BOOT_FALLBACK_TRIGGER_MS)
                if (!exitedSignal.isCompleted && readyTriggered.compareAndSet(false, true)) {
                    runCatching {
                        ls.sendInput(GUEST_TRIGGER_LINE.toByteArray(StandardCharsets.UTF_8))
                    }
                }
            }

            val exitResult = withTimeoutOrNull(timeoutMs) {
                exitedSignal.await()
            }
            fallbackLaunch.cancel()

            if (exitResult == null) {
                job.timedOut = true
                job.errorMessage = "Timed out after ${timeoutMs / 1000}s"
                runCatching { ls.close() }
                withTimeoutOrNull(3_000L) { exitedSignal.await() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "UML sandbox job ${job.jobId} failed: ${e.message}", e)
            job.errorMessage = e.message ?: e::class.simpleName
            runCatching { job.localSession?.close() }
        } finally {
            runCatching { job.proxyHandle?.close() }
            val capturedOut = readLiveOutput(job)
            val parsedRc = runCatching {
                if (job.rcFile.isFile) job.rcFile.readText(StandardCharsets.UTF_8).trim().toIntOrNull() else null
            }.getOrNull()

            val passtLogFile = File(context.cacheDir, "uml/passt-${job.jobId}.log")
            val passtTail = runCatching {
                if (passtLogFile.isFile) passtLogFile.readText(StandardCharsets.UTF_8).takeLast(1500) else ""
            }.getOrDefault("")

            job.finalOutput = if ((capturedOut.isNotEmpty() || parsedRc != null) && (parsedRc == 0 || passtTail.isBlank())) {
                capturedOut
            } else if (capturedOut.isNotEmpty() || parsedRc != null) {
                if (parsedRc != 0 && passtTail.contains("uml-net-guard:")) {
                    "$capturedOut\n[passt-guard]\n$passtTail"
                } else {
                    capturedOut
                }
            } else {
                // If the kernel failed before .haven-run.sh ran, surface the console tail for diagnosis.
                val consoleTail = synchronized(job.consoleBuffer) { job.consoleBuffer.toString() }
                buildString {
                    job.errorMessage?.let { append("[uml sandbox error] ").append(it).append('\n') }
                    if (passtTail.isNotBlank()) {
                        append("[passt log]\n").append(passtTail).append('\n')
                    }
                    if (consoleTail.isNotBlank()) {
                        append(consoleTail.takeLast(4000))
                    }
                }
            }
            job.exitCode = when {
                parsedRc != null -> parsedRc
                job.timedOut -> 124
                else -> -1
            }
            job.running = false
            job.localSession = null
            releaseDiskSlot(job.persistent)
            runCatching { job.jobDir.deleteRecursively() }
            runCatching { cowFile.delete() }
            runCatching { File(context.cacheDir, "uml/passt-${job.jobId}.log").delete() }
        }
    }

    private fun readLiveOutput(job: RunningJob): String =
        runCatching {
            if (job.outFile.isFile) job.outFile.readText(StandardCharsets.UTF_8) else ""
        }.getOrDefault("")

    private fun buildSandboxLaunchCommand(
        jobId: String,
        jobDir: File,
        cowFile: File,
        persistent: Boolean,
        networkMode: UmlNetworkMode,
        proxyPort: Int?,
    ): Triple<String, Array<String>, Array<String>> {
        val natDir = context.applicationInfo.nativeLibraryDir
        val cacheDir = context.cacheDir.absolutePath
        val nat = { lib: String -> File(natDir, lib).absolutePath }
        val cmd = nat("libuml-net.so")
        val ubdSpec = if (persistent) {
            "ubd0=${umlGuestManager.rootfsFile.absolutePath}"
        } else {
            "ubd0=${cowFile.absolutePath},${umlGuestManager.rootfsFile.absolutePath}"
        }

        val args = arrayOf(
            cmd,
            nat("libuml-passt.so"),
            File(context.cacheDir, "uml/passt-$jobId.log").absolutePath,
            nat("libvmlinux.so"),
            "mem=1024M",
            ubdSpec,
            "root=/dev/ubda",
            "rw",
            "stub_exe=${nat("libuml-stub.so")}",
            "hostfs=${jobDir.absolutePath}",
            UmlDesktopManager.DESKTOP_KERNEL_ARG,
        )

        val envList = mutableListOf(
            "TMPDIR=$cacheDir",
            "HOME=${context.filesDir.absolutePath}",
            "PATH=/system/bin:/vendor/bin:$natDir",
            "TERM=xterm-256color",
            "PASST_NO_SANDBOX=1",
        )
        when (networkMode) {
            UmlNetworkMode.OFFLINE -> {
                envList += "UML_NET_MODE=offline"
            }
            UmlNetworkMode.EGRESS_CONSENT -> {
                val port = requireNotNull(proxyPort) { "proxyPort required for egress_consent mode" }
                envList += "PASST_ALLOW_ONLY_LOOPBACK_PORT=$port"
            }
            UmlNetworkMode.ONLINE -> {
                envList += "PASST_NO_MAP_GW=1"
            }
        }

        return Triple(cmd, args, envList.toTypedArray())
    }

    private suspend fun releaseDiskSlot(persistent: Boolean) {
        diskMutex.withLock {
            if (persistent) {
                activePersistent = false
            } else if (activeCowCount > 0) {
                activeCowCount--
            }
        }
    }

    private fun pruneOldFinishedJobs() {
        val finished = jobs.values.filter { !it.running }
        if (finished.size <= MAX_RETAINED_JOBS) return
        val toDrop = finished.size - MAX_RETAINED_JOBS
        finished.take(toDrop).forEach { jobs.remove(it.jobId) }
    }

    companion object {
        private const val TAG = "UmlSandboxRunner"
        private const val GUEST_TRIGGER_LINE =
            "mkdir -p /host && mount -t hostfs none /host 2>/dev/null; sh /host/.haven-run.sh\r"
        private const val BOOT_FALLBACK_TRIGGER_MS = 18_000L
        private const val MAX_CONSOLE_RING_CHARS = 32_768
        private const val MAX_RETAINED_JOBS = 24
        const val DEFAULT_TIMEOUT_SECONDS = 120
        const val MIN_TIMEOUT_SECONDS = 10
        const val MAX_TIMEOUT_SECONDS = 1800

        internal fun buildGuestRunnerScript(
            guestProxyUrl: String?,
            persistent: Boolean = false,
        ): String = buildString {
            appendLine("#!/bin/sh")
            appendLine("rm -f /host/.haven-run.sh")
            appendLine("export HOME=/root")
            appendLine("export USER=root")
            appendLine("export LOGNAME=root")
            appendLine("export LANG=C.UTF-8")
            appendLine("export TMPDIR=/tmp")
            appendLine("export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            if (!guestProxyUrl.isNullOrBlank()) {
                appendLine("ifconfig vec0 2>/dev/null | grep -q 'inet addr' || { ifconfig vec0 up 2>/dev/null; udhcpc -i vec0 -n -q >/dev/null 2>&1 || true; }")
                appendLine("export HTTP_PROXY='$guestProxyUrl'")
                appendLine("export HTTPS_PROXY='$guestProxyUrl'")
                appendLine("export ALL_PROXY='$guestProxyUrl'")
                appendLine("export http_proxy='$guestProxyUrl'")
                appendLine("export https_proxy='$guestProxyUrl'")
                appendLine("export all_proxy='$guestProxyUrl'")
                appendLine("export NO_PROXY='localhost,127.0.0.1,::1'")
                appendLine("export no_proxy='localhost,127.0.0.1,::1'")
            }
            appendLine("CMD_TMP=\"/tmp/.haven-cmd-\$\$\"")
            appendLine("mv /host/.haven-cmd.sh \"\$CMD_TMP\"")
            appendLine("cd /root")
            appendLine("( /bin/sh -l \"\$CMD_TMP\" ) > /host/.haven-out 2>&1")
            appendLine("rc=\$?")
            appendLine("rm -f \"\$CMD_TMP\"")
            appendLine("printf '%d\\n' \"\$rc\" > /host/.haven-rc")
            appendLine("sync")
            if (persistent) {
                appendLine("poweroff")
            } else {
                appendLine("poweroff -f")
            }
        }
    }
}
