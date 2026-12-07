package sh.haven.feature.connections

import sh.haven.core.data.db.entities.ConnectionProfile

enum class SshImportFormat {
    OPENSSH_CONFIG,
    NETCATTY_JSON,
    GENERIC_JSON,
    CSV,
}

data class ImportedSshHost(
    val sourceId: String,
    val label: String,
    val host: String,
    val port: Int = 22,
    val username: String = "",
    val useMosh: Boolean = false,
    val groupName: String? = null,
    val jumpTargetRef: String? = null,
)

data class SshImportParseResult(
    val format: SshImportFormat,
    val hosts: List<ImportedSshHost>,
    val declaredGroups: List<String> = emptyList(),
    val skippedUnsupported: Int = 0,
)

/**
 * Bulk SSH host importer (#933) supporting:
 * 1. OpenSSH client configuration files (`~/.ssh/config`) with `Host` aliases,
 *    wildcard defaults (`Host *`, `Host *.prod.internal`) using first-match-wins
 *    semantics, `%h` hostname token expansion, `ProxyJump`, and `# group: <Name>`
 *    comments.
 * 2. Netcatty-mobile (`netcatty-mobile-export.json`) and generic host-list JSON
 *    exports (`hosts`, `customGroups`, `protocol` `ssh`/`mosh`, `hostChain.hostIds`).
 * 3. CSV files (with or without headers, `,`/`;`/`\t` delimiters, quoted fields,
 *    and `[ssh://][user@]host[:port]` endpoints including IPv6).
 */
object SshHostImportParser {

    fun parse(rawInput: String): SshImportParseResult {
        val cleaned = rawInput.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val trimmed = cleaned.trim()
        require(trimmed.isNotEmpty()) { "Input is empty." }

        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return parseJson(trimmed)
        }
        if (looksLikeOpenSshConfig(cleaned)) {
            return parseOpenSshConfig(cleaned)
        }
        return parseCsv(cleaned)
    }

    /**
     * Returns indices in [candidates] that already match a saved SSH connection in
     * [existingProfiles] by `(host, port, username)` (case-insensitive on host and
     * username, or `(host, port, label)` when the imported username is blank).
     */
    fun findDuplicateIndices(
        candidates: List<ImportedSshHost>,
        existingProfiles: List<ConnectionProfile>,
    ): Set<Int> {
        val sshExisting = existingProfiles.filter { it.isSsh }
        val exactEndpoints = sshExisting.mapTo(HashSet()) {
            Triple(it.host.trim().lowercase(), it.port, it.username.trim().lowercase())
        }
        val hostPortLabels = sshExisting.mapTo(HashSet()) {
            Triple(it.host.trim().lowercase(), it.port, it.label.trim().lowercase())
        }
        val seenInBatch = HashSet<Triple<String, Int, String>>()
        val duplicates = HashSet<Int>()
        candidates.forEachIndexed { index, candidate ->
            val h = candidate.host.trim().lowercase()
            val u = candidate.username.trim().lowercase()
            val l = candidate.label.trim().lowercase()
            val endpointKey = Triple(h, candidate.port, u)
            val matchesSaved = endpointKey in exactEndpoints ||
                (u.isEmpty() && Triple(h, candidate.port, l) in hostPortLabels)
            val duplicateInBatch = !seenInBatch.add(
                if (u.isEmpty()) Triple(h, candidate.port, "label:$l") else endpointKey,
            )
            if (matchesSaved || duplicateInBatch) {
                duplicates.add(index)
            }
        }
        return duplicates
    }

    // --- Format detection ---

    private val SSH_BLOCK_LINE_REGEX = Regex("""^\s*(?:host|match)(?:\s+|=)\S+.*$""", RegexOption.IGNORE_CASE)
    private val GROUP_COMMENT_REGEX = Regex("""^\s*#\s*@?group\s*[:=]\s*(.+?)\s*$""", RegexOption.IGNORE_CASE)

    private fun looksLikeOpenSshConfig(text: String): Boolean =
        text.lineSequence().any { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@any false
            if (!SSH_BLOCK_LINE_REGEX.matches(t)) return@any false
            // Exclude a CSV header row like `host,port,user` or `host;port;user`.
            val afterKeyword = t.replaceFirst(Regex("""^(?:host|match)""", RegexOption.IGNORE_CASE), "")
            afterKeyword.startsWith(" ") || afterKeyword.startsWith("\t") || afterKeyword.startsWith("=")
        }

    // --- 1. OpenSSH ~/.ssh/config parser ---

    private data class SshStanza(
        val isMatchBlock: Boolean,
        val patterns: List<String>,
        val groupComment: String?,
        val options: MutableMap<String, String> = LinkedHashMap(),
    )

    private fun parseOpenSshConfig(text: String): SshImportParseResult {
        val stanzas = mutableListOf<SshStanza>()
        // Implicit leading stanza for top-of-file global directives before the first `Host`.
        var current = SshStanza(isMatchBlock = false, patterns = listOf("*"), groupComment = null)
        var pendingGroupComment: String? = null

        for (rawLine in text.lineSequence()) {
            GROUP_COMMENT_REGEX.matchEntire(rawLine)?.let { m ->
                pendingGroupComment = m.groupValues[1].trim().takeIf { it.isNotEmpty() }
                continue
            }
            val stripped = stripSshComment(rawLine).trim()
            if (stripped.isEmpty()) continue
            val (key, rawVal) = splitSshDirective(stripped) ?: continue
            val lowerKey = key.lowercase()
            if (lowerKey == "host") {
                if (current.options.isNotEmpty() || stanzas.isNotEmpty()) {
                    stanzas.add(current)
                }
                val patterns = tokenizeSshArgs(rawVal)
                current = SshStanza(
                    isMatchBlock = false,
                    patterns = patterns,
                    groupComment = pendingGroupComment,
                )
                pendingGroupComment = null
            } else if (lowerKey == "match") {
                if (current.options.isNotEmpty() || stanzas.isNotEmpty()) {
                    stanzas.add(current)
                }
                current = SshStanza(isMatchBlock = true, patterns = emptyList(), groupComment = null)
                pendingGroupComment = null
            } else if (!current.isMatchBlock) {
                // OpenSSH first-match-wins within a stanza too.
                val unquoted = unquoteSshSingleValue(rawVal)
                current.options.putIfAbsent(lowerKey, unquoted)
            }
        }
        if (current.options.isNotEmpty() || stanzas.isNotEmpty()) {
            stanzas.add(current)
        }

        // Collect concrete aliases in declaration order along with their originating stanza.
        data class ConcreteAlias(val alias: String, val groupName: String?)
        val concreteAliases = mutableListOf<ConcreteAlias>()
        val seenAliases = HashSet<String>()
        for (stanza in stanzas) {
            if (stanza.isMatchBlock) continue
            for (pat in stanza.patterns) {
                if (isConcreteSshHostPattern(pat) && seenAliases.add(pat)) {
                    concreteAliases.add(ConcreteAlias(pat, stanza.groupComment))
                }
            }
        }

        val hosts = mutableListOf<ImportedSshHost>()
        val groups = LinkedHashSet<String>()
        for ((alias, stanzaGroup) in concreteAliases) {
            // Evaluate all matching stanzas in file order; first value per key wins.
            val effective = LinkedHashMap<String, String>()
            var resolvedGroup = stanzaGroup
            for (stanza in stanzas) {
                if (stanza.isMatchBlock) continue
                if (sshPatternsMatch(stanza.patterns, alias)) {
                    for ((k, v) in stanza.options) {
                        effective.putIfAbsent(k, v)
                    }
                    if (resolvedGroup == null && stanza.groupComment != null &&
                        stanza.patterns.any { isConcreteSshHostPattern(it) }
                    ) {
                        resolvedGroup = stanza.groupComment
                    }
                }
            }

            val rawHostName = effective["hostname"]?.replace("%h", alias)?.trim().orEmpty()
            val resolvedHost = rawHostName.ifEmpty { alias }.trim().removeSurrounding("[", "]")
            if (resolvedHost.isEmpty()) continue
            val port = effective["port"]?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 22
            val user = effective["user"]?.trim().orEmpty()
            val rawProxyJump = effective["proxyjump"]?.trim().orEmpty()
            val jumpRef = if (rawProxyJump.isEmpty() || rawProxyJump.equals("none", ignoreCase = true)) {
                null
            } else {
                // Multi-hop `bastion1,bastion2`: immediate jump for this target is the last hop.
                val lastHop = rawProxyJump.split(',').map { it.trim() }.lastOrNull { it.isNotEmpty() }
                lastHop?.let { parseEndpointSpec(it).host.ifEmpty { it } }
            }
            resolvedGroup?.let { groups.add(it) }
            hosts.add(
                ImportedSshHost(
                    sourceId = alias,
                    label = alias,
                    host = resolvedHost,
                    port = port,
                    username = user,
                    useMosh = false,
                    groupName = resolvedGroup,
                    jumpTargetRef = jumpRef,
                ),
            )
        }

        return SshImportParseResult(
            format = SshImportFormat.OPENSSH_CONFIG,
            hosts = hosts,
            declaredGroups = groups.toList(),
        )
    }

    private fun isConcreteSshHostPattern(pattern: String): Boolean =
        pattern.isNotBlank() &&
            !pattern.startsWith("!") &&
            !pattern.contains('*') &&
            !pattern.contains('?')

    private fun sshPatternsMatch(patterns: List<String>, alias: String): Boolean {
        if (patterns.isEmpty()) return false
        var matchedPositive = false
        for (pat in patterns) {
            if (pat.startsWith("!")) {
                val neg = pat.substring(1)
                if (neg.isNotEmpty() && wildcardMatches(neg, alias)) return false
            } else if (wildcardMatches(pat, alias)) {
                matchedPositive = true
            }
        }
        return matchedPositive
    }

    private fun wildcardMatches(pattern: String, text: String): Boolean {
        if (pattern == "*") return true
        val sb = StringBuilder("^")
        for (ch in pattern) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
        }
        sb.append('$')
        return Regex(sb.toString(), RegexOption.IGNORE_CASE).matches(text)
    }

    private fun stripSshComment(line: String): String {
        var inQuotes = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') {
                inQuotes = !inQuotes
            } else if (c == '#' && !inQuotes) {
                return line.substring(0, i)
            }
        }
        return line
    }

    private fun splitSshDirective(line: String): Pair<String, String>? {
        var i = 0
        while (i < line.length && !line[i].isWhitespace() && line[i] != '=') i++
        if (i == 0 || i >= line.length) return null
        val key = line.substring(0, i).trim()
        var rest = line.substring(i).trimStart()
        if (rest.startsWith("=")) {
            rest = rest.substring(1).trimStart()
        }
        return if (key.isNotEmpty() && rest.isNotEmpty()) key to rest else null
    }

    private fun tokenizeSshArgs(raw: String): List<String> {
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        for (ch in raw) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch.isWhitespace() && !inQuotes -> {
                    if (cur.isNotEmpty()) {
                        tokens.add(cur.toString())
                        cur.setLength(0)
                    }
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) tokens.add(cur.toString())
        return tokens
    }

    private fun unquoteSshSingleValue(raw: String): String {
        val t = raw.trim()
        return if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            t.substring(1, t.length - 1)
        } else {
            t
        }
    }

    // --- 2. JSON parser (Netcatty-mobile & generic host JSON) ---

    private fun parseJson(text: String): SshImportParseResult {
        val root = try {
            MiniJsonParser(text).parseRoot()
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid JSON: ${e.message}", e)
        }

        val isNetcattyVault: Boolean
        val hostObjects: List<Map<String, Any?>>
        val declaredGroups = LinkedHashSet<String>()

        when (root) {
            is Map<*, *> -> {
                val customGroups = (root["customGroups"] as? List<*>)
                    ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                    .orEmpty()
                declaredGroups.addAll(customGroups)
                isNetcattyVault = root.containsKey("customGroups") || root.containsKey("snippets") ||
                    ((root["hosts"] as? List<*>)?.any { (it as? Map<*, *>)?.containsKey("hostChain") == true || (it as? Map<*, *>)?.containsKey("authMethod") == true } == true)
                val listCandidate = (root["hosts"] as? List<*>)
                    ?: (root["connections"] as? List<*>)
                    ?: (root["sessions"] as? List<*>)
                    ?: (root["servers"] as? List<*>)
                    ?: throw IllegalArgumentException("JSON object has no 'hosts' or 'connections' array.")
                hostObjects = listCandidate.mapNotNull { entry ->
                    @Suppress("UNCHECKED_CAST")
                    entry as? Map<String, Any?>
                }
            }
            is List<*> -> {
                isNetcattyVault = false
                hostObjects = root.mapNotNull { entry ->
                    @Suppress("UNCHECKED_CAST")
                    entry as? Map<String, Any?>
                }
            }
            else -> throw IllegalArgumentException("Expected a JSON object or array of hosts.")
        }

        var skipped = 0
        val hosts = mutableListOf<ImportedSshHost>()
        hostObjects.forEachIndexed { idx, obj ->
            val protocol = (obj["protocol"] ?: obj["type"] ?: obj["connectionType"])
                ?.toString()?.trim()?.lowercase()
            if (protocol != null && protocol.isNotEmpty() && protocol != "ssh" && protocol != "mosh") {
                skipped++
                return@forEachIndexed
            }
            val rawHostField = (
                obj["hostname"] ?: obj["host"] ?: obj["address"] ?: obj["ip"] ?: obj["server"]
                )?.toString()?.trim().orEmpty()
            if (rawHostField.isEmpty()) {
                skipped++
                return@forEachIndexed
            }
            val parsedEndpoint = parseEndpointSpec(rawHostField)
            if (parsedEndpoint.host.isEmpty()) {
                skipped++
                return@forEachIndexed
            }
            val explicitPort = (obj["port"] as? Number)?.toInt()
                ?: obj["port"]?.toString()?.trim()?.toIntOrNull()
            val port = (explicitPort ?: parsedEndpoint.port ?: 22).takeIf { it in 1..65535 } ?: 22
            val username = (obj["username"] ?: obj["user"])?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: parsedEndpoint.username.orEmpty()
            val label = (obj["label"] ?: obj["name"] ?: obj["title"] ?: obj["alias"])
                ?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: parsedEndpoint.host
            val groupName = (obj["group"] ?: obj["groupName"] ?: obj["folder"])
                ?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            groupName?.let { declaredGroups.add(it) }
            val sourceId = obj["id"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: "json-$idx-$label"
            val useMosh = protocol == "mosh" || (obj["useMosh"] as? Boolean == true)
            val chainIds = ((obj["hostChain"] as? Map<*, *>)?.get("hostIds") as? List<*>)
                ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            val jumpRef = chainIds.lastOrNull()
                ?: (obj["proxyJump"] ?: obj["jumpHost"] ?: obj["jumpProfileId"])
                    ?.toString()?.trim()?.takeIf { it.isNotEmpty() }

            hosts.add(
                ImportedSshHost(
                    sourceId = sourceId,
                    label = label,
                    host = parsedEndpoint.host,
                    port = port,
                    username = username,
                    useMosh = useMosh,
                    groupName = groupName,
                    jumpTargetRef = jumpRef,
                ),
            )
        }

        return SshImportParseResult(
            format = if (isNetcattyVault) SshImportFormat.NETCATTY_JSON else SshImportFormat.GENERIC_JSON,
            hosts = hosts,
            declaredGroups = declaredGroups.toList(),
            skippedUnsupported = skipped,
        )
    }

    // --- 3. CSV / host-list parser ---

    private val HOST_HEADERS = setOf("host", "hostname", "ip", "address", "server", "ip_address", "host_name")
    private val LABEL_HEADERS = setOf("label", "name", "display_name", "displayname", "title", "alias")
    private val PORT_HEADERS = setOf("port", "ssh_port", "sshport")
    private val USER_HEADERS = setOf("user", "username", "login", "ssh_user")
    private val GROUP_HEADERS = setOf("group", "group_name", "groupname", "folder", "category", "environment")
    private val JUMP_HEADERS = setOf("jump", "proxyjump", "proxy_jump", "jumphost", "jump_host", "bastion")
    private val PROTO_HEADERS = setOf("protocol", "type", "transport")

    private fun parseCsv(text: String): SshImportParseResult {
        val nonEmptyLines = text.lineSequence()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            .toList()
        if (nonEmptyLines.isEmpty()) {
            return SshImportParseResult(SshImportFormat.CSV, emptyList())
        }

        val delimiter = detectCsvDelimiter(nonEmptyLines.first())
        val rows = parseCsvRows(nonEmptyLines.joinToString("\n"), delimiter)
            .filter { row -> row.any { it.isNotBlank() } }
        if (rows.isEmpty()) {
            return SshImportParseResult(SshImportFormat.CSV, emptyList())
        }

        val firstNorm = rows.first().map { normalizeHeaderName(it) }
        val hasHeader = isCsvHeaderRow(firstNorm)

        val hosts = mutableListOf<ImportedSshHost>()
        val groups = LinkedHashSet<String>()
        var skipped = 0

        if (hasHeader) {
            val hostCol = firstNorm.indexOfFirst { it in HOST_HEADERS }
            val labelCol = firstNorm.indexOfFirst { it in LABEL_HEADERS }
            val portCol = firstNorm.indexOfFirst { it in PORT_HEADERS }
            val userCol = firstNorm.indexOfFirst { it in USER_HEADERS }
            val groupCol = firstNorm.indexOfFirst { it in GROUP_HEADERS }
            val jumpCol = firstNorm.indexOfFirst { it in JUMP_HEADERS }
            val protoCol = firstNorm.indexOfFirst { it in PROTO_HEADERS }

            if (hostCol < 0) {
                throw IllegalArgumentException("CSV header must include a host/hostname column.")
            }

            rows.drop(1).forEachIndexed { idx, cols ->
                val proto = cols.getOrNull(protoCol)?.trim()?.lowercase().orEmpty()
                if (proto.isNotEmpty() && proto != "ssh" && proto != "mosh") {
                    skipped++
                    return@forEachIndexed
                }
                val rawHost = cols.getOrNull(hostCol)?.trim().orEmpty()
                val ep = parseEndpointSpec(rawHost)
                if (ep.host.isEmpty()) {
                    skipped++
                    return@forEachIndexed
                }
                val portCell = cols.getOrNull(portCol)?.trim().orEmpty()
                val port = (portCell.toIntOrNull()?.takeIf { it in 1..65535 }) ?: ep.port ?: 22
                val username = cols.getOrNull(userCol)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: ep.username.orEmpty()
                val label = cols.getOrNull(labelCol)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: ep.host
                val groupName = cols.getOrNull(groupCol)?.trim()?.takeIf { it.isNotEmpty() }
                val jumpRef = cols.getOrNull(jumpCol)?.trim()?.takeIf { it.isNotEmpty() }
                groupName?.let { groups.add(it) }
                hosts.add(
                    ImportedSshHost(
                        sourceId = "csv-$idx-$label",
                        label = label,
                        host = ep.host,
                        port = port,
                        username = username,
                        useMosh = proto == "mosh",
                        groupName = groupName,
                        jumpTargetRef = jumpRef,
                    ),
                )
            }
        } else {
            rows.forEachIndexed { idx, cols ->
                val trimmedCols = cols.map { it.trim() }
                val candidate = parseHeaderlessCsvRow(idx, trimmedCols)
                if (candidate == null) {
                    skipped++
                } else {
                    candidate.groupName?.let { groups.add(it) }
                    hosts.add(candidate)
                }
            }
        }

        return SshImportParseResult(
            format = SshImportFormat.CSV,
            hosts = hosts,
            declaredGroups = groups.toList(),
            skippedUnsupported = skipped,
        )
    }

    private fun normalizeHeaderName(raw: String): String =
        raw.trim().lowercase().replace(Regex("""[\s-]+"""), "_")

    private fun isCsvHeaderRow(normCols: List<String>): Boolean {
        if (normCols.isEmpty()) return false
        val hasHostCol = normCols.any { it in HOST_HEADERS }
        if (!hasHostCol) return false
        if (normCols.size == 1) return normCols[0] in HOST_HEADERS
        val knownAll = HOST_HEADERS + LABEL_HEADERS + PORT_HEADERS + USER_HEADERS +
            GROUP_HEADERS + JUMP_HEADERS + PROTO_HEADERS + setOf("notes", "description", "tags", "id")
        val recognizedCount = normCols.count { it in knownAll }
        return recognizedCount >= 2
    }

    private fun parseHeaderlessCsvRow(idx: Int, cols: List<String>): ImportedSshHost? {
        return when (cols.size) {
            0 -> null
            1 -> {
                val ep = parseEndpointSpec(cols[0])
                if (ep.host.isEmpty()) return null
                ImportedSshHost(
                    sourceId = "csv-$idx-${ep.host}",
                    label = ep.host,
                    host = ep.host,
                    port = ep.port ?: 22,
                    username = ep.username.orEmpty(),
                )
            }
            2 -> {
                val secondAsPort = cols[1].toIntOrNull()?.takeIf { it in 1..65535 }
                if (secondAsPort != null) {
                    val ep = parseEndpointSpec(cols[0])
                    if (ep.host.isEmpty()) return null
                    ImportedSshHost(
                        sourceId = "csv-$idx-${ep.host}",
                        label = ep.host,
                        host = ep.host,
                        port = secondAsPort,
                        username = ep.username.orEmpty(),
                    )
                } else {
                    val ep = parseEndpointSpec(cols[1])
                    if (ep.host.isEmpty()) return null
                    val label = cols[0].ifEmpty { ep.host }
                    ImportedSshHost(
                        sourceId = "csv-$idx-$label",
                        label = label,
                        host = ep.host,
                        port = ep.port ?: 22,
                        username = ep.username.orEmpty(),
                    )
                }
            }
            3 -> {
                val ep = parseEndpointSpec(cols[1])
                if (ep.host.isEmpty()) return null
                val label = cols[0].ifEmpty { ep.host }
                val thirdAsPort = cols[2].toIntOrNull()?.takeIf { it in 1..65535 }
                ImportedSshHost(
                    sourceId = "csv-$idx-$label",
                    label = label,
                    host = ep.host,
                    port = thirdAsPort ?: ep.port ?: 22,
                    username = if (thirdAsPort != null) ep.username.orEmpty() else cols[2].ifEmpty { ep.username.orEmpty() },
                )
            }
            else -> {
                val ep = parseEndpointSpec(cols[1])
                if (ep.host.isEmpty()) return null
                val label = cols[0].ifEmpty { ep.host }
                val thirdAsPort = cols[2].toIntOrNull()?.takeIf { it in 1..65535 }
                val fourthAsPort = cols[3].toIntOrNull()?.takeIf { it in 1..65535 }
                val port: Int
                val username: String
                val groupName: String?
                if (thirdAsPort != null) {
                    port = thirdAsPort
                    username = cols[3].ifEmpty { ep.username.orEmpty() }
                    groupName = cols.getOrNull(4)?.takeIf { it.isNotEmpty() }
                } else if (fourthAsPort != null) {
                    port = fourthAsPort
                    username = cols[2].ifEmpty { ep.username.orEmpty() }
                    groupName = cols.getOrNull(4)?.takeIf { it.isNotEmpty() }
                } else {
                    port = ep.port ?: 22
                    username = cols[2].ifEmpty { ep.username.orEmpty() }
                    groupName = cols[3].takeIf { it.isNotEmpty() }
                }
                ImportedSshHost(
                    sourceId = "csv-$idx-$label",
                    label = label,
                    host = ep.host,
                    port = port,
                    username = username,
                    groupName = groupName,
                )
            }
        }
    }

    private fun detectCsvDelimiter(firstLine: String): Char {
        var inQuotes = false
        var commas = 0
        var semis = 0
        var tabs = 0
        for (c in firstLine) {
            when {
                c == '"' -> inQuotes = !inQuotes
                !inQuotes && c == ',' -> commas++
                !inQuotes && c == ';' -> semis++
                !inQuotes && c == '\t' -> tabs++
            }
        }
        return when {
            tabs > commas && tabs >= semis -> '\t'
            semis > commas -> ';'
            else -> ','
        }
    }

    private fun parseCsvRows(content: String, delimiter: Char): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < content.length) {
            val c = content[i]
            when {
                inQuotes -> {
                    if (c == '"') {
                        if (i + 1 < content.length && content[i + 1] == '"') {
                            cell.append('"')
                            i++
                        } else {
                            inQuotes = false
                        }
                    } else {
                        cell.append(c)
                    }
                }
                c == '"' -> inQuotes = true
                c == delimiter -> {
                    row.add(cell.toString())
                    cell.setLength(0)
                }
                c == '\n' -> {
                    row.add(cell.toString())
                    cell.setLength(0)
                    rows.add(row)
                    row = mutableListOf()
                }
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) {
            row.add(cell.toString())
            rows.add(row)
        }
        return rows
    }

    // --- Endpoint helper (`[ssh://][user@]host[:port]`, IPv4/FQDN/IPv6-safe) ---

    internal data class ParsedEndpoint(
        val host: String,
        val port: Int? = null,
        val username: String? = null,
    )

    internal fun parseEndpointSpec(rawSpec: String): ParsedEndpoint {
        var s = rawSpec.trim()
        if (s.isEmpty()) return ParsedEndpoint("")
        if (s.startsWith("ssh://", ignoreCase = true)) {
            s = s.substring(6).substringBefore('/')
        } else if (s.startsWith("mosh://", ignoreCase = true)) {
            s = s.substring(7).substringBefore('/')
        }
        val atIdx = s.lastIndexOf('@')
        val user = if (atIdx > 0) s.substring(0, atIdx).trim().takeIf { it.isNotEmpty() } else null
        val hostPort = if (atIdx >= 0) s.substring(atIdx + 1).trim() else s

        if (hostPort.startsWith("[")) {
            val closeIdx = hostPort.indexOf(']')
            if (closeIdx > 1) {
                val ipv6 = hostPort.substring(1, closeIdx).trim()
                val after = hostPort.substring(closeIdx + 1).trim()
                val port = if (after.startsWith(":")) {
                    after.substring(1).toIntOrNull()?.takeIf { it in 1..65535 }
                } else {
                    null
                }
                return ParsedEndpoint(host = ipv6, port = port, username = user)
            }
        }

        val firstColon = hostPort.indexOf(':')
        val lastColon = hostPort.lastIndexOf(':')
        // Unbracketed IPv6 literal has multiple colons — keep intact without stripping `:port`.
        if (firstColon > 0 && firstColon == lastColon) {
            val maybePort = hostPort.substring(lastColon + 1).toIntOrNull()?.takeIf { it in 1..65535 }
            if (maybePort != null) {
                return ParsedEndpoint(
                    host = hostPort.substring(0, lastColon).trim(),
                    port = maybePort,
                    username = user,
                )
            }
        }
        return ParsedEndpoint(host = hostPort.trim(), port = null, username = user)
    }

    // --- Minimal dependency-free RFC 8259 JSON parser ---

    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parseRoot(): Any? {
            skipWs()
            val v = parseValue()
            skipWs()
            if (pos != src.length) {
                throw IllegalArgumentException("Unexpected trailing character at offset $pos")
            }
            return v
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't', 'f' -> parseBoolean()
                'n' -> parseNull()
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected '${src[pos]}' at offset $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                if (pos >= src.length || src[pos] != '"') {
                    throw IllegalArgumentException("Expected string key at offset $pos")
                }
                val key = parseString()
                skipWs()
                if (pos >= src.length || src[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' at offset $pos")
                }
                pos++
                map[key] = parseValue()
                skipWs()
                if (pos >= src.length) throw IllegalArgumentException("Unterminated JSON object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at offset $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            skipWs()
            val list = ArrayList<Any?>()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                if (pos >= src.length) throw IllegalArgumentException("Unterminated JSON array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at offset $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("Bad \\uXXXX escape")
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw IllegalArgumentException("Bad \\u$hex escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape \\$esc")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseBoolean(): Boolean {
            return when {
                src.startsWith("true", pos) -> {
                    pos += 4
                    true
                }
                src.startsWith("false", pos) -> {
                    pos += 5
                    false
                }
                else -> throw IllegalArgumentException("Invalid token at offset $pos")
            }
        }

        private fun parseNull(): Any? {
            if (src.startsWith("null", pos)) {
                pos += 4
                return null
            }
            throw IllegalArgumentException("Invalid token at offset $pos")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos].isDigit()) pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos].isDigit()) pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw IllegalArgumentException("Invalid number '$token'")
            } else {
                token.toLongOrNull() ?: throw IllegalArgumentException("Invalid number '$token'")
            }
        }
    }
}
