package sh.haven.core.local.proot

import sh.haven.core.local.ProotManager
import sh.haven.core.local.applyPosixMode
import sh.haven.core.local.forceDeleteRecursively
import sh.haven.core.local.isWithinDir
import sh.haven.core.security.posixShellQuote
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** Thrown when parsing or executing a daemonless `Dockerfile` build fails (#863). */
class OciBuildException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class OciBuildRequest(
    val contextDir: File,
    val dockerfile: File = File(contextDir, "Dockerfile"),
    val tag: String,
    val distroIdOverride: String? = null,
    val labelOverride: String? = null,
    val targetStage: String? = null,
    val buildArgs: Map<String, String> = emptyMap(),
    val archOverride: Arch? = null,
    val allowForeignArchFallback: Boolean = true,
    val makeActive: Boolean = false,
)

data class OciBuildResult(
    val distroId: String,
    val tag: String,
    val rootfsDir: File,
    val metadata: OciImageMetadata,
)

sealed class DockerfileStep {
    data class Arg(val name: String, val defaultValue: String?) : DockerfileStep()
    data class Env(val entries: List<Pair<String, String>>) : DockerfileStep()
    data class Workdir(val path: String) : DockerfileStep()
    data class Copy(
        val sources: List<String>,
        val destination: String,
        val fromStage: String? = null,
        val chmodOctal: Int? = null,
    ) : DockerfileStep()
    data class Add(
        val sources: List<String>,
        val destination: String,
        val chmodOctal: Int? = null,
    ) : DockerfileStep()
    data class Run(
        val command: String,
        val execArgs: List<String> = emptyList(),
        val isExecForm: Boolean = false,
    ) : DockerfileStep()
    data class Cmd(
        val args: List<String>,
        val isExecForm: Boolean,
    ) : DockerfileStep()
    data class Entrypoint(
        val args: List<String>,
        val isExecForm: Boolean,
    ) : DockerfileStep()
    data class User(val userSpec: String) : DockerfileStep()
    data class Expose(val rawPorts: List<String>) : DockerfileStep()
    data class Shell(val shellArgv: List<String>) : DockerfileStep()
    data class MetadataNoop(val instruction: String, val raw: String) : DockerfileStep()
}

data class DockerfileStage(
    val index: Int,
    val baseImageRaw: String,
    val alias: String?,
    val platformRaw: String?,
    val steps: List<DockerfileStep>,
)

data class ParsedDockerfile(
    val globalArgs: Map<String, String?>,
    val stages: List<DockerfileStage>,
)

object DockerfileParser {
    private val SLUG_NON_ALLOWED = Regex("[^a-z0-9._-]+")

    /** Convert a local tag like `my-app:v1` or `fullstack_api` into a valid Haven distro slug (`oci-...`). */
    fun slugForTag(rawTag: String): String {
        val trimmed = rawTag.trim().ifEmpty { "local:latest" }
        runCatching { OciImageRef.parse(trimmed) }.getOrNull()?.let { return it.suggestedDistroSlug() }
        val normalized = trimmed.lowercase(Locale.ROOT).replace(':', '-')
        val cleaned = "oci-${normalized.replace(SLUG_NON_ALLOWED, "-").trim('-', '.', '_')}"
        return if (cleaned.length <= 4) "oci-local-latest" else cleaned.take(64)
    }

    fun canonicalTag(rawTag: String): String {
        val trimmed = rawTag.trim().ifEmpty { "local:latest" }
        val lastSlash = trimmed.lastIndexOf('/')
        val colon = trimmed.indexOf(':', startIndex = if (lastSlash >= 0) lastSlash + 1 else 0)
        return if (colon >= 0 || trimmed.contains('@')) trimmed else "$trimmed:latest"
    }

    fun parse(content: String): ParsedDockerfile {
        val logicalLines = joinLogicalLines(content)
        val globalArgs = LinkedHashMap<String, String?>()
        val stages = ArrayList<DockerfileStage>()

        var currentIndex = -1
        var currentBase = ""
        var currentAlias: String? = null
        var currentPlatform: String? = null
        var currentSteps = ArrayList<DockerfileStep>()

        fun flushStage() {
            if (currentIndex >= 0) {
                stages.add(
                    DockerfileStage(
                        index = currentIndex,
                        baseImageRaw = currentBase,
                        alias = currentAlias,
                        platformRaw = currentPlatform,
                        steps = currentSteps.toList(),
                    ),
                )
            }
        }

        for ((lineNo, rawLogical) in logicalLines) {
            val trimmed = rawLogical.trim()
            if (trimmed.isEmpty()) continue
            val firstWs = trimmed.indexOfFirst { it.isWhitespace() }
            val keyword = (if (firstWs < 0) trimmed else trimmed.substring(0, firstWs)).uppercase(Locale.ROOT)
            val rest = if (firstWs < 0) "" else trimmed.substring(firstWs).trim()

            if (keyword == "FROM") {
                flushStage()
                val tokens = splitShellTokens(rest)
                var idx = 0
                var platform: String? = null
                while (idx < tokens.size && tokens[idx].startsWith("--")) {
                    val opt = tokens[idx++]
                    if (opt.startsWith("--platform=")) {
                        platform = opt.removePrefix("--platform=").takeIf { it.isNotEmpty() }
                    }
                }
                if (idx >= tokens.size) {
                    throw OciBuildException("Dockerfile line $lineNo: FROM requires a base image reference.")
                }
                val baseImg = tokens[idx++]
                var alias: String? = null
                if (idx < tokens.size) {
                    if (!tokens[idx].equals("AS", ignoreCase = true) || idx + 1 >= tokens.size) {
                        throw OciBuildException("Dockerfile line $lineNo: invalid FROM syntax '$trimmed'.")
                    }
                    alias = tokens[idx + 1]
                }
                currentIndex = stages.size
                currentBase = baseImg
                currentAlias = alias
                currentPlatform = platform
                currentSteps = ArrayList()
                continue
            }

            if (currentIndex < 0) {
                if (keyword == "ARG") {
                    for ((k, v) in parseArgDefinitions(rest, lineNo)) {
                        globalArgs[k] = v
                    }
                    continue
                }
                throw OciBuildException("Dockerfile line $lineNo: '$keyword' cannot appear before the first FROM.")
            }

            when (keyword) {
                "ARG" -> {
                    for ((k, v) in parseArgDefinitions(rest, lineNo)) {
                        currentSteps.add(DockerfileStep.Arg(k, v))
                    }
                }
                "ENV" -> currentSteps.add(DockerfileStep.Env(parseEnvEntries(rest, lineNo)))
                "WORKDIR" -> {
                    if (rest.isEmpty()) throw OciBuildException("Dockerfile line $lineNo: WORKDIR requires a path.")
                    currentSteps.add(DockerfileStep.Workdir(unquoteSingleToken(rest)))
                }
                "COPY" -> currentSteps.add(parseCopyOrAdd(rest, lineNo, isAdd = false))
                "ADD" -> currentSteps.add(parseCopyOrAdd(rest, lineNo, isAdd = true))
                "RUN" -> {
                    val runBody = stripLeadingRunFlags(rest)
                    if (runBody.isEmpty()) throw OciBuildException("Dockerfile line $lineNo: RUN requires a command.")
                    val jsonArr = tryParseJsonStringArray(runBody)
                    if (jsonArr != null) {
                        if (jsonArr.isEmpty()) throw OciBuildException("Dockerfile line $lineNo: empty RUN [] array.")
                        currentSteps.add(
                            DockerfileStep.Run(
                                command = jsonArr.joinToString(" ") { posixShellQuote(it) },
                                execArgs = jsonArr,
                                isExecForm = true,
                            ),
                        )
                    } else {
                        currentSteps.add(DockerfileStep.Run(command = runBody, isExecForm = false))
                    }
                }
                "CMD" -> {
                    val jsonArr = tryParseJsonStringArray(rest)
                    if (jsonArr != null) {
                        currentSteps.add(DockerfileStep.Cmd(args = jsonArr, isExecForm = true))
                    } else {
                        currentSteps.add(
                            DockerfileStep.Cmd(
                                args = if (rest.isEmpty()) emptyList() else listOf("/bin/sh", "-c", rest),
                                isExecForm = false,
                            ),
                        )
                    }
                }
                "ENTRYPOINT" -> {
                    val jsonArr = tryParseJsonStringArray(rest)
                    if (jsonArr != null) {
                        currentSteps.add(DockerfileStep.Entrypoint(args = jsonArr, isExecForm = true))
                    } else {
                        currentSteps.add(
                            DockerfileStep.Entrypoint(
                                args = if (rest.isEmpty()) emptyList() else listOf("/bin/sh", "-c", rest),
                                isExecForm = false,
                            ),
                        )
                    }
                }
                "USER" -> {
                    if (rest.isEmpty()) throw OciBuildException("Dockerfile line $lineNo: USER requires a username or UID.")
                    currentSteps.add(DockerfileStep.User(unquoteSingleToken(rest)))
                }
                "EXPOSE" -> {
                    val ports = splitShellTokens(rest)
                    if (ports.isNotEmpty()) currentSteps.add(DockerfileStep.Expose(ports))
                }
                "SHELL" -> {
                    val arr = tryParseJsonStringArray(rest)
                        ?: throw OciBuildException("Dockerfile line $lineNo: SHELL requires a JSON string array.")
                    if (arr.isEmpty()) throw OciBuildException("Dockerfile line $lineNo: SHELL array cannot be empty.")
                    currentSteps.add(DockerfileStep.Shell(arr))
                }
                "LABEL", "VOLUME", "STOPSIGNAL", "HEALTHCHECK", "MAINTAINER", "ONBUILD" -> {
                    currentSteps.add(DockerfileStep.MetadataNoop(keyword, rest))
                }
                else -> throw OciBuildException("Dockerfile line $lineNo: unsupported instruction '$keyword'.")
            }
        }

        flushStage()
        if (stages.isEmpty()) {
            throw OciBuildException("Dockerfile contains no FROM instruction.")
        }
        return ParsedDockerfile(globalArgs = globalArgs, stages = stages)
    }

    /**
     * Join `\`-continued lines while skipping `#` comment lines even inside an active continuation,
     * matching Docker / BuildKit parser semantics.
     */
    private fun joinLogicalLines(content: String): List<Pair<Int, String>> {
        val out = ArrayList<Pair<Int, String>>()
        var escapeChar = '\\'
        val rawLines = content.lines()
        var current = StringBuilder()
        var startLine = 1
        var continuing = false

        for ((idx, rawLine) in rawLines.withIndex()) {
            val lineNo = idx + 1
            val trimmedStart = rawLine.trimStart()
            if (!continuing && out.isEmpty() && trimmedStart.startsWith("#")) {
                val directive = trimmedStart.removePrefix("#").trim()
                if (directive.lowercase(Locale.ROOT).startsWith("escape=")) {
                    val ch = directive.substringAfter('=').trim()
                    if (ch.length == 1 && (ch[0] == '\\' || ch[0] == '`')) {
                        escapeChar = ch[0]
                    }
                }
                continue
            }
            if (trimmedStart.startsWith("#")) {
                // Inside a continuation, Docker skips the comment line and keeps continuing.
                continue
            }
            if (!continuing && trimmedStart.isEmpty()) {
                continue
            }
            if (!continuing) {
                startLine = lineNo
            }
            val trimmedEnd = rawLine.trimEnd(' ', '\t', '\r')
            val hasContinuation = endsWithUnescapedContinuation(trimmedEnd, escapeChar)
            if (hasContinuation) {
                current.append(trimmedEnd.substring(0, trimmedEnd.length - 1))
                continuing = true
            } else {
                current.append(rawLine.trimEnd('\r'))
                out.add(startLine to current.toString())
                current = StringBuilder()
                continuing = false
            }
        }
        if (continuing && current.isNotEmpty()) {
            out.add(startLine to current.toString())
        }
        return out
    }

    private fun endsWithUnescapedContinuation(line: String, escapeChar: Char): Boolean {
        if (line.isEmpty() || line.last() != escapeChar) return false
        var count = 0
        var i = line.length - 1
        while (i >= 0 && line[i] == escapeChar) {
            count++
            i--
        }
        return count % 2 == 1
    }

    private fun parseArgDefinitions(rest: String, lineNo: Int): List<Pair<String, String?>> {
        val tokens = splitShellTokens(rest)
        if (tokens.isEmpty()) throw OciBuildException("Dockerfile line $lineNo: ARG requires a variable name.")
        return tokens.map { tok ->
            val eq = tok.indexOf('=')
            if (eq < 0) {
                tok to null
            } else {
                val k = tok.substring(0, eq)
                if (k.isEmpty()) throw OciBuildException("Dockerfile line $lineNo: invalid ARG '$tok'.")
                k to tok.substring(eq + 1)
            }
        }
    }

    private fun parseEnvEntries(rest: String, lineNo: Int): List<Pair<String, String>> {
        val trimmed = rest.trim()
        if (trimmed.isEmpty()) throw OciBuildException("Dockerfile line $lineNo: ENV requires KEY=VALUE.")
        // Determine whether this is modern `ENV K1=V1 K2=V2` or legacy `ENV KEY VALUE rest of line`.
        val firstWs = trimmed.indexOfFirst { it.isWhitespace() }
        val firstToken = if (firstWs < 0) trimmed else trimmed.substring(0, firstWs)
        if (!firstToken.contains('=')) {
            val value = if (firstWs < 0) "" else unquoteOuter(trimmed.substring(firstWs).trim())
            return listOf(firstToken to value)
        }
        val tokens = splitShellTokens(trimmed)
        return tokens.map { tok ->
            val eq = tok.indexOf('=')
            if (eq <= 0) throw OciBuildException("Dockerfile line $lineNo: invalid ENV token '$tok'.")
            tok.substring(0, eq) to tok.substring(eq + 1)
        }
    }

    private fun parseCopyOrAdd(rest: String, lineNo: Int, isAdd: Boolean): DockerfileStep {
        var remaining = rest.trim()
        var fromStage: String? = null
        var chmodOctal: Int? = null
        while (remaining.startsWith("--")) {
            val ws = remaining.indexOfFirst { it.isWhitespace() }
            val flag = if (ws < 0) remaining else remaining.substring(0, ws)
            remaining = if (ws < 0) "" else remaining.substring(ws).trimStart()
            when {
                !isAdd && flag.startsWith("--from=") -> {
                    fromStage = flag.removePrefix("--from=").takeIf { it.isNotEmpty() }
                }
                flag.startsWith("--chmod=") -> {
                    val rawMode = flag.removePrefix("--chmod=").trim()
                    chmodOctal = rawMode.toIntOrNull(8)
                        ?: throw OciBuildException("Dockerfile line $lineNo: unsupported --chmod='$rawMode' (use octal, e.g. 0755).")
                }
                flag.startsWith("--chown=") || flag == "--link" -> {
                    // Accepted for Dockerfile compatibility; PRoot maps ownership under fake_id0.
                }
                else -> throw OciBuildException("Dockerfile line $lineNo: unsupported flag '$flag'.")
            }
        }

        val paths = tryParseJsonStringArray(remaining) ?: splitShellTokens(remaining)
        if (paths.size < 2) {
            val name = if (isAdd) "ADD" else "COPY"
            throw OciBuildException("Dockerfile line $lineNo: $name requires at least one source and a destination.")
        }
        val sources = paths.dropLast(1)
        val dest = paths.last()
        return if (isAdd) {
            DockerfileStep.Add(sources = sources, destination = dest, chmodOctal = chmodOctal)
        } else {
            DockerfileStep.Copy(sources = sources, destination = dest, fromStage = fromStage, chmodOctal = chmodOctal)
        }
    }

    private fun stripLeadingRunFlags(rest: String): String {
        var s = rest.trimStart()
        while (s.startsWith("--mount=") || s.startsWith("--network=") || s.startsWith("--security=")) {
            val ws = s.indexOfFirst { it.isWhitespace() }
            if (ws < 0) return ""
            s = s.substring(ws).trimStart()
        }
        return s
    }

    private fun tryParseJsonStringArray(raw: String): List<String>? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return null
        return runCatching {
            val arr = StrictJsonParser(trimmed).parseDocument() as? JsonArr ?: return null
            arr.items.map { it.asString("Dockerfile array") }
        }.getOrNull()
    }

    internal fun splitShellTokens(input: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var inSingle = false
        var inDouble = false
        var tokenStarted = false
        var i = 0
        while (i < input.length) {
            val c = input[i]
            when {
                inSingle -> {
                    if (c == '\'') inSingle = false else sb.append(c)
                    tokenStarted = true
                }
                inDouble -> {
                    if (c == '"') {
                        inDouble = false
                    } else if (c == '\\' && i + 1 < input.length && (input[i + 1] == '"' || input[i + 1] == '\\')) {
                        sb.append(input[++i])
                    } else {
                        sb.append(c)
                    }
                    tokenStarted = true
                }
                c.isWhitespace() -> {
                    if (tokenStarted) {
                        out.add(sb.toString())
                        sb.setLength(0)
                        tokenStarted = false
                    }
                }
                c == '\'' -> {
                    inSingle = true
                    tokenStarted = true
                }
                c == '"' -> {
                    inDouble = true
                    tokenStarted = true
                }
                c == '\\' && i + 1 < input.length -> {
                    sb.append(input[++i])
                    tokenStarted = true
                }
                else -> {
                    sb.append(c)
                    tokenStarted = true
                }
            }
            i++
        }
        if (tokenStarted) out.add(sb.toString())
        return out
    }

    private fun unquoteSingleToken(raw: String): String =
        splitShellTokens(raw).firstOrNull() ?: unquoteOuter(raw)

    private fun unquoteOuter(s: String): String {
        if (s.length >= 2 && ((s.first() == '"' && s.last() == '"') || (s.first() == '\'' && s.last() == '\''))) {
            return s.substring(1, s.length - 1)
        }
        return s
    }

    /** Expand `$VAR`, `${VAR}`, `${VAR:-default}`, and `${VAR:+alt}` against [vars]. */
    internal fun expandVariables(template: String, vars: Map<String, String>): String {
        if (!template.contains('$')) return template
        val sb = StringBuilder(template.length)
        var i = 0
        while (i < template.length) {
            val c = template[i]
            if (c == '\\' && i + 1 < template.length && template[i + 1] == '$') {
                sb.append('$')
                i += 2
                continue
            }
            if (c != '$' || i + 1 >= template.length) {
                sb.append(c)
                i++
                continue
            }
            if (template[i + 1] == '{') {
                val close = template.indexOf('}', startIndex = i + 2)
                if (close > i + 2) {
                    val expr = template.substring(i + 2, close)
                    val dashIdx = expr.indexOf(":-")
                    val plusIdx = expr.indexOf(":+")
                    val resolved = when {
                        dashIdx > 0 -> {
                            val name = expr.substring(0, dashIdx)
                            val fallback = expr.substring(dashIdx + 2)
                            vars[name]?.takeIf { it.isNotEmpty() } ?: fallback
                        }
                        plusIdx > 0 -> {
                            val name = expr.substring(0, plusIdx)
                            val alt = expr.substring(plusIdx + 2)
                            if (!vars[name].isNullOrEmpty()) alt else ""
                        }
                        else -> vars[expr].orEmpty()
                    }
                    sb.append(resolved)
                    i = close + 1
                    continue
                }
            }
            val start = i + 1
            var end = start
            while (end < template.length && (template[end].isLetterOrDigit() || template[end] == '_')) {
                end++
            }
            if (end > start) {
                val name = template.substring(start, end)
                sb.append(vars[name].orEmpty())
                i = end
            } else {
                sb.append('$')
                i++
            }
        }
        return sb.toString()
    }
}

/** `.dockerignore` pattern matcher supporting comments, directory prefixes, globs, and `!` negation (#863). */
class DockerIgnoreMatcher private constructor(
    private val rules: List<Rule>,
) {
    private data class Rule(
        val negated: Boolean,
        val regex: Regex,
        val prefixRegex: Regex,
    )

    fun isIgnored(relativePath: String): Boolean {
        val clean = relativePath.trim().trim('/').replace('\\', '/')
        if (clean.isEmpty() || clean == ".") return false
        var ignored = false
        for (rule in rules) {
            if (rule.regex.matches(clean) || rule.prefixRegex.matches(clean)) {
                ignored = !rule.negated
            }
        }
        return ignored
    }

    companion object {
        val EMPTY = DockerIgnoreMatcher(emptyList())

        fun fromContextDir(contextDir: File): DockerIgnoreMatcher {
            val ignoreFile = File(contextDir, ".dockerignore")
            if (!ignoreFile.isFile) return EMPTY
            return parse(ignoreFile.readText(Charsets.UTF_8))
        }

        fun parse(raw: String): DockerIgnoreMatcher {
            val compiled = ArrayList<Rule>()
            for (line in raw.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val negated = trimmed.startsWith("!")
                val pat = (if (negated) trimmed.substring(1) else trimmed)
                    .trim()
                    .trimStart('/')
                    .trimEnd('/')
                    .replace('\\', '/')
                if (pat.isEmpty()) continue
                val body = globToRegexBody(pat)
                val fullPattern = if (!pat.contains('/')) {
                    "(?:.+/)?$body"
                } else {
                    body
                }
                compiled.add(
                    Rule(
                        negated = negated,
                        regex = Regex("^$fullPattern$"),
                        prefixRegex = Regex("^$fullPattern/.+$"),
                    ),
                )
            }
            return DockerIgnoreMatcher(compiled)
        }

        private fun globToRegexBody(glob: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when {
                    c == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> {
                        if (i + 2 < glob.length && glob[i + 2] == '/') {
                            sb.append("(?:.+/)?")
                            i += 3
                            continue
                        }
                        sb.append(".*")
                        i += 2
                        continue
                    }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    c in ".+^$()[]{}|\\" -> sb.append('\\').append(c)
                    else -> sb.append(c)
                }
                i++
            }
            return sb.toString()
        }
    }
}

typealias DockerfileStepRunner = suspend (
    stageRootfs: File,
    command: String,
    workdir: String,
    env: Map<String, String>,
    user: String,
) -> Pair<String, Int>

/**
 * Daemonless `Dockerfile` builder (#863).
 *
 * Assembles single-stage or multi-stage `Dockerfile`s directly into a Haven PRoot / `chroot-ng`
 * rootfs (`proot/rootfs/<slug>`) without `dockerd`, `podman`, or kernel user namespaces:
 * - `FROM`: pulls from any OCI v2 registry via [OciImageClient], clones an already-installed local
 *   Haven distro/image tag, or copies from an earlier stage in a multi-stage `Dockerfile`.
 * - `COPY` / `ADD`: copies files/globs strictly contained within the build context (or `--from=<stage>`),
 *   honouring `.dockerignore`, extracting local `.tar`/`.tar.gz`/`.tgz`/`.tar.xz` archives on `ADD`,
 *   and fetching `http(s)://` URLs on `ADD`.
 * - `RUN`: executes inside the staging rootfs through PRoot / `chroot-ng`.
 * - `ENV` / `WORKDIR` / `USER` / `EXPOSE` / `ENTRYPOINT` / `CMD`: persisted into `<rootfs>/.haven-oci.json`
 *   and `/etc/profile.d/haven-oci-env.sh`.
 */
class OciDockerfileBuilder(
    private val prootManager: ProotManager,
    private val ociClient: OciImageClient = OciImageClient(),
    private val stepRunner: DockerfileStepRunner? = null,
) {
    private data class StageState(
        val rootfsDir: File,
        var architecture: String,
        var os: String = "linux",
        var variant: String? = null,
        val env: LinkedHashMap<String, String> = LinkedHashMap(),
        val args: LinkedHashMap<String, String> = LinkedHashMap(),
        var entrypoint: List<String> = emptyList(),
        var cmd: List<String> = emptyList(),
        var workingDir: String = "",
        var user: String = "",
        val exposedPorts: LinkedHashSet<Int> = LinkedHashSet(),
        var shellArgv: List<String> = listOf("/bin/sh", "-c"),
        var layerCount: Int = 1,
    )

    suspend fun build(
        request: OciBuildRequest,
        onLog: (String) -> Unit = {},
    ): OciBuildResult {
        val contextDir = request.contextDir.canonicalFile
        if (!contextDir.isDirectory) {
            throw OciBuildException("Build context directory does not exist: ${request.contextDir.path}")
        }
        val dockerfile = request.dockerfile.let {
            if (it.isAbsolute) it else File(contextDir, it.path)
        }.canonicalFile
        if (!dockerfile.isFile) {
            throw OciBuildException("Dockerfile not found at ${dockerfile.path}")
        }

        val canonicalTag = DockerfileParser.canonicalTag(request.tag)
        val slug = request.distroIdOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: DockerfileParser.slugForTag(canonicalTag)
        if (!slug.matches(Regex("[a-z0-9][a-z0-9._-]*"))) {
            throw OciBuildException("Invalid target distro id '$slug' (expected lowercase letters, digits, ., _, -).")
        }
        val displayLabel = request.labelOverride?.trim()?.takeIf { it.isNotEmpty() } ?: canonicalTag
        val targetArch = request.archOverride ?: Arch.current() ?: Arch.AARCH64

        val parsed = DockerfileParser.parse(dockerfile.readText(Charsets.UTF_8))
        val targetStageIndex = if (!request.targetStage.isNullOrBlank()) {
            parsed.stages.indexOfFirst { it.alias.equals(request.targetStage.trim(), ignoreCase = true) }
                .takeIf { it >= 0 }
                ?: throw OciBuildException("Target stage '${request.targetStage}' not found in ${dockerfile.name}.")
        } else {
            parsed.stages.lastIndex
        }

        val globalVars = LinkedHashMap<String, String>()
        for ((k, defaultVal) in parsed.globalArgs) {
            val resolved = request.buildArgs[k] ?: defaultVal
            if (resolved != null) globalVars[k] = DockerfileParser.expandVariables(resolved, globalVars)
        }

        val ignoreMatcher = DockerIgnoreMatcher.fromContextDir(contextDir)
        val stagingRoot = File(prootManager.prootBaseDir, "oci-build-${UUID.randomUUID()}")
        val completedStages = LinkedHashMap<Int, StageState>()
        val stagesByAlias = LinkedHashMap<String, StageState>()

        try {
            stagingRoot.mkdirs()
            val stagesToRun = parsed.stages.subList(0, targetStageIndex + 1)
            for (stage in stagesToRun) {
                val stageDir = File(stagingRoot, "stage-${stage.index}").apply { mkdirs() }
                val expandedBase = DockerfileParser.expandVariables(stage.baseImageRaw, globalVars).trim()
                if (expandedBase.isEmpty()) {
                    throw OciBuildException("Stage ${stage.index}: FROM image resolved to empty string.")
                }
                val aliasSuffix = stage.alias?.let { " AS $it" }.orEmpty()
                onLog("==> Stage ${stage.index + 1}/${stagesToRun.size}: FROM $expandedBase$aliasSuffix\n")

                val state = initializeStageFromBase(
                    expandedBase = expandedBase,
                    stageDir = stageDir,
                    targetArch = targetArch,
                    allowForeignArchFallback = request.allowForeignArchFallback,
                    completedStages = completedStages,
                    stagesByAlias = stagesByAlias,
                    onLog = onLog,
                )

                for ((stepIdx, step) in stage.steps.withIndex()) {
                    executeStageStep(
                        stage = stage,
                        stepIndex = stepIdx + 1,
                        totalSteps = stage.steps.size,
                        step = step,
                        state = state,
                        globalArgs = parsed.globalArgs,
                        buildArgs = request.buildArgs,
                        contextDir = contextDir,
                        ignoreMatcher = ignoreMatcher,
                        completedStages = completedStages,
                        stagesByAlias = stagesByAlias,
                        onLog = onLog,
                    )
                }

                completedStages[stage.index] = state
                stage.alias?.lowercase(Locale.ROOT)?.let { stagesByAlias[it] = state }
            }

            val finalState = completedStages.getValue(targetStageIndex)
            val digestInput = "$canonicalTag:${System.currentTimeMillis()}:${finalState.layerCount}"
            val syntheticDigest = "sha256:" + MessageDigest.getInstance("SHA-256")
                .digest(digestInput.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

            val metadata = OciImageMetadata(
                imageRef = canonicalTag,
                resolvedDigest = syntheticDigest,
                architecture = finalState.architecture,
                os = finalState.os,
                variant = finalState.variant,
                env = finalState.env.entries.map { (k, v) -> "$k=$v" },
                entrypoint = finalState.entrypoint,
                cmd = finalState.cmd,
                workingDir = finalState.workingDir,
                user = finalState.user,
                layerCount = finalState.layerCount,
                exposedPorts = finalState.exposedPorts.sorted(),
            )

            val committedDir = prootManager.commitBuiltOciRootfs(
                stagedRootfsDir = finalState.rootfsDir,
                slug = slug,
                displayLabel = displayLabel,
                metadata = metadata,
                makeActive = request.makeActive,
            )
            onLog("==> Successfully built $canonicalTag -> distro '$slug'\n")
            return OciBuildResult(
                distroId = slug,
                tag = canonicalTag,
                rootfsDir = committedDir,
                metadata = metadata,
            )
        } finally {
            forceDeleteRecursively(stagingRoot)
        }
    }

    private fun initializeStageFromBase(
        expandedBase: String,
        stageDir: File,
        targetArch: Arch,
        allowForeignArchFallback: Boolean,
        completedStages: Map<Int, StageState>,
        stagesByAlias: Map<String, StageState>,
        onLog: (String) -> Unit,
    ): StageState {
        if (expandedBase.equals("scratch", ignoreCase = true)) {
            File(stageDir, "tmp").mkdirs()
            return StageState(
                rootfsDir = stageDir,
                architecture = targetArch.slug,
                env = LinkedHashMap<String, String>().apply {
                    put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                },
            )
        }

        // 1. Reference to an earlier build stage by alias or index.
        val priorStage = stagesByAlias[expandedBase.lowercase(Locale.ROOT)]
            ?: expandedBase.toIntOrNull()?.let { completedStages[it] }
        if (priorStage != null) {
            copyTreePreservingSymlinks(priorStage.rootfsDir, stageDir)
            return StageState(
                rootfsDir = stageDir,
                architecture = priorStage.architecture,
                os = priorStage.os,
                variant = priorStage.variant,
                env = LinkedHashMap(priorStage.env),
                entrypoint = priorStage.entrypoint,
                cmd = priorStage.cmd,
                workingDir = priorStage.workingDir,
                user = priorStage.user,
                exposedPorts = LinkedHashSet(priorStage.exposedPorts),
                shellArgv = priorStage.shellArgv,
                layerCount = priorStage.layerCount,
            )
        }

        // 2. Installed local Haven distro / locally built image tag.
        val localDistroId = findLocalBaseDistroId(expandedBase)
        if (localDistroId != null) {
            val localRootfs = prootManager.rootfsDirFor(localDistroId)
            onLog("    Using installed local rootfs '$localDistroId'\n")
            copyTreePreservingSymlinks(localRootfs, stageDir)
            val meta = prootManager.readOciMetadata(localDistroId)
            val envMap = LinkedHashMap<String, String>()
            envMap["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            meta?.env?.forEach { entry ->
                val eq = entry.indexOf('=')
                if (eq > 0) envMap[entry.substring(0, eq)] = entry.substring(eq + 1)
            }
            return StageState(
                rootfsDir = stageDir,
                architecture = meta?.architecture ?: targetArch.slug,
                os = meta?.os ?: "linux",
                variant = meta?.variant,
                env = envMap,
                entrypoint = meta?.entrypoint.orEmpty(),
                cmd = meta?.cmd.orEmpty(),
                workingDir = meta?.workingDir.orEmpty(),
                user = meta?.user.orEmpty(),
                exposedPorts = LinkedHashSet(meta?.exposedPorts.orEmpty()),
                layerCount = (meta?.layerCount ?: 1).coerceAtLeast(1),
            )
        }

        // 3. Pull layers from remote OCI / Docker registry via OciImageClient.
        val ref = try {
            OciImageRef.parse(expandedBase)
        } catch (e: OciReferenceException) {
            throw OciBuildException("Invalid FROM reference '$expandedBase': ${e.message}", e)
        }
        onLog("    Pulling ${ref.canonicalDisplay()} (${targetArch.slug})...\n")
        val blobCacheDir = File(prootManager.appCacheDir, "oci-blobs")
        val (resolved, pulledLayers) = ociClient.resolveAndDownloadLayers(
            ref = ref,
            targetArch = targetArch,
            cacheDir = blobCacheDir,
            allowForeignArchFallback = allowForeignArchFallback,
        )
        for (layer in pulledLayers) {
            prootManager.extractTarball(
                tarball = layer.file,
                destDir = stageDir,
                source = RootfsSource(
                    url = "",
                    sha256 = "",
                    format = layer.descriptor.format,
                    stripComponents = 0,
                ),
                applyOciWhiteouts = true,
                requireBinSh = false,
            )
        }
        val envMap = LinkedHashMap<String, String>()
        envMap["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        resolved.metadata.env.forEach { entry ->
            val eq = entry.indexOf('=')
            if (eq > 0) envMap[entry.substring(0, eq)] = entry.substring(eq + 1)
        }
        return StageState(
            rootfsDir = stageDir,
            architecture = resolved.metadata.architecture,
            os = resolved.metadata.os,
            variant = resolved.metadata.variant,
            env = envMap,
            entrypoint = resolved.metadata.entrypoint,
            cmd = resolved.metadata.cmd,
            workingDir = resolved.metadata.workingDir,
            user = resolved.metadata.user,
            exposedPorts = LinkedHashSet(resolved.metadata.exposedPorts),
            layerCount = resolved.layers.size.coerceAtLeast(1),
        )
    }

    private fun findLocalBaseDistroId(baseRef: String): String? {
        val canonicalCandidate = DockerfileParser.canonicalTag(baseRef)
        val slugCandidate = DockerfileParser.slugForTag(canonicalCandidate)
        for (distro in prootManager.installedDistros) {
            if (distro.id == baseRef || distro.id == slugCandidate) return distro.id
            val meta = prootManager.readOciMetadata(distro.id)
            if (meta != null && (meta.imageRef == baseRef || meta.imageRef == canonicalCandidate)) {
                return distro.id
            }
        }
        return null
    }

    private suspend fun executeStageStep(
        stage: DockerfileStage,
        stepIndex: Int,
        totalSteps: Int,
        step: DockerfileStep,
        state: StageState,
        globalArgs: Map<String, String?>,
        buildArgs: Map<String, String>,
        contextDir: File,
        ignoreMatcher: DockerIgnoreMatcher,
        completedStages: Map<Int, StageState>,
        stagesByAlias: Map<String, StageState>,
        onLog: (String) -> Unit,
    ) {
        fun activeVars(): Map<String, String> {
            val merged = LinkedHashMap<String, String>(state.args.size + state.env.size)
            merged.putAll(state.args)
            merged.putAll(state.env)
            return merged
        }

        when (step) {
            is DockerfileStep.Arg -> {
                val inheritedGlobal = if (globalArgs.containsKey(step.name)) globalArgs[step.name] else null
                val rawVal = buildArgs[step.name] ?: step.defaultValue ?: inheritedGlobal
                if (rawVal != null) {
                    state.args[step.name] = DockerfileParser.expandVariables(rawVal, activeVars())
                }
            }
            is DockerfileStep.Env -> {
                for ((k, rawV) in step.entries) {
                    val expanded = DockerfileParser.expandVariables(rawV, activeVars())
                    state.env[k] = expanded
                }
                onLog("  [$stepIndex/$totalSteps] ENV ${step.entries.joinToString(" ") { it.first }}\n")
            }
            is DockerfileStep.Workdir -> {
                val expanded = DockerfileParser.expandVariables(step.path, activeVars()).ifEmpty { "/" }
                val nextWorkdir = resolveGuestPath(state.workingDir, expanded)
                state.workingDir = nextWorkdir
                val targetDir = resolveInsideRootfs(state.rootfsDir, nextWorkdir)
                targetDir.mkdirs()
                onLog("  [$stepIndex/$totalSteps] WORKDIR $nextWorkdir\n")
            }
            is DockerfileStep.Copy -> {
                val vars = activeVars()
                val sources = step.sources.map { DockerfileParser.expandVariables(it, vars) }
                val destGuest = resolveGuestPath(
                    state.workingDir,
                    DockerfileParser.expandVariables(step.destination, vars),
                )
                val destHadTrailingSlash = step.destination.endsWith("/") || step.destination == "." || step.destination == "./"
                val (srcRoot, applyIgnore) = if (step.fromStage != null) {
                    val fromKey = step.fromStage.lowercase(Locale.ROOT)
                    val fromState = stagesByAlias[fromKey]
                        ?: step.fromStage.toIntOrNull()?.let { completedStages[it] }
                        ?: throw OciBuildException("COPY --from=${step.fromStage}: stage '${step.fromStage}' not found.")
                    fromState.rootfsDir.canonicalFile to false
                } else {
                    contextDir to true
                }
                onLog("  [$stepIndex/$totalSteps] COPY ${sources.joinToString(" ")} -> $destGuest\n")
                applyCopyIntoRootfs(
                    sourceRoot = srcRoot,
                    sources = sources,
                    destRootfs = state.rootfsDir,
                    destGuestPath = destGuest,
                    destIsDirectoryHint = destHadTrailingSlash || sources.size > 1,
                    ignoreMatcher = if (applyIgnore) ignoreMatcher else DockerIgnoreMatcher.EMPTY,
                    chmodOctal = step.chmodOctal,
                    autoExtractArchives = false,
                )
                state.layerCount++
            }
            is DockerfileStep.Add -> {
                val vars = activeVars()
                val sources = step.sources.map { DockerfileParser.expandVariables(it, vars) }
                val destGuest = resolveGuestPath(
                    state.workingDir,
                    DockerfileParser.expandVariables(step.destination, vars),
                )
                val destHadTrailingSlash = step.destination.endsWith("/") || step.destination == "." || step.destination == "./"
                onLog("  [$stepIndex/$totalSteps] ADD ${sources.joinToString(" ")} -> $destGuest\n")
                val localSources = ArrayList<String>()
                for (src in sources) {
                    if (src.startsWith("https://", ignoreCase = true) || src.startsWith("http://", ignoreCase = true)) {
                        downloadUrlIntoRootfs(
                            url = src,
                            destRootfs = state.rootfsDir,
                            destGuestPath = destGuest,
                            destIsDirectoryHint = destHadTrailingSlash || sources.size > 1,
                            chmodOctal = step.chmodOctal,
                        )
                    } else {
                        localSources.add(src)
                    }
                }
                if (localSources.isNotEmpty()) {
                    applyCopyIntoRootfs(
                        sourceRoot = contextDir,
                        sources = localSources,
                        destRootfs = state.rootfsDir,
                        destGuestPath = destGuest,
                        destIsDirectoryHint = destHadTrailingSlash || sources.size > 1,
                        ignoreMatcher = ignoreMatcher,
                        chmodOctal = step.chmodOctal,
                        autoExtractArchives = true,
                    )
                }
                state.layerCount++
            }
            is DockerfileStep.Run -> {
                val effectiveWorkdir = state.workingDir.ifEmpty { "/" }
                resolveInsideRootfs(state.rootfsDir, effectiveWorkdir).mkdirs()
                val shellCmd = if (step.isExecForm) {
                    step.execArgs.joinToString(" ") { posixShellQuote(it) }
                } else if (state.shellArgv == listOf("/bin/sh", "-c")) {
                    step.command
                } else {
                    (state.shellArgv + step.command).joinToString(" ") { posixShellQuote(it) }
                }
                onLog("  [$stepIndex/$totalSteps] RUN $shellCmd\n")
                val envForRun = activeVars()
                val (output, exitCode) = if (stepRunner != null) {
                    stepRunner.invoke(state.rootfsDir, shellCmd, effectiveWorkdir, envForRun, state.user)
                } else {
                    prootManager.runCommandInRootfs(
                        rootfsDir = state.rootfsDir,
                        command = shellCmd,
                        workdir = effectiveWorkdir,
                        extraEnv = envForRun,
                        guestUser = prootManager.resolveGuestUserInRootfs(state.rootfsDir, state.user),
                        loginShell = false,
                        onLine = { line -> onLog("    $line\n") },
                    )
                }
                if (exitCode != 0) {
                    throw OciBuildException(
                        "Stage ${stage.index + 1} RUN failed (exit $exitCode): $shellCmd\n${output.takeLast(1500)}",
                    )
                }
                state.layerCount++
            }
            is DockerfileStep.Cmd -> {
                val vars = activeVars()
                state.cmd = if (step.isExecForm) step.args.map { DockerfileParser.expandVariables(it, vars) } else step.args
                onLog("  [$stepIndex/$totalSteps] CMD ${state.cmd}\n")
            }
            is DockerfileStep.Entrypoint -> {
                val vars = activeVars()
                state.entrypoint = if (step.isExecForm) step.args.map { DockerfileParser.expandVariables(it, vars) } else step.args
                // Per Dockerfile spec, setting ENTRYPOINT resets any prior CMD from base image or earlier steps.
                state.cmd = emptyList()
                onLog("  [$stepIndex/$totalSteps] ENTRYPOINT ${state.entrypoint}\n")
            }
            is DockerfileStep.User -> {
                state.user = DockerfileParser.expandVariables(step.userSpec, activeVars()).trim()
                onLog("  [$stepIndex/$totalSteps] USER ${state.user}\n")
            }
            is DockerfileStep.Expose -> {
                val vars = activeVars()
                for (raw in step.rawPorts) {
                    val expanded = DockerfileParser.expandVariables(raw, vars)
                    val portNum = expanded.substringBefore('/').trim().toIntOrNull()
                    if (portNum != null && portNum in 1..65535) {
                        state.exposedPorts.add(portNum)
                    }
                }
                onLog("  [$stepIndex/$totalSteps] EXPOSE ${state.exposedPorts.sorted().joinToString(" ")}\n")
            }
            is DockerfileStep.Shell -> {
                state.shellArgv = step.shellArgv
            }
            is DockerfileStep.MetadataNoop -> Unit
        }
    }

    private fun applyCopyIntoRootfs(
        sourceRoot: File,
        sources: List<String>,
        destRootfs: File,
        destGuestPath: String,
        destIsDirectoryHint: Boolean,
        ignoreMatcher: DockerIgnoreMatcher,
        chmodOctal: Int?,
        autoExtractArchives: Boolean,
    ) {
        val matchedFiles = ArrayList<Pair<File, String>>()
        for (rawPattern in sources) {
            val trimmed = rawPattern.trim().trimStart('/')
            val resolved = resolveContextGlob(sourceRoot, trimmed, ignoreMatcher)
            if (resolved.isEmpty()) {
                throw OciBuildException("Source '$rawPattern' not found in build context.")
            }
            matchedFiles.addAll(resolved)
        }

        val destHost = resolveInsideRootfs(destRootfs, destGuestPath)
        val treatDestAsDir = destIsDirectoryHint || matchedFiles.size > 1 || destHost.isDirectory

        for ((srcFile, _) in matchedFiles) {
            val archiveFormat = if (autoExtractArchives && srcFile.isFile && !Files.isSymbolicLink(srcFile.toPath())) {
                detectArchiveFormatForAdd(srcFile.name)
            } else {
                null
            }
            if (archiveFormat != null) {
                destHost.mkdirs()
                prootManager.extractTarball(
                    tarball = srcFile,
                    destDir = destHost,
                    source = RootfsSource(url = "", sha256 = "", format = archiveFormat, stripComponents = 0),
                    applyOciWhiteouts = false,
                    requireBinSh = false,
                )
                continue
            }

            if (Files.isSymbolicLink(srcFile.toPath())) {
                val outTarget = if (treatDestAsDir) {
                    destHost.mkdirs()
                    File(destHost, srcFile.name)
                } else {
                    destHost.parentFile?.mkdirs()
                    destHost
                }
                if (!isLexicallyWithin(destRootfs, outTarget)) {
                    throw OciBuildException("Destination '$destGuestPath' escapes target rootfs.")
                }
                Files.deleteIfExists(outTarget.toPath())
                Files.createSymbolicLink(outTarget.toPath(), Files.readSymbolicLink(srcFile.toPath()))
            } else if (srcFile.isDirectory) {
                // Per Docker COPY semantics, `COPY dir /dest` copies the CONTENTS of `dir` into `/dest`.
                destHost.mkdirs()
                copyDirectoryFiltered(
                    sourceRoot = sourceRoot,
                    dir = srcFile,
                    destDir = destHost,
                    destRootfs = destRootfs,
                    ignoreMatcher = ignoreMatcher,
                    chmodOctal = chmodOctal,
                )
            } else {
                val outTarget = if (treatDestAsDir) {
                    destHost.mkdirs()
                    File(destHost, srcFile.name)
                } else {
                    destHost.parentFile?.mkdirs()
                    destHost
                }
                if (!isWithinDir(destRootfs, outTarget.parentFile ?: destRootfs)) {
                    throw OciBuildException("Destination '$destGuestPath' escapes target rootfs.")
                }
                copySingleFile(srcFile, outTarget, chmodOctal)
            }
        }
    }

    private fun resolveContextGlob(
        sourceRoot: File,
        pattern: String,
        ignoreMatcher: DockerIgnoreMatcher,
    ): List<Pair<File, String>> {
        if (pattern.isEmpty() || pattern == ".") {
            return listOf(sourceRoot to "")
        }
        val normalizedRoot = sourceRoot.toPath().normalize()
        if (!pattern.contains('*') && !pattern.contains('?')) {
            val candidatePath = normalizedRoot.resolve(pattern).normalize()
            if (!candidatePath.startsWith(normalizedRoot)) {
                throw OciBuildException("Source '$pattern' resolves outside build context.")
            }
            val candidate = candidatePath.toFile()
            if (!Files.exists(candidatePath, LinkOption.NOFOLLOW_LINKS)) return emptyList()
            if (!Files.isSymbolicLink(candidatePath) && !isWithinDir(sourceRoot, candidate)) {
                throw OciBuildException("Source '$pattern' points outside build context via symlink.")
            }
            val rel = normalizedRoot.relativize(candidatePath).toString().replace('\\', '/')
            if (rel.isNotEmpty() && ignoreMatcher.isIgnored(rel)) return emptyList()
            return listOf(candidate to rel)
        }

        // Glob match across context tree without following symlinks out of sourceRoot.
        val cleanPat = pattern.trimEnd('/').replace('\\', '/')
        val patSegments = cleanPat.split('/').filter { it.isNotEmpty() }
        val results = ArrayList<Pair<File, String>>()

        fun walk(currentDir: File, depth: Int) {
            if (depth >= patSegments.size) return
            val segRegex = Regex("^" + globSegmentToRegex(patSegments[depth]) + "$")
            val children = currentDir.listFiles()?.sortedBy { it.name }.orEmpty()
            for (child in children) {
                val childPath = child.toPath()
                if (!Files.isSymbolicLink(childPath) && !isWithinDir(sourceRoot, child)) continue
                val rel = normalizedRoot.relativize(childPath.normalize()).toString().replace('\\', '/')
                if (ignoreMatcher.isIgnored(rel)) continue
                if (!segRegex.matches(child.name)) continue
                if (depth == patSegments.lastIndex) {
                    results.add(child to rel)
                } else if (child.isDirectory && !Files.isSymbolicLink(childPath)) {
                    walk(child, depth + 1)
                }
            }
        }
        walk(sourceRoot, 0)
        return results
    }

    private fun globSegmentToRegex(seg: String): String = buildString {
        for (c in seg) {
            when (c) {
                '*' -> append("[^/]*")
                '?' -> append("[^/]")
                in ".+^$()[]{}|\\" -> append('\\').append(c)
                else -> append(c)
            }
        }
    }

    private fun copyDirectoryFiltered(
        sourceRoot: File,
        dir: File,
        destDir: File,
        destRootfs: File,
        ignoreMatcher: DockerIgnoreMatcher,
        chmodOctal: Int?,
    ) {
        val normalizedRoot = sourceRoot.toPath().normalize()
        val entries = dir.listFiles()?.sortedBy { it.name }.orEmpty()
        for (entry in entries) {
            val entryPath = entry.toPath()
            val rel = normalizedRoot.relativize(entryPath.normalize()).toString().replace('\\', '/')
            if (rel.isNotEmpty() && ignoreMatcher.isIgnored(rel)) continue
            val outChild = File(destDir, entry.name)
            if (!isLexicallyWithin(destRootfs, outChild)) continue

            if (Files.isSymbolicLink(entryPath)) {
                Files.deleteIfExists(outChild.toPath())
                Files.createSymbolicLink(outChild.toPath(), Files.readSymbolicLink(entryPath))
            } else if (entry.isDirectory) {
                if (!isWithinDir(sourceRoot, entry)) continue
                outChild.mkdirs()
                if (chmodOctal != null) applyPosixMode(outChild, chmodOctal)
                copyDirectoryFiltered(sourceRoot, entry, outChild, destRootfs, ignoreMatcher, chmodOctal)
            } else if (entry.isFile) {
                if (!isWithinDir(sourceRoot, entry)) continue
                copySingleFile(entry, outChild, chmodOctal)
            }
        }
    }

    private fun copySingleFile(src: File, dst: File, chmodOctal: Int?) {
        dst.parentFile?.mkdirs()
        if (Files.isSymbolicLink(dst.toPath()) || dst.isDirectory) {
            forceDeleteRecursively(dst)
        }
        Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        if (chmodOctal != null) {
            applyPosixMode(dst, chmodOctal)
        } else {
            runCatching {
                val perms = Files.getPosixFilePermissions(src.toPath(), LinkOption.NOFOLLOW_LINKS)
                Files.setPosixFilePermissions(dst.toPath(), perms)
            }
        }
    }

    private fun copyTreePreservingSymlinks(srcRoot: File, dstRoot: File) {
        dstRoot.mkdirs()
        val entries = srcRoot.listFiles().orEmpty()
        for (entry in entries) {
            if (entry.name == ".haven-rootfs-installing") continue
            val p = entry.toPath()
            val dst = File(dstRoot, entry.name)
            when {
                Files.isSymbolicLink(p) -> {
                    Files.deleteIfExists(dst.toPath())
                    Files.createSymbolicLink(dst.toPath(), Files.readSymbolicLink(p))
                }
                entry.isDirectory -> {
                    dst.mkdirs()
                    copyTreePreservingSymlinks(entry, dst)
                    runCatching {
                        Files.setPosixFilePermissions(dst.toPath(), Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS))
                    }
                }
                entry.isFile -> {
                    copySingleFile(entry, dst, chmodOctal = null)
                }
            }
        }
    }

    private fun downloadUrlIntoRootfs(
        url: String,
        destRootfs: File,
        destGuestPath: String,
        destIsDirectoryHint: Boolean,
        chmodOctal: Int?,
    ) {
        val uri = URI(url)
        val destHost = resolveInsideRootfs(destRootfs, destGuestPath)
        val outFile = if (destIsDirectoryHint || destHost.isDirectory) {
            val fileName = uri.path.substringAfterLast('/').ifEmpty { "downloaded" }
            destHost.mkdirs()
            File(destHost, fileName)
        } else {
            destHost.parentFile?.mkdirs()
            destHost
        }
        if (!isWithinDir(destRootfs, outFile.parentFile ?: destRootfs)) {
            throw OciBuildException("ADD URL destination '$destGuestPath' escapes target rootfs.")
        }
        val conn = (uri.toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            requestMethod = "GET"
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw OciBuildException("ADD $url failed with HTTP $code.")
            }
            conn.inputStream.use { ins ->
                FileOutputStream(outFile).use { fos ->
                    ins.copyTo(fos)
                }
            }
            applyPosixMode(outFile, chmodOctal ?: 0b110_100_100)
        } finally {
            conn.disconnect()
        }
    }

    private fun detectArchiveFormatForAdd(fileName: String): RootfsFormat? {
        val lower = fileName.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> RootfsFormat.TAR_GZ
            lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> RootfsFormat.TAR_XZ
            lower.endsWith(".tar") -> RootfsFormat.TAR
            else -> null
        }
    }

    private fun resolveGuestPath(currentWorkdir: String, rawPath: String): String {
        val base = if (rawPath.startsWith("/")) {
            rawPath
        } else {
            val wd = currentWorkdir.ifEmpty { "/" }.trimEnd('/')
            if (wd.isEmpty()) "/$rawPath" else "$wd/$rawPath"
        }
        val stack = ArrayDeque<String>()
        for (seg in base.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(seg)
            }
        }
        return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
    }

    private fun resolveInsideRootfs(rootfsDir: File, guestPath: String): File {
        val rel = guestPath.trimStart('/')
        val target = if (rel.isEmpty()) rootfsDir else File(rootfsDir, rel)
        if (!isLexicallyWithin(rootfsDir, target)) {
            throw OciBuildException("Guest path '$guestPath' escapes rootfs.")
        }
        return target
    }

    private fun isLexicallyWithin(base: File, child: File): Boolean {
        val normBase = base.toPath().toAbsolutePath().normalize()
        val normChild = child.toPath().toAbsolutePath().normalize()
        return normChild.startsWith(normBase)
    }
}
