package sh.haven.core.local.proot

import java.io.File
import java.io.IOException
import java.util.Locale

/** Thrown when parsing or validating a `docker-compose.yml` / `compose.yaml` file fails (#863). */
class ComposeParseException(message: String) : IOException(message)

data class ComposeBuildSpec(
    val context: String = ".",
    val dockerfile: String = "Dockerfile",
    val target: String? = null,
    val args: Map<String, String> = emptyMap(),
) {
    fun resolveContextDir(projectDir: File): File {
        val f = File(context)
        return (if (f.isAbsolute) f else File(projectDir, context)).canonicalFile
    }

    fun resolveDockerfile(projectDir: File): File {
        val ctxDir = resolveContextDir(projectDir)
        val df = File(dockerfile)
        return (if (df.isAbsolute) df else File(ctxDir, dockerfile)).canonicalFile
    }
}

data class ComposePortMapping(
    val hostIp: String = "127.0.0.1",
    val published: Int,
    val target: Int,
    val protocol: String = "tcp",
)

data class ComposeVolumeMount(
    val source: String,
    val target: String,
    val readOnly: Boolean = false,
    val isNamedVolume: Boolean = false,
)

data class ComposeServiceSpec(
    val name: String,
    val image: String? = null,
    val build: ComposeBuildSpec? = null,
    val containerName: String? = null,
    val entrypoint: List<String>? = null,
    val command: List<String>? = null,
    val workingDir: String? = null,
    val user: String? = null,
    val environment: Map<String, String> = emptyMap(),
    val ports: List<ComposePortMapping> = emptyList(),
    val volumes: List<ComposeVolumeMount> = emptyList(),
    val dependsOn: List<String> = emptyList(),
    val restart: String = "no",
)

data class ComposeProjectSpec(
    val projectName: String,
    val projectDir: File,
    val composeFile: File,
    val services: Map<String, ComposeServiceSpec>,
    val namedVolumes: Set<String> = emptySet(),
) {
    /** Return service names ordered so `depends_on` prerequisites start before dependents. */
    fun startupOrder(selectedServices: Collection<String>? = null): List<String> {
        val targetSet = if (selectedServices.isNullOrEmpty()) {
            services.keys
        } else {
            val unknown = selectedServices.filterNot { services.containsKey(it) }
            if (unknown.isNotEmpty()) {
                throw ComposeParseException("Unknown service(s) in compose project '$projectName': ${unknown.joinToString(", ")}")
            }
            collectTransitiveDependencies(selectedServices)
        }

        val state = HashMap<String, Int>() // 0/absent = unvisited, 1 = visiting, 2 = visited
        val ordered = ArrayList<String>(targetSet.size)

        fun dfs(svcName: String, stack: List<String>) {
            when (state[svcName]) {
                2 -> return
                1 -> throw ComposeParseException(
                    "Circular depends_on detected in compose project '$projectName': ${(stack + svcName).joinToString(" -> ")}",
                )
            }
            state[svcName] = 1
            val svc = services[svcName]
                ?: throw ComposeParseException("Service '$svcName' referenced in depends_on is not defined.")
            for (dep in svc.dependsOn) {
                if (!services.containsKey(dep)) {
                    throw ComposeParseException("Service '$svcName' depends_on undefined service '$dep'.")
                }
                if (dep in targetSet) {
                    dfs(dep, stack + svcName)
                }
            }
            state[svcName] = 2
            ordered.add(svcName)
        }

        for (name in services.keys) {
            if (name in targetSet) dfs(name, emptyList())
        }
        return ordered
    }

    private fun collectTransitiveDependencies(roots: Collection<String>): Set<String> {
        val out = LinkedHashSet<String>()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!out.add(cur)) continue
            services[cur]?.dependsOn?.forEach { dep ->
                if (services.containsKey(dep)) queue.addLast(dep)
            }
        }
        return out
    }
}

/**
 * Pure-Kotlin `docker-compose.yml` / `compose.yaml` parser and `/etc/hosts` service-alias manager (#863).
 *
 * Supports `.env` + `env_file` variable interpolation (`$VAR`, `${VAR}`, `${VAR:-default}`),
 * per-service `build:` (shorthand path or `{ context, dockerfile, target, args }` in separate
 * folders), `image`, `command`, `entrypoint`, `working_dir`, `user`, `environment` (map or list),
 * `ports`, `volumes` (relative/absolute bind mounts and named volumes), and `depends_on` (list or map).
 */
object ComposeFileParser {
    val DEFAULT_FILENAMES = listOf(
        "compose.yaml",
        "compose.yml",
        "docker-compose.yml",
        "docker-compose.yaml",
    )

    private const val HOSTS_BEGIN_PREFIX = "# BEGIN HAVEN COMPOSE"
    private const val HOSTS_END_MARKER = "# END HAVEN COMPOSE"

    fun resolveComposeFile(projectDirOrFile: File): File {
        if (projectDirOrFile.isFile) return projectDirOrFile.canonicalFile
        for (name in DEFAULT_FILENAMES) {
            val candidate = File(projectDirOrFile, name)
            if (candidate.isFile) return candidate.canonicalFile
        }
        throw ComposeParseException(
            "No compose file found in ${projectDirOrFile.path} (expected one of: ${DEFAULT_FILENAMES.joinToString(", ")}).",
        )
    }

    fun sanitizeProjectName(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .trim('-', '_')
        return cleaned.ifEmpty { "compose" }.take(40)
    }

    fun parseFile(
        composeFile: File,
        projectNameOverride: String? = null,
        extraEnv: Map<String, String> = emptyMap(),
    ): ComposeProjectSpec {
        val canonical = composeFile.canonicalFile
        if (!canonical.isFile) {
            throw ComposeParseException("Compose file not found: ${composeFile.path}")
        }
        val projectDir = canonical.parentFile ?: File(".")
        val dotEnvFile = File(projectDir, ".env")
        val envVars = LinkedHashMap<String, String>()
        if (dotEnvFile.isFile) {
            envVars.putAll(parseDotEnv(dotEnvFile.readText(Charsets.UTF_8)))
        }
        envVars.putAll(extraEnv)

        return parse(
            yamlContent = canonical.readText(Charsets.UTF_8),
            projectDir = projectDir,
            composeFile = canonical,
            projectNameOverride = projectNameOverride,
            interpolationEnv = envVars,
        )
    }

    fun parse(
        yamlContent: String,
        projectDir: File,
        composeFile: File = File(projectDir, "docker-compose.yml"),
        projectNameOverride: String? = null,
        interpolationEnv: Map<String, String> = emptyMap(),
    ): ComposeProjectSpec {
        val interpolated = DockerfileParser.expandVariables(yamlContent, interpolationEnv)
        val rootNode = MiniYamlParser.parse(interpolated)
        val rootMap = rootNode as? YamlNode.Mapping
            ?: throw ComposeParseException("Compose root must be a YAML mapping.")

        val rawName = projectNameOverride?.takeIf { it.isNotBlank() }
            ?: (rootMap.entries["name"] as? YamlNode.Scalar)?.value?.takeIf { it.isNotBlank() }
            ?: projectDir.name
        val projectName = sanitizeProjectName(rawName)

        val namedVolumes = LinkedHashSet<String>()
        when (val volNode = rootMap.entries["volumes"]) {
            is YamlNode.Mapping -> namedVolumes.addAll(volNode.entries.keys)
            else -> Unit
        }

        val servicesNode = rootMap.entries["services"] as? YamlNode.Mapping
            ?: throw ComposeParseException("Compose file '${composeFile.name}' has no 'services:' mapping.")
        if (servicesNode.entries.isEmpty()) {
            throw ComposeParseException("Compose file '${composeFile.name}' defines 0 services.")
        }

        val services = LinkedHashMap<String, ComposeServiceSpec>()
        for ((svcName, rawSvc) in servicesNode.entries) {
            if (!svcName.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$"))) {
                throw ComposeParseException("Invalid service name '$svcName' in '${composeFile.name}'.")
            }
            val svcMap = rawSvc as? YamlNode.Mapping
                ?: throw ComposeParseException("Service '$svcName' must be a YAML mapping.")
            services[svcName] = parseService(svcName, svcMap, projectDir, namedVolumes)
        }

        val spec = ComposeProjectSpec(
            projectName = projectName,
            projectDir = projectDir,
            composeFile = composeFile,
            services = services,
            namedVolumes = namedVolumes,
        )
        // Validate dependency graph eagerly (catches cycles and undefined services).
        spec.startupOrder()
        return spec
    }

    /**
     * Write or update an idempotent `# BEGIN HAVEN COMPOSE` block in `<rootfsDir>/etc/hosts`
     * mapping every service hostname in the Compose project to `127.0.0.1` (#863).
     */
    fun applyComposeHostsBlock(
        rootfsDir: File,
        projectName: String,
        serviceNames: Collection<String>,
    ) {
        val validHost = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
        val cleanServices = serviceNames.map { it.trim() }.filter { validHost.matches(it) }.distinct()
        if (cleanServices.isEmpty()) return

        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        val hostsFile = File(etcDir, "hosts")
        val existing = if (hostsFile.isFile) {
            runCatching { hostsFile.readText(Charsets.UTF_8) }.getOrDefault("")
        } else {
            "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n"
        }

        val stripped = StringBuilder()
        var insideManagedBlock = false
        for (line in existing.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith(HOSTS_BEGIN_PREFIX)) {
                insideManagedBlock = true
                continue
            }
            if (insideManagedBlock) {
                if (trimmed == HOSTS_END_MARKER) insideManagedBlock = false
                continue
            }
            stripped.append(line).append('\n')
        }

        val baseText = stripped.toString().trimEnd('\n')
        val managedBlock = buildString {
            if (baseText.isNotEmpty()) append(baseText).append('\n')
            append(HOSTS_BEGIN_PREFIX).append(" (").append(projectName).append(")\n")
            for (svc in cleanServices) {
                append("127.0.0.1 ").append(svc).append('\n')
            }
            append(HOSTS_END_MARKER).append('\n')
        }
        hostsFile.writeText(managedBlock, Charsets.UTF_8)
    }

    private fun parseService(
        name: String,
        map: YamlNode.Mapping,
        projectDir: File,
        declaredNamedVolumes: Set<String>,
    ): ComposeServiceSpec {
        val image = map.scalarOrNull("image")?.takeIf { it.isNotBlank() }
        val build = parseBuildSpec(name, map.entries["build"])
        if (image == null && build == null) {
            throw ComposeParseException("Service '$name' must specify either 'image' or 'build'.")
        }

        val env = LinkedHashMap<String, String>()
        // Load optional env_file(s) before inline `environment:` so inline entries override.
        for (envFileRel in parseStringOrList(map.entries["env_file"])) {
            val f = File(envFileRel).let { if (it.isAbsolute) it else File(projectDir, envFileRel) }
            if (f.isFile) {
                env.putAll(parseDotEnv(f.readText(Charsets.UTF_8)))
            }
        }
        env.putAll(parseKeyValueMapOrList(name, "environment", map.entries["environment"]))

        val ports = parsePorts(name, map.entries["ports"])
        val volumes = parseVolumes(name, map.entries["volumes"], declaredNamedVolumes)
        val dependsOn = when (val depNode = map.entries["depends_on"]) {
            null -> emptyList()
            is YamlNode.Sequence -> depNode.items.mapNotNull { (it as? YamlNode.Scalar)?.value?.takeIf(String::isNotBlank) }
            is YamlNode.Mapping -> depNode.entries.keys.toList()
            is YamlNode.Scalar -> listOfNotNull(depNode.value.takeIf(String::isNotBlank))
        }

        return ComposeServiceSpec(
            name = name,
            image = image,
            build = build,
            containerName = map.scalarOrNull("container_name")?.takeIf { it.isNotBlank() },
            entrypoint = parseCommandField(map.entries["entrypoint"]),
            command = parseCommandField(map.entries["command"]),
            workingDir = map.scalarOrNull("working_dir")?.takeIf { it.isNotBlank() },
            user = map.scalarOrNull("user")?.takeIf { it.isNotBlank() },
            environment = env,
            ports = ports,
            volumes = volumes,
            dependsOn = dependsOn,
            restart = map.scalarOrNull("restart")?.ifBlank { "no" } ?: "no",
        )
    }

    private fun parseBuildSpec(serviceName: String, node: YamlNode?): ComposeBuildSpec? = when (node) {
        null -> null
        is YamlNode.Scalar -> {
            val ctx = node.value.trim().ifEmpty { "." }
            ComposeBuildSpec(context = ctx)
        }
        is YamlNode.Mapping -> {
            val ctx = node.scalarOrNull("context")?.trim().orEmpty().ifEmpty { "." }
            val df = node.scalarOrNull("dockerfile")?.trim().orEmpty().ifEmpty { "Dockerfile" }
            val target = node.scalarOrNull("target")?.trim()?.takeIf { it.isNotEmpty() }
            val args = parseKeyValueMapOrList(serviceName, "build.args", node.entries["args"])
            ComposeBuildSpec(context = ctx, dockerfile = df, target = target, args = args)
        }
        is YamlNode.Sequence -> throw ComposeParseException("Service '$serviceName': 'build' cannot be a list.")
    }

    private fun parseCommandField(node: YamlNode?): List<String>? = when (node) {
        null -> null
        is YamlNode.Scalar -> {
            val v = node.value.trim()
            if (v.isEmpty()) null else listOf("/bin/sh", "-c", v)
        }
        is YamlNode.Sequence -> node.items.map { item ->
            (item as? YamlNode.Scalar)?.value ?: throw ComposeParseException("Command array items must be strings.")
        }
        is YamlNode.Mapping -> throw ComposeParseException("Command/entrypoint cannot be a mapping.")
    }

    private fun parseStringOrList(node: YamlNode?): List<String> = when (node) {
        null -> emptyList()
        is YamlNode.Scalar -> listOfNotNull(node.value.trim().takeIf { it.isNotEmpty() })
        is YamlNode.Sequence -> node.items.mapNotNull { (it as? YamlNode.Scalar)?.value?.trim()?.takeIf(String::isNotEmpty) }
        is YamlNode.Mapping -> emptyList()
    }

    private fun parseKeyValueMapOrList(serviceName: String, field: String, node: YamlNode?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        when (node) {
            null -> Unit
            is YamlNode.Mapping -> {
                for ((k, v) in node.entries) {
                    val scalar = (v as? YamlNode.Scalar)?.value.orEmpty()
                    out[k] = scalar
                }
            }
            is YamlNode.Sequence -> {
                for (item in node.items) {
                    val raw = (item as? YamlNode.Scalar)?.value
                        ?: throw ComposeParseException("Service '$serviceName': $field list items must be KEY=VALUE strings.")
                    val eq = raw.indexOf('=')
                    if (eq > 0) {
                        out[raw.substring(0, eq).trim()] = raw.substring(eq + 1)
                    } else if (raw.isNotBlank()) {
                        out[raw.trim()] = ""
                    }
                }
            }
            is YamlNode.Scalar -> Unit
        }
        return out
    }

    private fun parsePorts(serviceName: String, node: YamlNode?): List<ComposePortMapping> {
        val seq = node as? YamlNode.Sequence ?: return emptyList()
        val out = ArrayList<ComposePortMapping>(seq.items.size)
        for (item in seq.items) {
            when (item) {
                is YamlNode.Scalar -> {
                    val raw = item.value.trim()
                    if (raw.isEmpty()) continue
                    val proto = if (raw.contains('/')) raw.substringAfterLast('/').lowercase(Locale.ROOT) else "tcp"
                    val withoutProto = raw.substringBefore('/')
                    val parts = withoutProto.split(':')
                    val mapping = when (parts.size) {
                        1 -> {
                            val p = parts[0].toIntOrNull()
                                ?: throw ComposeParseException("Service '$serviceName': invalid port '$raw'.")
                            ComposePortMapping(published = p, target = p, protocol = proto)
                        }
                        2 -> {
                            val pub = parts[0].substringBefore('-').toIntOrNull()
                                ?: throw ComposeParseException("Service '$serviceName': invalid host port in '$raw'.")
                            val tgt = parts[1].substringBefore('-').toIntOrNull()
                                ?: throw ComposeParseException("Service '$serviceName': invalid container port in '$raw'.")
                            ComposePortMapping(published = pub, target = tgt, protocol = proto)
                        }
                        3 -> {
                            val ip = parts[0].ifEmpty { "127.0.0.1" }
                            val pub = parts[1].substringBefore('-').toIntOrNull()
                                ?: throw ComposeParseException("Service '$serviceName': invalid host port in '$raw'.")
                            val tgt = parts[2].substringBefore('-').toIntOrNull()
                                ?: throw ComposeParseException("Service '$serviceName': invalid container port in '$raw'.")
                            ComposePortMapping(hostIp = ip, published = pub, target = tgt, protocol = proto)
                        }
                        else -> throw ComposeParseException("Service '$serviceName': invalid port mapping '$raw'.")
                    }
                    if (mapping.published !in 1..65535 || mapping.target !in 1..65535) {
                        throw ComposeParseException("Service '$serviceName': port out of 1..65535 range in '$raw'.")
                    }
                    out.add(mapping)
                }
                is YamlNode.Mapping -> {
                    val target = item.scalarOrNull("target")?.toIntOrNull()
                        ?: throw ComposeParseException("Service '$serviceName': port mapping missing numeric 'target'.")
                    val published = item.scalarOrNull("published")?.toIntOrNull() ?: target
                    val hostIp = item.scalarOrNull("host_ip")?.ifBlank { "127.0.0.1" } ?: "127.0.0.1"
                    val proto = item.scalarOrNull("protocol")?.lowercase(Locale.ROOT)?.ifBlank { "tcp" } ?: "tcp"
                    out.add(ComposePortMapping(hostIp = hostIp, published = published, target = target, protocol = proto))
                }
                is YamlNode.Sequence -> throw ComposeParseException("Service '$serviceName': invalid nested sequence in ports.")
            }
        }
        return out
    }

    private fun parseVolumes(
        serviceName: String,
        node: YamlNode?,
        declaredNamedVolumes: Set<String>,
    ): List<ComposeVolumeMount> {
        val seq = node as? YamlNode.Sequence ?: return emptyList()
        val out = ArrayList<ComposeVolumeMount>(seq.items.size)
        for (item in seq.items) {
            when (item) {
                is YamlNode.Scalar -> {
                    val raw = item.value.trim()
                    if (raw.isEmpty()) continue
                    val parts = raw.split(':')
                    if (parts.size < 2) {
                        // Anonymous single-target volume like `/var/lib/data` -> allocate service-local named volume
                        val target = parts[0]
                        val synthName = "${serviceName}-${target.trim('/').replace('/', '-').ifEmpty { "vol" }}"
                        out.add(ComposeVolumeMount(source = synthName, target = target, isNamedVolume = true))
                    } else {
                        val src = parts[0]
                        val dst = parts[1]
                        val mode = parts.getOrNull(2).orEmpty()
                        val ro = mode.split(',').any { it.equals("ro", ignoreCase = true) }
                        val isNamed = src in declaredNamedVolumes || (!src.startsWith(".") && !src.startsWith("/") && !src.startsWith("~") && !src.contains('/'))
                        out.add(ComposeVolumeMount(source = src, target = dst, readOnly = ro, isNamedVolume = isNamed))
                    }
                }
                is YamlNode.Mapping -> {
                    val type = item.scalarOrNull("type")?.lowercase(Locale.ROOT).orEmpty()
                    val src = item.scalarOrNull("source").orEmpty()
                    val dst = item.scalarOrNull("target")
                        ?: throw ComposeParseException("Service '$serviceName': volume mapping missing 'target'.")
                    val ro = item.scalarOrNull("read_only")?.equals("true", ignoreCase = true) == true
                    val isNamed = type == "volume" || (type != "bind" && src in declaredNamedVolumes)
                    out.add(ComposeVolumeMount(source = src, target = dst, readOnly = ro, isNamedVolume = isNamed))
                }
                is YamlNode.Sequence -> throw ComposeParseException("Service '$serviceName': invalid nested sequence in volumes.")
            }
        }
        return out
    }

    internal fun parseDotEnv(content: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (rawLine in content.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val withoutExport = if (trimmed.startsWith("export ") && trimmed.length > 7) {
                trimmed.substring(7).trimStart()
            } else {
                trimmed
            }
            val eq = withoutExport.indexOf('=')
            if (eq <= 0) continue
            val key = withoutExport.substring(0, eq).trim()
            var value = withoutExport.substring(eq + 1).trim()
            if (value.length >= 2 && ((value.first() == '"' && value.last() == '"') || (value.first() == '\'' && value.last() == '\''))) {
                value = value.substring(1, value.length - 1)
            } else {
                val commentIdx = value.indexOf(" #")
                if (commentIdx >= 0) value = value.substring(0, commentIdx).trimEnd()
            }
            if (key.isNotEmpty()) out[key] = value
        }
        return out
    }
}

private sealed class YamlNode {
    data class Scalar(val value: String) : YamlNode()
    data class Sequence(val items: List<YamlNode>) : YamlNode()
    data class Mapping(val entries: Map<String, YamlNode>) : YamlNode()

    fun scalarOrNull(key: String): String? =
        ((this as? Mapping)?.entries?.get(key) as? Scalar)?.value
}

/**
 * Compact indentation-aware YAML subset parser covering Docker Compose files:
 * block mappings, block sequences (including inline mapping items `- key: val`),
 * flow sequences (`["a", "b"]`), flow mappings (`{ context: ./api, dockerfile: Dockerfile.dev }`),
 * quoted/unquoted scalars, and `#` comments.
 */
private object MiniYamlParser {
    private data class Line(val number: Int, val indent: Int, val text: String)

    fun parse(raw: String): YamlNode {
        val lines = preprocess(raw)
        if (lines.isEmpty()) return YamlNode.Mapping(emptyMap())
        val cursor = intArrayOf(0)
        return parseBlock(lines, cursor, lines[0].indent)
    }

    private fun preprocess(raw: String): List<Line> {
        val out = ArrayList<Line>()
        for ((idx, rawLine) in raw.lines().withIndex()) {
            val lineNo = idx + 1
            if (rawLine.contains('\t')) {
                val leading = rawLine.takeWhile { it == ' ' || it == '\t' }
                if (leading.contains('\t')) {
                    throw ComposeParseException("YAML line $lineNo uses tab indentation; use spaces.")
                }
            }
            val stripped = stripInlineComment(rawLine.trimEnd('\r'))
            val trimmed = stripped.trim()
            if (trimmed.isEmpty() || trimmed == "---" || trimmed == "...") continue
            val indent = stripped.indexOfFirst { it != ' ' }
            out.add(Line(number = lineNo, indent = indent, text = trimmed))
        }
        return out
    }

    private fun parseBlock(lines: List<Line>, cursor: IntArray, minIndent: Int): YamlNode {
        if (cursor[0] >= lines.size) return YamlNode.Mapping(emptyMap())
        val first = lines[cursor[0]]
        if (first.text.startsWith("[") || first.text.startsWith("{")) {
            cursor[0]++
            return parseFlowValue(first.text, first.number)
        }
        return if (isSequenceItem(first.text)) {
            parseSequence(lines, cursor, first.indent)
        } else {
            parseMapping(lines, cursor, minIndent)
        }
    }

    private fun isSequenceItem(text: String): Boolean =
        text == "-" || text.startsWith("- ")

    private fun parseSequence(lines: List<Line>, cursor: IntArray, seqIndent: Int): YamlNode.Sequence {
        val items = ArrayList<YamlNode>()
        while (cursor[0] < lines.size) {
            val line = lines[cursor[0]]
            if (line.indent < seqIndent || (line.indent == seqIndent && !isSequenceItem(line.text))) break
            if (line.indent > seqIndent) {
                throw ComposeParseException("YAML line ${line.number}: unexpected indentation inside sequence.")
            }
            val rest = if (line.text == "-") "" else line.text.substring(2).trim()
            cursor[0]++
            if (rest.isEmpty()) {
                if (cursor[0] < lines.size && lines[cursor[0]].indent > seqIndent) {
                    items.add(parseBlock(lines, cursor, lines[cursor[0]].indent))
                } else {
                    items.add(YamlNode.Scalar(""))
                }
            } else if (rest.startsWith("[") || rest.startsWith("{")) {
                items.add(parseFlowValue(rest, line.number))
            } else {
                val kvSplit = findKeyColon(rest)
                if (kvSplit > 0) {
                    // Inline mapping inside sequence item (`- target: 8080\n  published: 8080`)
                    val entryIndent = line.indent + 2
                    val mapEntries = LinkedHashMap<String, YamlNode>()
                    val firstKey = unquoteScalar(rest.substring(0, kvSplit).trim())
                    val firstValRaw = rest.substring(kvSplit + 1).trim()
                    if (firstValRaw.isNotEmpty()) {
                        mapEntries[firstKey] = parseInlineScalarOrFlow(firstValRaw, line.number)
                    } else if (cursor[0] < lines.size && lines[cursor[0]].indent > entryIndent) {
                        mapEntries[firstKey] = parseBlock(lines, cursor, lines[cursor[0]].indent)
                    } else {
                        mapEntries[firstKey] = YamlNode.Scalar("")
                    }
                    if (cursor[0] < lines.size && lines[cursor[0]].indent >= entryIndent && !isSequenceItem(lines[cursor[0]].text)) {
                        val tail = parseMapping(lines, cursor, lines[cursor[0]].indent)
                        mapEntries.putAll(tail.entries)
                    }
                    items.add(YamlNode.Mapping(mapEntries))
                } else {
                    items.add(YamlNode.Scalar(unquoteScalar(rest)))
                }
            }
        }
        return YamlNode.Sequence(items)
    }

    private fun parseMapping(lines: List<Line>, cursor: IntArray, mapIndent: Int): YamlNode.Mapping {
        val entries = LinkedHashMap<String, YamlNode>()
        while (cursor[0] < lines.size) {
            val line = lines[cursor[0]]
            if (line.indent < mapIndent) break
            if (line.indent == mapIndent && isSequenceItem(line.text)) break
            if (line.indent > mapIndent) {
                throw ComposeParseException("YAML line ${line.number}: unexpected indentation (${line.indent} > $mapIndent).")
            }
            val colonIdx = findKeyColon(line.text)
            if (colonIdx <= 0) {
                throw ComposeParseException("YAML line ${line.number}: expected 'key: value', got '${line.text}'.")
            }
            val key = unquoteScalar(line.text.substring(0, colonIdx).trim())
            val valRaw = line.text.substring(colonIdx + 1).trim()
            cursor[0]++

            if (valRaw.isNotEmpty()) {
                entries[key] = parseInlineScalarOrFlow(valRaw, line.number)
            } else if (cursor[0] < lines.size && lines[cursor[0]].indent > mapIndent) {
                val childIndent = lines[cursor[0]].indent
                entries[key] = parseBlock(lines, cursor, childIndent)
            } else {
                entries[key] = YamlNode.Mapping(emptyMap())
            }
        }
        return YamlNode.Mapping(entries)
    }

    private fun parseInlineScalarOrFlow(raw: String, lineNo: Int): YamlNode {
        if (raw.startsWith("[") || raw.startsWith("{")) {
            return parseFlowValue(raw, lineNo)
        }
        return YamlNode.Scalar(unquoteScalar(raw))
    }

    private fun parseFlowValue(raw: String, lineNo: Int): YamlNode {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            if (inner.isEmpty()) return YamlNode.Sequence(emptyList())
            val parts = splitTopLevelComma(inner)
            return YamlNode.Sequence(parts.map { parseInlineScalarOrFlow(it.trim(), lineNo) })
        }
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            if (inner.isEmpty()) return YamlNode.Mapping(emptyMap())
            val entries = LinkedHashMap<String, YamlNode>()
            for (part in splitTopLevelComma(inner)) {
                val p = part.trim()
                if (p.isEmpty()) continue
                val colon = findKeyColon(p)
                if (colon <= 0) throw ComposeParseException("YAML line $lineNo: invalid flow mapping entry '$p'.")
                val k = unquoteScalar(p.substring(0, colon).trim())
                val v = p.substring(colon + 1).trim()
                entries[k] = parseInlineScalarOrFlow(v, lineNo)
            }
            return YamlNode.Mapping(entries)
        }
        throw ComposeParseException("YAML line $lineNo: unclosed flow collection '$raw'.")
    }

    private fun splitTopLevelComma(s: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var inSingle = false
        var inDouble = false
        var start = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                inSingle -> if (c == '\'') inSingle = false
                inDouble -> {
                    if (c == '\\' && i + 1 < s.length) i++ else if (c == '"') inDouble = false
                }
                c == '\'' -> inSingle = true
                c == '"' -> inDouble = true
                c == '[' || c == '{' -> depth++
                c == ']' || c == '}' -> depth--
                c == ',' && depth == 0 -> {
                    out.add(s.substring(start, i))
                    start = i + 1
                }
            }
            i++
        }
        out.add(s.substring(start))
        return out
    }

    private fun findKeyColon(s: String): Int {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                inSingle -> if (c == '\'') inSingle = false
                inDouble -> {
                    if (c == '\\' && i + 1 < s.length) i++ else if (c == '"') inDouble = false
                }
                c == '\'' -> inSingle = true
                c == '"' -> inDouble = true
                c == ':' && (i + 1 == s.length || s[i + 1].isWhitespace()) -> return i
            }
            i++
        }
        return -1
    }

    private fun stripInlineComment(line: String): String {
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                inSingle -> if (c == '\'') inSingle = false
                inDouble -> {
                    if (c == '\\' && i + 1 < line.length) i++ else if (c == '"') inDouble = false
                }
                c == '\'' -> inSingle = true
                c == '"' -> inDouble = true
                c == '#' && (i == 0 || line[i - 1].isWhitespace()) -> return line.substring(0, i)
            }
            i++
        }
        return line
    }

    private fun unquoteScalar(raw: String): String {
        val s = raw.trim()
        if (s.length >= 2 && s.first() == '\'' && s.last() == '\'') {
            return s.substring(1, s.length - 1).replace("''", "'")
        }
        if (s.length >= 2 && s.first() == '"' && s.last() == '"') {
            val inner = s.substring(1, s.length - 1)
            val sb = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val c = inner[i]
                if (c == '\\' && i + 1 < inner.length) {
                    when (val next = inner[++i]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        else -> sb.append(next)
                    }
                } else {
                    sb.append(c)
                }
                i++
            }
            return sb.toString()
        }
        if (s == "~" || s.equals("null", ignoreCase = true)) return ""
        return s
    }
}
