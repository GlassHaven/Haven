package sh.haven.core.local

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import sh.haven.core.local.proot.Arch
import sh.haven.core.local.proot.ComposeFileParser
import sh.haven.core.local.proot.ComposePortMapping
import sh.haven.core.local.proot.ComposeProjectSpec
import sh.haven.core.local.proot.ComposeServiceSpec
import sh.haven.core.local.proot.CustomBind
import sh.haven.core.local.proot.DistroCatalog
import sh.haven.core.local.proot.DockerfileParser
import sh.haven.core.local.proot.DockerfileStepRunner
import sh.haven.core.local.proot.JsonWriter
import sh.haven.core.local.proot.OciBuildException
import sh.haven.core.local.proot.OciBuildRequest
import sh.haven.core.local.proot.OciDockerfileBuilder
import sh.haven.core.local.proot.OciImageClient
import sh.haven.core.local.proot.OciImageRef
import sh.haven.core.local.proot.StrictJsonParser
import sh.haven.core.security.posixShellQuote
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val TAG = "OciContainerManager"
private const val MAX_LOG_BYTES = 256 * 1024L

/**
 * Translates an in-guest path (such as `$PWD` or `./backend/api` inside a PRoot / `chroot-ng`
 * shell of [callerDistroId]) into its verified Android host [File] (#863).
 */
object OciGuestPathResolver {
    fun resolveToHostFile(
        prootManager: ProotManager,
        callerDistroId: String,
        guestPath: String,
        guestCwd: String = "/",
        emulatedStorageOverride: String? = null,
    ): File {
        val normalizedGuest = normalizeGuestPath(guestCwd, guestPath)
        val bindTable = ArrayList<Pair<String, String>>()

        // 1. User-defined custom binds for callerDistroId.
        for (b in prootManager.customBinds(callerDistroId)) {
            val g = normalizeGuestPath("/", b.guest.ifBlank { b.host })
            bindTable.add(g to b.host)
        }
        // 2. Shared storage binds (/sdcard and /storage) when enabled.
        if (prootManager.shareStorageWithGuest) {
            val emulated = emulatedStorageOverride ?: prootManager.userEmulatedStoragePath()
            if (emulated.isNotBlank()) {
                bindTable.add("/sdcard" to emulated)
            }
            bindTable.add("/storage" to "/storage")
        }
        // 3. /tmp -> app cacheDir.
        bindTable.add("/tmp" to prootManager.appCacheDir.absolutePath)

        // Match longest guest prefix first so nested mounts shadow outer ones accurately.
        val sortedBinds = bindTable.sortedByDescending { it.first.length }
        for ((guestMount, hostBasePath) in sortedBinds) {
            if (normalizedGuest == guestMount || normalizedGuest.startsWith("$guestMount/")) {
                val suffix = normalizedGuest.removePrefix(guestMount).trimStart('/')
                val hostBase = File(hostBasePath)
                return if (suffix.isEmpty()) hostBase else File(hostBase, suffix)
            }
        }

        // 4. Otherwise map inside callerDistroId's rootfs directory with containment check.
        val rootfs = prootManager.rootfsDirFor(callerDistroId)
        val rel = normalizedGuest.trimStart('/')
        val resolved = if (rel.isEmpty()) rootfs else File(rootfs, rel)
        val normRoot = rootfs.toPath().toAbsolutePath().normalize()
        val normChild = resolved.toPath().toAbsolutePath().normalize()
        if (!normChild.startsWith(normRoot)) {
            throw IOException("Guest path '$guestPath' escapes rootfs of '$callerDistroId'.")
        }
        return resolved
    }

    internal fun normalizeGuestPath(cwd: String, rawPath: String): String {
        val combined = if (rawPath.startsWith("/")) {
            rawPath
        } else {
            val base = cwd.ifBlank { "/" }.trimEnd('/')
            if (base.isEmpty()) "/$rawPath" else "$base/$rawPath"
        }
        val stack = ArrayDeque<String>()
        for (seg in combined.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(seg)
            }
        }
        return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
    }
}

enum class OciContainerState {
    STOPPED,
    STARTING,
    RUNNING,
    EXITED,
    ERROR,
}

data class OciContainerSpec(
    val id: String,
    val name: String,
    val distroId: String,
    val imageRef: String,
    val command: String,
    val workdir: String = "/",
    val user: String = "",
    val env: Map<String, String> = emptyMap(),
    val binds: List<CustomBind> = emptyList(),
    val ports: List<ComposePortMapping> = emptyList(),
    val remapLowPorts: Boolean = false,
    val composeProject: String? = null,
    val composeService: String? = null,
    val composeFile: String? = null,
)

data class OciContainerStatus(
    val spec: OciContainerSpec,
    val state: OciContainerState,
    val lastExitCode: Int? = null,
    val errorMessage: String? = null,
    val startedAtMs: Long = 0L,
)

data class OciProcessLaunchRequest(
    val containerName: String,
    val distroId: String,
    val rootfsDir: File,
    val shellCommand: String,
    val workdir: String,
    val guestUser: ProotManager.GuestUserSpec,
    val env: Map<String, String>,
    val extraBinds: List<CustomBind>,
    val remapLowPorts: Boolean,
)

/**
 * Lightweight loopback TCP forwarder (`hostIp:publishedPort -> 127.0.0.1:targetPort`) used when a
 * container or Compose service maps `published != target` (or remaps a `< 1024` port via PRoot `-p`
 * `+2000`) inside Android's shared network namespace (#863).
 */
internal class LoopbackPortRelay(
    private val hostIp: String,
    val publishedPort: Int,
    val targetPort: Int,
) : Closeable {
    private var serverSocket: ServerSocket? = null
    private val clientSockets = HashSet<Socket>()

    fun start() {
        val bindAddr = InetAddress.getByName(
            if (hostIp == "0.0.0.0" || hostIp.isBlank()) "127.0.0.1" else hostIp,
        )
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bindAddr, publishedPort), 32)
        serverSocket = ss
        Thread({
            while (!ss.isClosed) {
                val inbound = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                synchronized(clientSockets) { clientSockets.add(inbound) }
                Thread({ relayConnection(inbound) }, "oci-port-relay-$publishedPort").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "oci-port-accept-$publishedPort").apply {
            isDaemon = true
            start()
        }
    }

    private fun relayConnection(inbound: Socket) {
        var outbound: Socket? = null
        try {
            outbound = Socket("127.0.0.1", targetPort)
            synchronized(clientSockets) { clientSockets.add(outbound) }
            val outRef = outbound
            val tUp = Thread({
                try {
                    inbound.getInputStream().copyTo(outRef.getOutputStream())
                    runCatching { outRef.shutdownOutput() }
                } catch (_: Exception) {
                }
            }, "oci-relay-up-$publishedPort").apply { isDaemon = true; start() }

            try {
                outRef.getInputStream().copyTo(inbound.getOutputStream())
                runCatching { inbound.shutdownOutput() }
            } catch (_: Exception) {
            }
            runCatching { tUp.join(1000) }
        } catch (_: Exception) {
        } finally {
            synchronized(clientSockets) {
                clientSockets.remove(inbound)
                outbound?.let { clientSockets.remove(it) }
            }
            runCatching { inbound.close() }
            runCatching { outbound?.close() }
        }
    }

    override fun close() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        val active = synchronized(clientSockets) {
            val copy = clientSockets.toList()
            clientSockets.clear()
            copy
        }
        active.forEach { runCatching { it.close() } }
    }
}

/**
 * Snapshot of a live `/proc/<pid>` entry belonging to an OCI container's PRoot process tree (#863).
 */
data class OciContainerProcess(
    val pid: Int,
    val ppid: Int,
    val state: String,
    val command: String,
)

/**
 * Pre-filled container run parameters derived from an installed OCI/PRoot distro's
 * `.haven-oci.json` metadata (#863).
 */
data class OciContainerRunDraft(
    val distroId: String,
    val imageRef: String,
    val name: String,
    val command: String,
    val portsSpec: String,
)

/**
 * Supervises daemonless OCI containers and multi-service `docker-compose.yml` stacks across
 * PRoot / `chroot-ng` guest rootfses, and dispatches `docker` / `docker compose` CLI commands (#863).
 */
class OciContainerManager(
    private val context: Context,
    private val prootManager: ProotManager,
    private val ociClient: OciImageClient = OciImageClient(),
    private val dockerfileStepRunner: DockerfileStepRunner? = null,
    private val processLauncher: ((OciProcessLaunchRequest) -> Process)? = null,
) {
    private val registryFile: File
        get() = File(prootManager.prootBaseDir, "oci-containers.json")

    private val logsDir: File
        get() = File(prootManager.prootBaseDir, "oci-logs")

    private val volumesBaseDir: File
        get() = File(prootManager.prootBaseDir, "oci-volumes")

    private val lock = Any()
    private val processes = LinkedHashMap<String, Process>()
    private val portRelays = LinkedHashMap<String, List<LoopbackPortRelay>>()

    private val _containers = MutableStateFlow<Map<String, OciContainerStatus>>(loadPersistedRegistry())
    val containers: StateFlow<Map<String, OciContainerStatus>> = _containers.asStateFlow()

    fun defaultDistroId(): String = prootManager.activeDistroId

    fun createDockerfileBuilder(): OciDockerfileBuilder =
        OciDockerfileBuilder(
            prootManager = prootManager,
            ociClient = ociClient,
            stepRunner = dockerfileStepRunner,
        )

    // ---- Container supervision ----

    fun registerContainer(spec: OciContainerSpec): OciContainerStatus {
        synchronized(lock) {
            val existing = _containers.value[spec.id]
            if (existing?.state == OciContainerState.RUNNING || existing?.state == OciContainerState.STARTING) {
                stopContainer(spec.id, forceKill = false)
            }
            val next = OciContainerStatus(spec = spec, state = OciContainerState.STOPPED)
            _containers.update { it + (spec.id to next) }
            persistRegistryLocked()
            return next
        }
    }

    /**
     * Build pre-filled run parameters (`name`, `command`, and `published:target` port specs) for
     * [distroId] from `<rootfs>/.haven-oci.json` (#863).
     */
    fun defaultRunDraftForDistro(distroId: String): OciContainerRunDraft {
        val cleanName = distroId.removePrefix("oci-").ifBlank { distroId }
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
        val meta = prootManager.readOciMetadata(distroId)
        val cmd = assembleEffectiveShellCommand(
            entrypointOverride = null,
            commandOverride = null,
            imageEntrypoint = meta?.entrypoint.orEmpty(),
            imageCmd = meta?.cmd.orEmpty(),
            serviceLabel = cleanName,
        )
        val defaultPorts = meta?.exposedPorts.orEmpty().distinct().sorted().mapNotNull { exp ->
            when {
                exp in 1..1023 -> "${exp + 2000}:$exp"
                exp in 1024..65535 -> "$exp:$exp"
                else -> null
            }
        }.joinToString(", ")
        return OciContainerRunDraft(
            distroId = distroId,
            imageRef = meta?.imageRef?.takeIf { it.isNotBlank() } ?: distroId,
            name = cleanName,
            command = cmd,
            portsSpec = defaultPorts,
        )
    }

    /**
     * Register (and optionally start) a supervised container from an installed OCI/PRoot distro
     * [distroId], inheriting `<rootfs>/.haven-oci.json` (`ENTRYPOINT`, `CMD`, `WORKDIR`, `USER`,
     * `ENV`, and `EXPOSE` ports, remapping `< 1024` exposed ports up by `+2000` on unrooted
     * Android) unless overridden (#863).
     */
    fun createContainerFromDistro(
        distroId: String,
        name: String? = null,
        commandOverride: String? = null,
        ports: List<ComposePortMapping> = emptyList(),
        autoStart: Boolean = true,
    ): OciContainerStatus {
        val rootfs = prootManager.rootfsDirFor(distroId)
        if (!isRootfsComplete(rootfs)) {
            throw IllegalStateException("Rootfs for distro '$distroId' is not installed.")
        }
        val cleanName = (name?.trim()?.takeIf { it.isNotEmpty() } ?: distroId)
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
        val meta = prootManager.readOciMetadata(distroId)
        val mergedEnv = LinkedHashMap<String, String>()
        meta?.env?.forEach { entry ->
            val eq = entry.indexOf('=')
            if (eq > 0) mergedEnv[entry.substring(0, eq)] = entry.substring(eq + 1)
        }
        val effectiveWorkdir = meta?.workingDir?.ifEmpty { "/" } ?: "/"
        val effectiveUser = meta?.user.orEmpty()
        val trimmedCmd = commandOverride?.trim()?.takeIf { it.isNotEmpty() }
        val shellCmd = trimmedCmd ?: assembleEffectiveShellCommand(
            entrypointOverride = null,
            commandOverride = null,
            imageEntrypoint = meta?.entrypoint.orEmpty(),
            imageCmd = meta?.cmd.orEmpty(),
            serviceLabel = cleanName,
        )
        val remapLow = ports.any { it.target in 1..1023 } || meta?.exposedPorts.orEmpty().any { it in 1..1023 }
        val effectivePorts = if (ports.isNotEmpty()) {
            ports
        } else {
            meta?.exposedPorts.orEmpty().distinct().sorted().mapNotNull { exp ->
                when {
                    exp in 1..1023 -> ComposePortMapping(published = exp + 2000, target = exp)
                    exp in 1024..65535 -> ComposePortMapping(published = exp, target = exp)
                    else -> null
                }
            }
        }
        val spec = OciContainerSpec(
            id = cleanName,
            name = cleanName,
            distroId = distroId,
            imageRef = meta?.imageRef?.takeIf { it.isNotBlank() } ?: distroId,
            command = shellCmd,
            workdir = effectiveWorkdir,
            user = effectiveUser,
            env = mergedEnv,
            ports = effectivePorts,
            remapLowPorts = remapLow,
        )
        val registered = registerContainer(spec)
        return if (autoStart) startContainer(spec.id) else registered
    }

    fun startContainer(idOrName: String): OciContainerStatus {
        val spec = resolveContainer(idOrName)?.spec
            ?: throw IllegalArgumentException("No container '$idOrName' found.")
        synchronized(lock) {
            if (processes.containsKey(spec.id)) {
                return _containers.value.getValue(spec.id)
            }
            val rootfs = prootManager.rootfsDirFor(spec.distroId)
            if (!isRootfsComplete(rootfs)) {
                throw IllegalStateException("Rootfs for distro '${spec.distroId}' is not installed.")
            }

            val guestUser = prootManager.resolveGuestUserInRootfs(rootfs, spec.user)
            val starting = OciContainerStatus(
                spec = spec,
                state = OciContainerState.STARTING,
                startedAtMs = System.currentTimeMillis(),
            )
            _containers.update { it + (spec.id to starting) }
            persistRegistryLocked()

            val activeRelays = ArrayList<LoopbackPortRelay>()
            try {
                for (pm in spec.ports) {
                    if (!pm.protocol.equals("tcp", ignoreCase = true)) continue
                    val actualGuestPort = if (pm.target < 1024 && spec.remapLowPorts) pm.target + 2000 else pm.target
                    if (pm.published != actualGuestPort) {
                        val relay = LoopbackPortRelay(pm.hostIp, pm.published, actualGuestPort)
                        relay.start()
                        activeRelays.add(relay)
                    }
                }

                val launchReq = OciProcessLaunchRequest(
                    containerName = spec.name,
                    distroId = spec.distroId,
                    rootfsDir = rootfs,
                    shellCommand = spec.command,
                    workdir = spec.workdir.ifBlank { "/" },
                    guestUser = guestUser,
                    env = spec.env,
                    extraBinds = spec.binds,
                    remapLowPorts = spec.remapLowPorts,
                )
                val process = if (processLauncher != null) {
                    processLauncher.invoke(launchReq)
                } else {
                    prootManager.startCommandInRootfs(
                        rootfsDir = rootfs,
                        command = launchReq.shellCommand,
                        distroId = spec.distroId,
                        guestUser = guestUser,
                        workdir = launchReq.workdir,
                        extraBinds = launchReq.extraBinds,
                        extraEnv = launchReq.env,
                        loginShell = false,
                        remapLowPortsOverride = spec.remapLowPorts,
                    )
                }

                processes[spec.id] = process
                portRelays[spec.id] = activeRelays
                val running = starting.copy(state = OciContainerState.RUNNING, errorMessage = null)
                _containers.update { it + (spec.id to running) }
                persistRegistryLocked()

                val logFile = logFileFor(spec.id).apply {
                    parentFile?.mkdirs()
                    writeText("", Charsets.UTF_8)
                }
                Thread({
                    try {
                        process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                            appendLogLine(logFile, line)
                        }
                    } catch (_: Exception) {
                    }
                    val exit = try {
                        process.waitFor()
                    } catch (_: Exception) {
                        -1
                    }
                    val expectedStop: Boolean
                    synchronized(lock) {
                        processes.remove(spec.id)
                        portRelays.remove(spec.id)?.forEach { runCatching { it.close() } }
                        val cur = _containers.value[spec.id]
                        expectedStop = cur == null || cur.state == OciContainerState.STOPPED
                        if (cur != null) {
                            val nextState = when {
                                expectedStop -> OciContainerState.STOPPED
                                exit == 0 -> OciContainerState.EXITED
                                else -> OciContainerState.ERROR
                            }
                            val errMsg = if (nextState == OciContainerState.ERROR) {
                                "Exited with code $exit"
                            } else {
                                null
                            }
                            _containers.update {
                                it + (spec.id to cur.copy(state = nextState, lastExitCode = exit, errorMessage = errMsg))
                            }
                            persistRegistryLocked()
                        }
                    }
                    if (!expectedStop) {
                        Log.d(TAG, "Container ${spec.name} exited with code $exit")
                    }
                }, "oci-container-${spec.id}").apply {
                    isDaemon = true
                    start()
                }

                return running
            } catch (e: Exception) {
                activeRelays.forEach { runCatching { it.close() } }
                val failed = starting.copy(state = OciContainerState.ERROR, errorMessage = e.message ?: "Launch failed")
                _containers.update { it + (spec.id to failed) }
                persistRegistryLocked()
                throw e
            }
        }
    }

    /**
     * Stop or kill a running container and reap all descendant PRoot tracees via `/proc/<pid>/stat`
     * so background daemons do not orphan onto Android `init` holding listening ports (#863).
     */
    fun stopContainer(idOrName: String, forceKill: Boolean = false) {
        val status = resolveContainer(idOrName) ?: return
        val id = status.spec.id
        val proc: Process?
        synchronized(lock) {
            _containers.update { current ->
                val cur = current[id] ?: return@update current
                current + (id to cur.copy(state = OciContainerState.STOPPED))
            }
            persistRegistryLocked()
            portRelays.remove(id)?.forEach { runCatching { it.close() } }
            proc = processes.remove(id)
        }
        if (proc == null) return

        val launcherPid = pidOf(proc) ?: -1
        val tracees = if (launcherPid > 0) descendantPids(launcherPid) else emptyList()

        if (forceKill) {
            proc.destroyForcibly()
            runCatching { proc.waitFor(1, TimeUnit.SECONDS) }
            tracees.forEach { pid -> runCatching { android.os.Process.killProcess(pid) } }
        } else {
            proc.destroy()
            val exited = try {
                proc.waitFor(3, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                false
            }
            if (!exited) {
                proc.destroyForcibly()
            }
            if (tracees.isNotEmpty()) {
                tracees.forEach { pid -> runCatching { android.os.Process.sendSignal(pid, 15) } }
                try {
                    Thread.sleep(250)
                } catch (_: InterruptedException) {
                }
                tracees.forEach { pid -> runCatching { android.os.Process.killProcess(pid) } }
            }
        }
    }

    fun removeContainer(idOrName: String, force: Boolean = false): Boolean {
        val status = resolveContainer(idOrName) ?: return false
        if (status.state == OciContainerState.RUNNING || status.state == OciContainerState.STARTING) {
            if (!force) {
                throw IllegalStateException("Container '${status.spec.name}' is running; stop it first or pass -f.")
            }
            stopContainer(status.spec.id, forceKill = true)
        }
        synchronized(lock) {
            _containers.update { it - status.spec.id }
            persistRegistryLocked()
        }
        runCatching { logFileFor(status.spec.id).delete() }
        return true
    }

    fun stopContainersForDistro(distroId: String) {
        val matching = _containers.value.values.filter { it.spec.distroId == distroId }.map { it.spec.id }
        for (id in matching) {
            stopContainer(id, forceKill = true)
        }
    }

    fun stopAll() {
        val ids = synchronized(lock) { processes.keys.toList() }
        ids.forEach { stopContainer(it, forceKill = true) }
    }

    fun readLogs(idOrName: String, tailLines: Int = 200): List<String> {
        val status = resolveContainer(idOrName)
            ?: throw IllegalArgumentException("No container '$idOrName' found.")
        val f = logFileFor(status.spec.id)
        if (!f.isFile) return emptyList()
        val lines = runCatching { f.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        return if (tailLines > 0 && lines.size > tailLines) lines.takeLast(tailLines) else lines
    }

    fun resolveContainer(idOrName: String): OciContainerStatus? {
        val trimmed = idOrName.trim()
        val map = _containers.value
        map[trimmed]?.let { return it }
        return map.values.firstOrNull {
            it.spec.name == trimmed || it.spec.id.startsWith(trimmed)
        }
    }

    /**
     * Walk `<procRoot>/<pid>/stat` and `<procRoot>/<pid>/cmdline` starting at the container's
     * launcher PID and return the container's live `/proc` process subtree in BFS order (#863).
     */
    fun listContainerProcesses(
        idOrName: String,
        procRoot: File = File("/proc"),
        rootPidOverride: Int? = null,
    ): List<OciContainerProcess> {
        val status = resolveContainer(idOrName)
            ?: throw IllegalArgumentException("No container '$idOrName' found.")
        val rootPid = rootPidOverride ?: synchronized(lock) { processes[status.spec.id] }?.let { pidOf(it) }
            ?: return emptyList()
        if (rootPid <= 0) return emptyList()

        data class RawProc(val pid: Int, val ppid: Int, val state: String, val comm: String, val cmdline: String)

        val procDirs = procRoot.listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) }
            ?: return emptyList()
        val byPid = HashMap<Int, RawProc>(procDirs.size)
        val childrenOf = HashMap<Int, MutableList<Int>>()

        for (dir in procDirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            val statText = runCatching { File(dir, "stat").readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val openParen = statText.indexOf('(')
            val closeParen = statText.lastIndexOf(')')
            if (openParen < 0 || closeParen <= openParen) continue
            val comm = statText.substring(openParen + 1, closeParen)
            val fields = statText.substring(closeParen + 1).trim().split(Regex("\\s+"))
            val state = fields.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: "?"
            val ppid = fields.getOrNull(1)?.toIntOrNull() ?: continue
            val cmdBytes = runCatching { File(dir, "cmdline").readBytes() }.getOrDefault(ByteArray(0))
            val cmdline = if (cmdBytes.isNotEmpty()) {
                cmdBytes.toString(Charsets.UTF_8)
                    .trimEnd('\u0000')
                    .split('\u0000')
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
            } else {
                ""
            }
            byPid[pid] = RawProc(pid = pid, ppid = ppid, state = state, comm = comm, cmdline = cmdline)
            childrenOf.getOrPut(ppid) { mutableListOf() }.add(pid)
        }

        childrenOf.values.forEach { it.sort() }
        val out = ArrayList<OciContainerProcess>()
        val visited = HashSet<Int>()
        val queue = ArrayDeque<Int>().apply { add(rootPid) }
        while (queue.isNotEmpty()) {
            val pid = queue.removeFirst()
            if (!visited.add(pid)) continue
            val raw = byPid[pid]
            if (raw != null) {
                out.add(
                    OciContainerProcess(
                        pid = raw.pid,
                        ppid = raw.ppid,
                        state = raw.state,
                        command = raw.cmdline.ifBlank { "[${raw.comm}]" },
                    ),
                )
            }
            childrenOf[pid]?.forEach { child -> queue.add(child) }
        }
        return out
    }

    // ---- Docker Compose operations ----

    suspend fun composeBuild(
        projectSpec: ComposeProjectSpec,
        selectedServices: List<String> = emptyList(),
        onLog: (String) -> Unit = {},
    ): Map<String, String> {
        val builder = createDockerfileBuilder()
        val order = projectSpec.startupOrder(selectedServices.takeIf { it.isNotEmpty() })
        val builtDistros = LinkedHashMap<String, String>()
        for (svcName in order) {
            val svc = projectSpec.services.getValue(svcName)
            val buildSpec = svc.build ?: continue
            val tag = svc.image ?: "${projectSpec.projectName}-$svcName:latest"
            val ctxDir = buildSpec.resolveContextDir(projectSpec.projectDir)
            val df = buildSpec.resolveDockerfile(projectSpec.projectDir)
            onLog("==> Building service '$svcName' (${df.name} in ${ctxDir.name}) -> $tag\n")
            val res = builder.build(
                request = OciBuildRequest(
                    contextDir = ctxDir,
                    dockerfile = df,
                    tag = tag,
                    targetStage = buildSpec.target,
                    buildArgs = buildSpec.args,
                    makeActive = false,
                ),
                onLog = onLog,
            )
            builtDistros[svcName] = res.distroId
        }
        return builtDistros
    }

    suspend fun composeUp(
        projectSpec: ComposeProjectSpec,
        selectedServices: List<String> = emptyList(),
        forceBuild: Boolean = false,
        onLog: (String) -> Unit = {},
    ): List<OciContainerStatus> {
        val order = projectSpec.startupOrder(selectedServices.takeIf { it.isNotEmpty() })
        val builder = createDockerfileBuilder()
        val serviceDistroIds = LinkedHashMap<String, String>()

        // 1. Ensure each service's rootfs is built or pulled.
        for (svcName in order) {
            val svc = projectSpec.services.getValue(svcName)
            val tag = svc.image ?: "${projectSpec.projectName}-$svcName:latest"
            val slug = DockerfileParser.slugForTag(DockerfileParser.canonicalTag(tag))
            val alreadyInstalled = prootManager.isRootfsInstalledFor(slug)

            if (svc.build != null && (forceBuild || !alreadyInstalled)) {
                val ctxDir = svc.build.resolveContextDir(projectSpec.projectDir)
                val df = svc.build.resolveDockerfile(projectSpec.projectDir)
                onLog("==> Building service '$svcName' -> $tag\n")
                val res = builder.build(
                    request = OciBuildRequest(
                        contextDir = ctxDir,
                        dockerfile = df,
                        tag = tag,
                        distroIdOverride = slug,
                        targetStage = svc.build.target,
                        buildArgs = svc.build.args,
                        makeActive = false,
                    ),
                    onLog = onLog,
                )
                serviceDistroIds[svcName] = res.distroId
            } else if (!alreadyInstalled) {
                val imageToPull = svc.image
                    ?: throw OciBuildException("Service '$svcName' has neither an installed rootfs nor an image reference.")
                onLog("==> Pulling service '$svcName' ($imageToPull) -> $slug\n")
                val prevActive = prootManager.activeDistroId
                prootManager.pullOciRootfs(
                    imageReference = imageToPull,
                    id = slug,
                    label = "$imageToPull (${projectSpec.projectName}/$svcName)",
                    ociClient = ociClient,
                )
                if (DistroCatalog.lookup(prevActive) != null && prootManager.isRootfsInstalledFor(prevActive)) {
                    prootManager.setActiveDistroId(prevActive)
                }
                if (!prootManager.isRootfsInstalledFor(slug)) {
                    throw OciBuildException("Failed to pull image '$imageToPull' for service '$svcName'.")
                }
                serviceDistroIds[svcName] = slug
            } else {
                serviceDistroIds[svcName] = slug
            }
        }

        // 2. Write `/etc/hosts` loopback aliases for all project services into each service rootfs.
        val allServiceNames = projectSpec.services.keys
        for ((_, distroId) in serviceDistroIds) {
            ComposeFileParser.applyComposeHostsBlock(
                rootfsDir = prootManager.rootfsDirFor(distroId),
                projectName = projectSpec.projectName,
                serviceNames = allServiceNames,
            )
        }

        // 3. Warn if two services in the same Compose stack bind the same internal target port.
        val internalPortOwners = HashMap<Int, String>()
        for (svcName in order) {
            val svc = projectSpec.services.getValue(svcName)
            for (pm in svc.ports) {
                val prev = internalPortOwners.put(pm.target, svcName)
                if (prev != null && prev != svcName) {
                    onLog(
                        "warning: services '$prev' and '$svcName' both target internal port ${pm.target}; " +
                            "unrooted PRoot shares Android's loopback namespace so configure distinct internal listening ports.\n",
                    )
                }
            }
        }

        // 4. Register and start each service in dependency order.
        val started = ArrayList<OciContainerStatus>(order.size)
        for (svcName in order) {
            val svc = projectSpec.services.getValue(svcName)
            val distroId = serviceDistroIds.getValue(svcName)
            val containerSpec = buildServiceContainerSpec(projectSpec, svc, distroId)
            registerContainer(containerSpec)
            onLog("==> Starting ${containerSpec.name} ($distroId)\n")
            started.add(startContainer(containerSpec.id))
        }
        return started
    }

    fun composeStop(projectName: String, selectedServices: List<String> = emptyList(), forceKill: Boolean = false): List<String> {
        val matching = containersForProject(projectName, selectedServices).reversed()
        for (c in matching) {
            stopContainer(c.spec.id, forceKill = forceKill)
        }
        return matching.map { it.spec.name }
    }

    fun composeDown(
        projectName: String,
        removeVolumes: Boolean = false,
        removeImages: Boolean = false,
    ): List<String> {
        val matching = containersForProject(projectName, emptyList()).reversed()
        val removedNames = ArrayList<String>(matching.size)
        val distroIds = LinkedHashSet<String>()
        for (c in matching) {
            distroIds.add(c.spec.distroId)
            removeContainer(c.spec.id, force = true)
            removedNames.add(c.spec.name)
        }
        if (removeVolumes) {
            val projVolDir = File(volumesBaseDir, ComposeFileParser.sanitizeProjectName(projectName))
            if (projVolDir.exists()) {
                forceDeleteRecursively(projVolDir)
            }
        }
        if (removeImages) {
            for (distroId in distroIds) {
                if (distroId != prootManager.activeDistroId && !DistroCatalog.isBuiltin(distroId)) {
                    prootManager.deleteDistro(distroId)
                }
            }
        }
        return removedNames
    }

    fun containersForProject(projectName: String, selectedServices: List<String> = emptyList()): List<OciContainerStatus> {
        val cleanProj = ComposeFileParser.sanitizeProjectName(projectName)
        return _containers.value.values.filter { st ->
            st.spec.composeProject == cleanProj &&
                (selectedServices.isEmpty() || st.spec.composeService in selectedServices)
        }
    }

    private fun buildServiceContainerSpec(
        projectSpec: ComposeProjectSpec,
        svc: ComposeServiceSpec,
        distroId: String,
    ): OciContainerSpec {
        val meta = prootManager.readOciMetadata(distroId)
        val mergedEnv = LinkedHashMap<String, String>()
        meta?.env?.forEach { entry ->
            val eq = entry.indexOf('=')
            if (eq > 0) mergedEnv[entry.substring(0, eq)] = entry.substring(eq + 1)
        }
        mergedEnv.putAll(svc.environment)

        val effectiveWorkdir = svc.workingDir?.takeIf { it.isNotBlank() }
            ?: meta?.workingDir?.takeIf { it.isNotBlank() }
            ?: "/"
        val effectiveUser = svc.user?.takeIf { it.isNotBlank() }
            ?: meta?.user?.takeIf { it.isNotBlank() }
            ?: ""

        val shellCmd = assembleEffectiveShellCommand(
            entrypointOverride = svc.entrypoint,
            commandOverride = svc.command,
            imageEntrypoint = meta?.entrypoint.orEmpty(),
            imageCmd = meta?.cmd.orEmpty(),
            serviceLabel = "${projectSpec.projectName}/${svc.name}",
        )

        val binds = svc.volumes.map { vm ->
            val hostDir = if (vm.isNamedVolume) {
                File(volumesBaseDir, "${projectSpec.projectName}/${vm.source}").apply { mkdirs() }
            } else {
                val f = File(vm.source)
                (if (f.isAbsolute) f else File(projectSpec.projectDir, vm.source)).canonicalFile.apply {
                    if (!exists()) mkdirs()
                }
            }
            CustomBind(host = hostDir.absolutePath, guest = vm.target)
        }

        val needsLowPortRemap = svc.ports.any { it.target in 1..1023 } ||
            meta?.exposedPorts.orEmpty().any { it in 1..1023 }
        val containerName = svc.containerName ?: "${projectSpec.projectName}-${svc.name}"
        val id = "compose-${projectSpec.projectName}-${svc.name}"
        return OciContainerSpec(
            id = id,
            name = containerName,
            distroId = distroId,
            imageRef = svc.image ?: meta?.imageRef ?: distroId,
            command = shellCmd,
            workdir = effectiveWorkdir,
            user = effectiveUser,
            env = mergedEnv,
            binds = binds,
            ports = svc.ports,
            remapLowPorts = needsLowPortRemap,
            composeProject = projectSpec.projectName,
            composeService = svc.name,
            composeFile = projectSpec.composeFile.absolutePath,
        )
    }

    internal fun assembleEffectiveShellCommand(
        entrypointOverride: List<String>?,
        commandOverride: List<String>?,
        imageEntrypoint: List<String>,
        imageCmd: List<String>,
        serviceLabel: String,
    ): String {
        val ep = entrypointOverride ?: imageEntrypoint
        val cmd = commandOverride ?: if (entrypointOverride != null) emptyList() else imageCmd
        val combined = ep + cmd
        if (combined.isEmpty()) {
            throw OciBuildException("Container '$serviceLabel' defines no ENTRYPOINT, CMD, or command.")
        }
        if (combined.size == 3 && combined[0] == "/bin/sh" && combined[1] == "-c") {
            return combined[2]
        }
        return combined.joinToString(" ") { posixShellQuote(it) }
    }

    // ---- Guest / MCP CLI dispatcher (`docker ...` / `docker compose ...`) ----

    suspend fun executeCli(
        callerDistroId: String,
        guestCwd: String,
        args: List<String>,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Int {
        if (args.isEmpty() || args[0] == "--help" || args[0] == "-h" || args[0] == "help") {
            onStdout(CLI_HELP_TEXT)
            return 0
        }
        return try {
            when (val sub = args[0]) {
                "version", "--version", "-v" -> {
                    onStdout("Haven Daemonless OCI Engine (PRoot / chroot-ng, #863)\n")
                    0
                }
                "pull" -> cliPull(args.drop(1), onStdout, onStderr)
                "build" -> cliBuild(callerDistroId, guestCwd, args.drop(1), onStdout, onStderr)
                "images" -> cliImages(onStdout)
                "image" -> {
                    val rest = args.drop(1)
                    when (rest.firstOrNull()) {
                        "ls", "list", null -> cliImages(onStdout)
                        "rm" -> cliRmi(rest.drop(1), onStdout, onStderr)
                        else -> {
                            onStderr("docker image: unsupported subcommand '${rest.first()}'\n")
                            1
                        }
                    }
                }
                "rmi" -> cliRmi(args.drop(1), onStdout, onStderr)
                "run" -> cliRun(callerDistroId, guestCwd, args.drop(1), onStdout, onStderr)
                "ps" -> cliPs(args.drop(1), onStdout)
                "start" -> cliLifecycle("start", args.drop(1), onStdout, onStderr)
                "stop" -> cliLifecycle("stop", args.drop(1), onStdout, onStderr)
                "kill" -> cliLifecycle("kill", args.drop(1), onStdout, onStderr)
                "restart" -> cliLifecycle("restart", args.drop(1), onStdout, onStderr)
                "rm" -> cliRm(args.drop(1), onStdout, onStderr)
                "logs" -> cliLogs(args.drop(1), onStdout, onStderr)
                "top" -> cliTop(args.drop(1), onStdout, onStderr)
                "compose" -> cliCompose(callerDistroId, guestCwd, args.drop(1), onStdout, onStderr)
                else -> {
                    onStderr("docker: unknown command '$sub'. Run 'docker --help' for usage.\n")
                    1
                }
            }
        } catch (e: Exception) {
            onStderr("docker: ${e.message ?: e.javaClass.simpleName}\n")
            1
        }
    }

    private suspend fun cliPull(
        args: List<String>,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Int {
        var imageRef: String? = null
        var slugOverride: String? = null
        var archOverride: Arch? = null
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "--id" -> slugOverride = args.getOrNull(++i)
                "--platform", "--arch" -> {
                    val raw = args.getOrNull(++i).orEmpty().substringAfterLast('/')
                    archOverride = when (raw.lowercase(Locale.ROOT)) {
                        "arm64", "aarch64" -> Arch.AARCH64
                        "amd64", "x86_64" -> Arch.X86_64
                        "arm", "armv7", "armhf" -> Arch.ARM
                        else -> throw IllegalArgumentException("Unsupported platform/arch '$raw'")
                    }
                }
                else -> if (!a.startsWith("-")) imageRef = a
            }
            i++
        }
        val target = imageRef ?: run {
            onStderr("Usage: docker pull [--id <distro-slug>] [--platform linux/<arch>] <image[:tag]>\n")
            return 1
        }
        val parsed = OciImageRef.parse(target)
        val slug = slugOverride ?: parsed.suggestedDistroSlug()
        onStdout("Pulling ${parsed.canonicalDisplay()} into rootfs '$slug'...\n")
        val prevActive = prootManager.activeDistroId
        prootManager.pullOciRootfs(
            imageReference = target,
            id = slug,
            archOverride = archOverride,
            ociClient = ociClient,
        )
        if (DistroCatalog.lookup(prevActive) != null && prootManager.isRootfsInstalledFor(prevActive)) {
            prootManager.setActiveDistroId(prevActive)
        }
        if (!prootManager.isRootfsInstalledFor(slug)) {
            onStderr("Failed to pull '$target'.\n")
            return 1
        }
        onStdout("Pulled ${parsed.canonicalDisplay()} -> distro '$slug'\n")
        return 0
    }

    private suspend fun cliBuild(
        callerDistroId: String,
        guestCwd: String,
        args: List<String>,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Int {
        var tag = "local:latest"
        var dockerfileArg: String? = null
        var targetStage: String? = null
        val buildArgs = LinkedHashMap<String, String>()
        var contextArg: String? = null
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "-t", "--tag" -> tag = args.getOrNull(++i) ?: throw IllegalArgumentException("$a requires a value")
                "-f", "--file" -> dockerfileArg = args.getOrNull(++i) ?: throw IllegalArgumentException("$a requires a path")
                "--target" -> targetStage = args.getOrNull(++i) ?: throw IllegalArgumentException("--target requires a stage")
                "--build-arg" -> {
                    val kv = args.getOrNull(++i) ?: throw IllegalArgumentException("--build-arg requires KEY=VALUE")
                    val eq = kv.indexOf('=')
                    if (eq > 0) buildArgs[kv.substring(0, eq)] = kv.substring(eq + 1)
                }
                "--no-cache", "--pull" -> Unit
                else -> {
                    if (a.startsWith("--tag=")) tag = a.removePrefix("--tag=")
                    else if (a.startsWith("--file=")) dockerfileArg = a.removePrefix("--file=")
                    else if (a.startsWith("--target=")) targetStage = a.removePrefix("--target=")
                    else if (a.startsWith("--build-arg=")) {
                        val kv = a.removePrefix("--build-arg=")
                        val eq = kv.indexOf('=')
                        if (eq > 0) buildArgs[kv.substring(0, eq)] = kv.substring(eq + 1)
                    } else if (!a.startsWith("-")) {
                        contextArg = a
                    }
                }
            }
            i++
        }
        val rawCtx = contextArg ?: run {
            onStderr("Usage: docker build [-t <name:tag>] [-f <Dockerfile>] [--target <stage>] [--build-arg K=V] <context>\n")
            return 1
        }
        val hostContextDir = OciGuestPathResolver.resolveToHostFile(
            prootManager = prootManager,
            callerDistroId = callerDistroId,
            guestPath = rawCtx,
            guestCwd = guestCwd,
        )
        val hostDockerfile = if (dockerfileArg != null) {
            OciGuestPathResolver.resolveToHostFile(
                prootManager = prootManager,
                callerDistroId = callerDistroId,
                guestPath = dockerfileArg,
                guestCwd = guestCwd,
            )
        } else {
            File(hostContextDir, "Dockerfile")
        }

        val res = createDockerfileBuilder().build(
            request = OciBuildRequest(
                contextDir = hostContextDir,
                dockerfile = hostDockerfile,
                tag = tag,
                targetStage = targetStage,
                buildArgs = buildArgs,
                makeActive = false,
            ),
            onLog = onStdout,
        )
        onStdout("${res.distroId}\n")
        return 0
    }

    private fun cliImages(onStdout: (String) -> Unit): Int {
        onStdout(String.format(Locale.ROOT, "%-32s %-28s %-10s %s\n", "IMAGE / LABEL", "DISTRO ID", "ARCH", "WORKDIR"))
        for (d in prootManager.installedDistros) {
            val meta = prootManager.readOciMetadata(d.id)
            val img = meta?.imageRef ?: d.label
            val arch = meta?.architecture ?: (prootManager.foreignRootfsArch(d.id)?.slug ?: (Arch.current()?.slug ?: "host"))
            val wd = meta?.workingDir?.ifEmpty { "/" } ?: "/"
            onStdout(String.format(Locale.ROOT, "%-32s %-28s %-10s %s\n", img.take(32), d.id.take(28), arch, wd))
        }
        return 0
    }

    private fun cliRmi(args: List<String>, onStdout: (String) -> Unit, onStderr: (String) -> Unit): Int {
        val force = args.contains("-f") || args.contains("--force")
        val targets = args.filterNot { it.startsWith("-") }
        if (targets.isEmpty()) {
            onStderr("Usage: docker rmi [-f] <image-or-distro-id>...\n")
            return 1
        }
        var rc = 0
        for (t in targets) {
            val distroId = resolveInstalledImageDistroId(t)
            if (distroId == null) {
                onStderr("Error: No such image or distro '$t'\n")
                rc = 1
                continue
            }
            if (DistroCatalog.isBuiltin(distroId)) {
                onStderr("Error: Refusing to delete built-in catalog distro '$distroId' via docker rmi.\n")
                rc = 1
                continue
            }
            val activeContainers = _containers.value.values.filter { it.spec.distroId == distroId }
            if (activeContainers.any { it.state == OciContainerState.RUNNING } && !force) {
                onStderr("Error: Image '$distroId' has running container(s); stop them first or pass -f.\n")
                rc = 1
                continue
            }
            activeContainers.forEach { removeContainer(it.spec.id, force = true) }
            prootManager.deleteDistro(distroId)
            onStdout("Untagged & removed: $distroId\n")
        }
        return rc
    }

    private suspend fun cliRun(
        callerDistroId: String,
        guestCwd: String,
        args: List<String>,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Int {
        var detached = false
        var name: String? = null
        var workdir: String? = null
        var user: String? = null
        val env = LinkedHashMap<String, String>()
        val binds = ArrayList<CustomBind>()
        val ports = ArrayList<ComposePortMapping>()
        var imageArg: String? = null
        val cmdArgs = ArrayList<String>()

        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (imageArg != null) {
                cmdArgs.add(a)
                i++
                continue
            }
            when (a) {
                "-d", "--detach" -> detached = true
                "--rm", "-i", "-t", "-it", "-ti" -> Unit
                "--name" -> name = args.getOrNull(++i)
                "-w", "--workdir" -> workdir = args.getOrNull(++i)
                "-u", "--user" -> user = args.getOrNull(++i)
                "-e", "--env" -> {
                    val kv = args.getOrNull(++i).orEmpty()
                    val eq = kv.indexOf('=')
                    if (eq > 0) env[kv.substring(0, eq)] = kv.substring(eq + 1)
                }
                "-v", "--volume" -> {
                    val spec = args.getOrNull(++i).orEmpty()
                    val parts = spec.split(':')
                    if (parts.size >= 2) {
                        val hostDir = OciGuestPathResolver.resolveToHostFile(
                            prootManager = prootManager,
                            callerDistroId = callerDistroId,
                            guestPath = parts[0],
                            guestCwd = guestCwd,
                        ).apply { if (!exists()) mkdirs() }
                        binds.add(CustomBind(host = hostDir.absolutePath, guest = parts[1]))
                    }
                }
                "-p", "--publish" -> {
                    val spec = args.getOrNull(++i).orEmpty()
                    val parts = spec.substringBefore('/').split(':')
                    when (parts.size) {
                        2 -> {
                            val pub = parts[0].toIntOrNull()
                            val tgt = parts[1].toIntOrNull()
                            if (pub != null && tgt != null) ports.add(ComposePortMapping(published = pub, target = tgt))
                        }
                        3 -> {
                            val pub = parts[1].toIntOrNull()
                            val tgt = parts[2].toIntOrNull()
                            if (pub != null && tgt != null) {
                                ports.add(ComposePortMapping(hostIp = parts[0], published = pub, target = tgt))
                            }
                        }
                    }
                }
                else -> if (!a.startsWith("-")) imageArg = a
            }
            i++
        }

        val targetImage = imageArg ?: run {
            onStderr("Usage: docker run -d [--name <name>] [-p host:container] [-v src:dst] [-e K=V] <image> [cmd...]\n")
            return 1
        }
        var distroId = resolveInstalledImageDistroId(targetImage)
        if (distroId == null) {
            val pullRc = cliPull(listOf(targetImage), onStdout, onStderr)
            if (pullRc != 0) return pullRc
            distroId = resolveInstalledImageDistroId(targetImage)
                ?: throw IllegalStateException("Image '$targetImage' did not register a local rootfs.")
        }

        val meta = prootManager.readOciMetadata(distroId)
        val mergedEnv = LinkedHashMap<String, String>()
        meta?.env?.forEach { entry ->
            val eq = entry.indexOf('=')
            if (eq > 0) mergedEnv[entry.substring(0, eq)] = entry.substring(eq + 1)
        }
        mergedEnv.putAll(env)

        val effectiveWorkdir = workdir ?: meta?.workingDir?.ifEmpty { "/" } ?: "/"
        val effectiveUser = user ?: meta?.user.orEmpty()
        val cmdOverride = cmdArgs.takeIf { it.isNotEmpty() }
        val shellCmd = assembleEffectiveShellCommand(
            entrypointOverride = null,
            commandOverride = cmdOverride,
            imageEntrypoint = meta?.entrypoint.orEmpty(),
            imageCmd = meta?.cmd.orEmpty(),
            serviceLabel = name ?: distroId,
        )
        val remapLow = ports.any { it.target in 1..1023 } || meta?.exposedPorts.orEmpty().any { it in 1..1023 }

        if (!detached) {
            val rootfs = prootManager.rootfsDirFor(distroId)
            val (out, code) = prootManager.runCommandInRootfs(
                rootfsDir = rootfs,
                command = shellCmd,
                distroId = distroId,
                guestUser = prootManager.resolveGuestUserInRootfs(rootfs, effectiveUser),
                workdir = effectiveWorkdir,
                extraBinds = binds,
                extraEnv = mergedEnv,
                loginShell = false,
                remapLowPortsOverride = remapLow,
                onLine = { line -> onStdout("$line\n") },
            )
            if (out.isEmpty() && code != 0) onStderr("Container exited with code $code\n")
            return code
        }

        val cleanName = (name ?: "$distroId-${System.currentTimeMillis() % 10000}")
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
        val spec = OciContainerSpec(
            id = cleanName,
            name = cleanName,
            distroId = distroId,
            imageRef = targetImage,
            command = shellCmd,
            workdir = effectiveWorkdir,
            user = effectiveUser,
            env = mergedEnv,
            binds = binds,
            ports = ports,
            remapLowPorts = remapLow,
        )
        registerContainer(spec)
        startContainer(spec.id)
        onStdout("${spec.id}\n")
        return 0
    }

    private fun cliPs(args: List<String>, onStdout: (String) -> Unit): Int {
        val showAll = args.contains("-a") || args.contains("--all")
        val items = _containers.value.values.filter { showAll || it.state == OciContainerState.RUNNING }
        onStdout(String.format(Locale.ROOT, "%-24s %-22s %-10s %-18s %s\n", "NAME", "IMAGE", "STATE", "PORTS", "COMMAND"))
        for (st in items) {
            val portsStr = st.spec.ports.joinToString(",") { "${it.published}->${it.target}" }.ifEmpty { "-" }
            onStdout(
                String.format(
                    Locale.ROOT,
                    "%-24s %-22s %-10s %-18s %s\n",
                    st.spec.name.take(24),
                    st.spec.imageRef.take(22),
                    st.state.name,
                    portsStr.take(18),
                    st.spec.command.take(40),
                ),
            )
        }
        return 0
    }

    private fun cliLifecycle(
        op: String,
        args: List<String>,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Int {
        val targets = args.filterNot { it.startsWith("-") }
        if (targets.isEmpty()) {
            onStderr("Usage: docker $op <container>...\n")
            return 1
        }
        var rc = 0
        for (t in targets) {
            val st = resolveContainer(t)
            if (st == null) {
                onStderr("Error: No such container '$t'\n")
                rc = 1
                continue
            }
            when (op) {
                "start" -> startContainer(st.spec.id)
                "stop" -> stopContainer(st.spec.id, forceKill = false)
                "kill" -> stopContainer(st.spec.id, forceKill = true)
                "restart" -> {
                    stopContainer(st.spec.id, forceKill = false)
                    startContainer(st.spec.id)
                }
            }
            onStdout("${st.spec.name}\n")
        }
        return rc
    }

    private fun cliRm(args: List<String>, onStdout: (String) -> Unit, onStderr: (String) -> Unit): Int {
        val force = args.contains("-f") || args.contains("--force")
        val targets = args.filterNot { it.startsWith("-") }
        if (targets.isEmpty()) {
            onStderr("Usage: docker rm [-f] <container>...\n")
            return 1
        }
        var rc = 0
        for (t in targets) {
            try {
                if (removeContainer(t, force = force)) {
                    onStdout("$t\n")
                } else {
                    onStderr("Error: No such container '$t'\n")
                    rc = 1
                }
            } catch (e: Exception) {
                onStderr("Error: ${e.message}\n")
                rc = 1
            }
        }
        return rc
    }

    private fun cliLogs(args: List<String>, onStdout: (String) -> Unit, onStderr: (String) -> Unit): Int {
        var tail = 200
        var target: String? = null
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "--tail", "-n" -> tail = args.getOrNull(++i)?.toIntOrNull() ?: 200
                else -> if (a.startsWith("--tail=")) {
                    tail = a.removePrefix("--tail=").toIntOrNull() ?: 200
                } else if (!a.startsWith("-")) {
                    target = a
                }
            }
            i++
        }
        val name = target ?: run {
            onStderr("Usage: docker logs [--tail N] <container>\n")
            return 1
        }
        for (line in readLogs(name, tail)) {
            onStdout("$line\n")
        }
        return 0
    }

    private fun cliTop(args: List<String>, onStdout: (String) -> Unit, onStderr: (String) -> Unit): Int {
        val target = args.firstOrNull { !it.startsWith("-") } ?: run {
            onStderr("Usage: docker top <container>\n")
            return 1
        }
        val procs = listContainerProcesses(target)
        onStdout(String.format(Locale.ROOT, "%-8s %-8s %-6s %s\n", "PID", "PPID", "STAT", "CMD"))
        for (p in procs) {
            onStdout(String.format(Locale.ROOT, "%-8d %-8d %-6s %s\n", p.pid, p.ppid, p.state, p.command))
        }
        return 0
    }

    private suspend fun cliCompose(
        callerDistroId: String,
        guestCwd: String,
        args: List<String>,
        onStdout: (String) -> Unit,
        onStderr: (String) -> Unit,
    ): Int {
        var composeFileArg: String? = null
        var projectNameOverride: String? = null
        var idx = 0
        while (idx < args.size) {
            when (val a = args[idx]) {
                "-f", "--file" -> composeFileArg = args.getOrNull(++idx)
                "-p", "--project-name" -> projectNameOverride = args.getOrNull(++idx)
                else -> if (a.startsWith("--file=")) {
                    composeFileArg = a.removePrefix("--file=")
                } else if (a.startsWith("--project-name=")) {
                    projectNameOverride = a.removePrefix("--project-name=")
                } else {
                    break
                }
            }
            idx++
        }

        val action = args.getOrNull(idx) ?: run {
            onStdout(COMPOSE_HELP_TEXT)
            return 0
        }
        if (action == "--help" || action == "-h" || action == "help") {
            onStdout(COMPOSE_HELP_TEXT)
            return 0
        }
        val actionArgs = args.drop(idx + 1)

        val hostCwd = OciGuestPathResolver.resolveToHostFile(
            prootManager = prootManager,
            callerDistroId = callerDistroId,
            guestPath = guestCwd,
            guestCwd = "/",
        )
        val composeFile = if (composeFileArg != null) {
            OciGuestPathResolver.resolveToHostFile(
                prootManager = prootManager,
                callerDistroId = callerDistroId,
                guestPath = composeFileArg,
                guestCwd = guestCwd,
            )
        } else {
            ComposeFileParser.resolveComposeFile(hostCwd)
        }
        val projectSpec = ComposeFileParser.parseFile(
            composeFile = composeFile,
            projectNameOverride = projectNameOverride,
        )

        return when (action) {
            "build" -> {
                val svcs = actionArgs.filterNot { it.startsWith("-") }
                composeBuild(projectSpec, svcs, onStdout)
                0
            }
            "up" -> {
                val detached = actionArgs.contains("-d") || actionArgs.contains("--detach")
                val forceBuild = actionArgs.contains("--build")
                val svcs = actionArgs.filterNot { it.startsWith("-") }
                val started = composeUp(projectSpec, svcs, forceBuild = forceBuild, onLog = onStdout)
                if (!detached) {
                    onStdout("Started ${started.size} service(s). Streaming logs (press Ctrl+C to detach; use 'docker compose down' to stop)...\n")
                    streamProjectLogsUntilStopped(projectSpec.projectName, started.map { it.spec.id }, onStdout)
                }
                0
            }
            "stop" -> {
                val svcs = actionArgs.filterNot { it.startsWith("-") }
                val stopped = composeStop(projectSpec.projectName, svcs, forceKill = false)
                stopped.forEach { onStdout("Stopped $it\n") }
                0
            }
            "kill" -> {
                val svcs = actionArgs.filterNot { it.startsWith("-") }
                val killed = composeStop(projectSpec.projectName, svcs, forceKill = true)
                killed.forEach { onStdout("Killed $it\n") }
                0
            }
            "start" -> {
                val svcs = actionArgs.filterNot { it.startsWith("-") }
                val targets = containersForProject(projectSpec.projectName, svcs)
                for (c in targets) {
                    startContainer(c.spec.id)
                    onStdout("Started ${c.spec.name}\n")
                }
                0
            }
            "restart" -> {
                val svcs = actionArgs.filterNot { it.startsWith("-") }
                val targets = containersForProject(projectSpec.projectName, svcs)
                for (c in targets) {
                    stopContainer(c.spec.id, forceKill = false)
                    startContainer(c.spec.id)
                    onStdout("Restarted ${c.spec.name}\n")
                }
                0
            }
            "down" -> {
                val removeVols = actionArgs.contains("-v") || actionArgs.contains("--volumes")
                val removeImgs = actionArgs.contains("--rmi")
                val removed = composeDown(
                    projectName = projectSpec.projectName,
                    removeVolumes = removeVols,
                    removeImages = removeImgs,
                )
                removed.forEach { onStdout("Removed $it\n") }
                0
            }
            "ps" -> {
                val list = containersForProject(projectSpec.projectName)
                onStdout(String.format(Locale.ROOT, "%-26s %-16s %-10s %s\n", "NAME", "SERVICE", "STATE", "PORTS"))
                for (st in list) {
                    val p = st.spec.ports.joinToString(",") { "${it.published}->${it.target}" }.ifEmpty { "-" }
                    onStdout(
                        String.format(
                            Locale.ROOT,
                            "%-26s %-16s %-10s %s\n",
                            st.spec.name.take(26),
                            st.spec.composeService.orEmpty().take(16),
                            st.state.name,
                            p,
                        ),
                    )
                }
                0
            }
            "logs" -> {
                var tail = 100
                val svcs = ArrayList<String>()
                var i = 0
                while (i < actionArgs.size) {
                    when (val a = actionArgs[i]) {
                        "--tail", "-n" -> tail = actionArgs.getOrNull(++i)?.toIntOrNull() ?: 100
                        else -> if (a.startsWith("--tail=")) {
                            tail = a.removePrefix("--tail=").toIntOrNull() ?: 100
                        } else if (!a.startsWith("-")) {
                            svcs.add(a)
                        }
                    }
                    i++
                }
                val list = containersForProject(projectSpec.projectName, svcs)
                for (st in list) {
                    val prefix = st.spec.composeService ?: st.spec.name
                    for (line in readLogs(st.spec.id, tail)) {
                        onStdout("$prefix | $line\n")
                    }
                }
                0
            }
            else -> {
                onStderr("docker compose: unsupported subcommand '$action'\n")
                1
            }
        }
    }

    private fun streamProjectLogsUntilStopped(
        projectName: String,
        containerIds: List<String>,
        onStdout: (String) -> Unit,
    ) {
        val offsets = HashMap<String, Long>()
        while (true) {
            var anyRunning = false
            for (cid in containerIds) {
                val st = _containers.value[cid] ?: continue
                if (st.state == OciContainerState.RUNNING || st.state == OciContainerState.STARTING) {
                    anyRunning = true
                }
                val lf = logFileFor(cid)
                if (lf.isFile) {
                    val prev = offsets[cid] ?: 0L
                    val len = lf.length()
                    val startOffset = if (len < prev) 0L else prev
                    if (len > startOffset) {
                        RandomAccessFile(lf, "r").use { raf ->
                            raf.seek(startOffset)
                            val bytes = ByteArray((len - startOffset).toInt())
                            raf.readFully(bytes)
                            val prefix = st.spec.composeService ?: st.spec.name
                            val chunk = String(bytes, Charsets.UTF_8)
                            for (line in chunk.lines().dropLastWhile { it.isEmpty() }) {
                                onStdout("$prefix | $line\n")
                            }
                            offsets[cid] = raf.filePointer
                        }
                    }
                }
            }
            if (!anyRunning) break
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                break
            }
        }
        onStdout("All services in '$projectName' have exited.\n")
    }

    private fun resolveInstalledImageDistroId(refOrSlug: String): String? {
        val canonical = DockerfileParser.canonicalTag(refOrSlug)
        val slug = DockerfileParser.slugForTag(canonical)
        for (d in prootManager.installedDistros) {
            if (d.id == refOrSlug || d.id == slug) return d.id
            val meta = prootManager.readOciMetadata(d.id)
            if (meta != null && (meta.imageRef == refOrSlug || meta.imageRef == canonical)) {
                return d.id
            }
        }
        return null
    }

    // ---- Persistence & log helpers (StrictJsonParser + JsonWriter, pure JVM-testable) ----

    private fun logFileFor(containerId: String): File {
        val safe = containerId.replace(Regex("[^A-Za-z0-9._-]+"), "_")
        return File(logsDir, "$safe.log")
    }

    private fun appendLogLine(file: File, line: String) {
        synchronized(logsDir) {
            runCatching {
                file.parentFile?.mkdirs()
                if (file.isFile && file.length() > MAX_LOG_BYTES) {
                    val kept = file.readText(Charsets.UTF_8).takeLast((MAX_LOG_BYTES / 2).toInt())
                    file.writeText(kept, Charsets.UTF_8)
                }
                file.appendText(line + "\n", Charsets.UTF_8)
            }
        }
    }

    private fun loadPersistedRegistry(): Map<String, OciContainerStatus> {
        val f = registryFile
        if (!f.isFile) return emptyMap()
        return runCatching {
            val root = StrictJsonParser(f.readText(Charsets.UTF_8), allowDuplicateKeys = true)
                .parseDocument()
                .asObject("ociContainers")
            val arr = root.optArray("containers", "ociContainers").orEmpty()
            val out = LinkedHashMap<String, OciContainerStatus>(arr.size)
            for ((idx, item) in arr.withIndex()) {
                val obj = item.asObject("containers[$idx]")
                val id = obj.reqString("id", "containers[$idx]")
                val envObj = obj.optObject("env", "containers[$idx]")
                val envMap = LinkedHashMap<String, String>()
                envObj?.entries?.forEach { (k, v) -> envMap[k] = v.asString("env.$k") }
                val binds = obj.optArray("binds", "containers[$idx]")
                    ?.map { CustomBind.parse(it.asString("binds[]")) }
                    .orEmpty()
                val ports = obj.optArray("ports", "containers[$idx]")
                    ?.mapIndexed { pIdx, pVal ->
                        val po = pVal.asObject("ports[$pIdx]")
                        ComposePortMapping(
                            hostIp = po.optNullableString("hostIp", "ports[$pIdx]").orEmpty().ifEmpty { "127.0.0.1" },
                            published = po.reqInt("published", "ports[$pIdx]"),
                            target = po.reqInt("target", "ports[$pIdx]"),
                            protocol = po.optNullableString("protocol", "ports[$pIdx]").orEmpty().ifEmpty { "tcp" },
                        )
                    }.orEmpty()
                val spec = OciContainerSpec(
                    id = id,
                    name = obj.optNullableString("name", "containers[$idx]").orEmpty().ifEmpty { id },
                    distroId = obj.reqString("distroId", "containers[$idx]"),
                    imageRef = obj.optNullableString("imageRef", "containers[$idx]").orEmpty(),
                    command = obj.reqString("command", "containers[$idx]"),
                    workdir = obj.optNullableString("workdir", "containers[$idx]").orEmpty().ifEmpty { "/" },
                    user = obj.optNullableString("user", "containers[$idx]").orEmpty(),
                    env = envMap,
                    binds = binds,
                    ports = ports,
                    remapLowPorts = obj.optBoolean("remapLowPorts", "containers[$idx]") ?: false,
                    composeProject = obj.optNullableString("composeProject", "containers[$idx]")?.takeIf { it.isNotEmpty() },
                    composeService = obj.optNullableString("composeService", "containers[$idx]")?.takeIf { it.isNotEmpty() },
                    composeFile = obj.optNullableString("composeFile", "containers[$idx]")?.takeIf { it.isNotEmpty() },
                )
                out[id] = OciContainerStatus(spec = spec, state = OciContainerState.STOPPED)
            }
            out
        }.getOrElse { e ->
            Log.w(TAG, "Failed to read $f: ${e.message}")
            emptyMap()
        }
    }

    private fun persistRegistryLocked() {
        runCatching {
            val sb = StringBuilder()
            JsonWriter(sb).obj {
                field("schemaVersion", 1)
                fieldArray("containers") {
                    for (st in _containers.value.values) {
                        val s = st.spec
                        elementObj {
                            field("id", s.id)
                            field("name", s.name)
                            field("distroId", s.distroId)
                            field("imageRef", s.imageRef)
                            field("command", s.command)
                            field("workdir", s.workdir)
                            if (s.user.isNotEmpty()) field("user", s.user)
                            field("remapLowPorts", s.remapLowPorts)
                            s.composeProject?.let { field("composeProject", it) }
                            s.composeService?.let { field("composeService", it) }
                            s.composeFile?.let { field("composeFile", it) }
                            fieldObj("env") {
                                s.env.forEach { (k, v) -> field(k, v) }
                            }
                            fieldArray("binds") {
                                s.binds.forEach { element(it.spec()) }
                            }
                            fieldArray("ports") {
                                for (pm in s.ports) {
                                    elementObj {
                                        field("hostIp", pm.hostIp)
                                        field("published", pm.published)
                                        field("target", pm.target)
                                        field("protocol", pm.protocol)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            sb.append('\n')
            val f = registryFile
            f.parentFile?.mkdirs()
            f.writeText(sb.toString(), Charsets.UTF_8)
        }.onFailure { e ->
            Log.w(TAG, "Failed to persist OCI container registry: ${e.message}")
        }
    }

    // ---- /proc descendant tracee discovery (GuestServiceManager device-verified pattern) ----

    private fun descendantPids(rootPid: Int): List<Int> {
        val childrenOf = HashMap<Int, MutableList<Int>>()
        val procDirs = File("/proc").listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) }
            ?: return emptyList()
        for (dir in procDirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            val ppid = readPpid(File(dir, "stat")) ?: continue
            childrenOf.getOrPut(ppid) { mutableListOf() }.add(pid)
        }
        val out = ArrayList<Int>()
        val queue = ArrayDeque<Int>().apply { add(rootPid) }
        while (queue.isNotEmpty()) {
            childrenOf[queue.removeFirst()]?.forEach { child ->
                out.add(child)
                queue.add(child)
            }
        }
        return out
    }

    private fun pidOf(p: Process): Int? {
        runCatching {
            val m = Process::class.java.getMethod("pid")
            val v = m.invoke(p)
            if (v is Number && v.toInt() > 0) return v.toInt()
        }
        runCatching {
            val v = p.javaClass.getDeclaredField("pid").apply { isAccessible = true }.get(p)
            when (v) {
                is Int -> if (v > 0) return v
                is Long -> if (v > 0L) return v.toInt()
            }
        }
        return Regex("pid=(\\d+)").find(p.toString())?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun readPpid(statFile: File): Int? = try {
        val stat = statFile.readText()
        val afterComm = stat.substring(stat.lastIndexOf(')') + 1).trim()
        afterComm.split(' ').getOrNull(1)?.toIntOrNull()
    } catch (_: Exception) {
        null
    }

    companion object {
        private val CLI_HELP_TEXT = """
            Haven Daemonless OCI / Docker CLI (PRoot & chroot-ng, #863)

            Images & local builds:
              docker pull <image[:tag]> [--id <slug>] [--platform linux/<arch>]
              docker build [-t <name:tag>] [-f <Dockerfile>] [--target <stage>] [--build-arg K=V] <context>
              docker images
              docker rmi [-f] <image-or-distro>...

            Containers:
              docker run [-d] [--name <name>] [-p host:target] [-v src:dst] [-e K=V] [-w dir] [-u user] <image> [cmd...]
              docker ps [-a]
              docker start | stop | kill | restart <container>...
              docker rm [-f] <container>...
              docker logs [--tail N] <container>
              docker top <container>

            Docker Compose:
              docker compose [-f <file>] [-p <project>] up [-d] [--build] [service...]
              docker compose [-f <file>] [-p <project>] build [service...]
              docker compose [-f <file>] [-p <project>] ps
              docker compose [-f <file>] [-p <project>] logs [--tail N] [service...]
              docker compose [-f <file>] [-p <project>] stop | start | restart | kill [service...]
              docker compose [-f <file>] [-p <project>] down [-v|--volumes] [--rmi]
        """.trimIndent() + "\n"

        private val COMPOSE_HELP_TEXT = """
            Usage: docker compose [-f <compose.yaml>] [-p <project>] <command> [args...]

            Commands:
              up [-d] [--build] [service...]   Build/pull images and start services
              build [service...]               Build service Dockerfiles into Haven rootfses
              ps                               List project containers and port mappings
              logs [--tail N] [service...]     Show captured service logs
              stop [service...]                Stop running services gracefully
              kill [service...]                Force-kill running services
              start [service...]               Start previously created services
              restart [service...]             Restart services
              down [-v] [--rmi]                Stop and remove project containers (-v removes volumes)
        """.trimIndent() + "\n"

        /**
         * Parse comma- or whitespace-separated port mapping tokens (`published:target`,
         * `hostIp:published:target[/tcp]`, or single `port`) into validated [ComposePortMapping]s (#863).
         */
        fun parsePortMappingsSpec(specText: String): List<ComposePortMapping> {
            val tokens = specText.split(Regex("[,\\s]+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return emptyList()
            val out = ArrayList<ComposePortMapping>(tokens.size)
            for (raw in tokens) {
                val proto = if (raw.contains('/')) raw.substringAfterLast('/').lowercase(Locale.ROOT) else "tcp"
                val withoutProto = raw.substringBefore('/')
                val parts = withoutProto.split(':')
                val mapping = when (parts.size) {
                    1 -> {
                        val p = parts[0].toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid port '$raw'")
                        ComposePortMapping(published = p, target = p, protocol = proto)
                    }
                    2 -> {
                        val pub = parts[0].toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid host port in '$raw'")
                        val tgt = parts[1].toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid container port in '$raw'")
                        ComposePortMapping(published = pub, target = tgt, protocol = proto)
                    }
                    3 -> {
                        val ip = parts[0].ifEmpty { "127.0.0.1" }
                        val pub = parts[1].toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid host port in '$raw'")
                        val tgt = parts[2].toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid container port in '$raw'")
                        ComposePortMapping(hostIp = ip, published = pub, target = tgt, protocol = proto)
                    }
                    else -> throw IllegalArgumentException("Invalid port mapping '$raw'")
                }
                if (mapping.published !in 1..65535 || mapping.target !in 1..65535) {
                    throw IllegalArgumentException("Port out of 1..65535 range in '$raw'")
                }
                out.add(mapping)
            }
            return out
        }
    }
}
