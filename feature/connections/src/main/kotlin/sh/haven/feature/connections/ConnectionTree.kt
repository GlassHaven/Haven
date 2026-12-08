package sh.haven.feature.connections

import sh.haven.core.data.db.entities.ConnectionProfile

/**
 * The profile a connection is drawn under in the connections list: the SSH
 * profile that carries its tunnel — a jump-host chain, or a VNC/RDP/SMB-over-SSH
 * forward. VNC/SMB are gated by their forward flag (vncSshForward defaults
 * true) so a direct connection with a stale sshProfileId isn't wrongly nested.
 *
 * Null when the connection is top-level, including when the profile it points
 * at is not in [knownIds] (deleted, or filtered out of the list).
 */
internal fun dependentParentId(
    profile: ConnectionProfile,
    knownIds: Set<String>,
    tlsOwnersByTunnelId: Map<String, String> = emptyMap(),
): String? {
    val tlsCarrierId = if (!profile.isTls) {
        profile.tunnelConfigId?.let { tlsOwnersByTunnelId[it] }
    } else {
        null
    }
    val parentId = profile.jumpProfileId
        ?: profile.vncSshProfileId?.takeIf { profile.vncSshForward }
        ?: profile.rdpSshProfileId
        ?: profile.spiceSshProfileId?.takeIf { profile.spiceSshForward }
        ?: profile.glkvmSshProfileId?.takeIf { profile.glkvmSshForward }
        ?: profile.smbSshProfileId?.takeIf { profile.smbSshForward }
        ?: tlsCarrierId
    return parentId?.takeIf { it in knownIds && it != profile.id }
}

/**
 * Children of each parent, in the order of [connections] — which is the
 * DAO's `sortOrder ASC, label ASC`, so a parent's children sort among
 * themselves by the same field the top-level list uses.
 */
internal fun groupDependents(
    connections: List<ConnectionProfile>,
): Map<String, List<ConnectionProfile>> {
    val knownIds = connections.mapTo(HashSet()) { it.id }
    val tlsOwners = connections
        .filter { it.isTls && !it.tunnelConfigId.isNullOrBlank() }
        .associate { it.tunnelConfigId!! to it.id }
    return connections
        .mapNotNull { profile -> dependentParentId(profile, knownIds, tlsOwners)?.let { it to profile } }
        .groupBy({ it.first }, { it.second })
}

/**
 * Apply a locally held sibling order on top of the stored one.
 *
 * [override] is what a drag produced and has not yet been echoed back by the
 * database. It only applies while it still names exactly the children the
 * parent has: once a child is added, removed or re-parented underneath it, the
 * override describes a list that no longer exists and the stored order wins.
 */
internal fun applySiblingOrder(
    stored: List<ConnectionProfile>,
    override: List<String>?,
): List<ConnectionProfile> {
    if (override == null || override.size != stored.size) return stored
    val byId = stored.associateBy { it.id }
    if (!byId.keys.containsAll(override) || override.toSet().size != override.size) return stored
    return override.map { byId.getValue(it) }
}

/**
 * Move [id] one place among its [siblings]. Returns null when it is not one of
 * them, or is already at the end it is being moved towards — a dependent never
 * leaves its parent by being dragged.
 */
internal fun moveSibling(siblings: List<String>, id: String, down: Boolean): List<String>? {
    val here = siblings.indexOf(id)
    val there = if (down) here + 1 else here - 1
    if (here < 0 || there !in siblings.indices) return null
    return siblings.toMutableList().apply {
        this[here] = siblings[there]
        this[there] = id
    }
}

/**
 * [rootId] followed by everything drawn beneath it, in list order. These rows
 * travel together when one of them is dragged, and together make up the block
 * a dragged sibling has to step over.
 *
 * Guards against a cycle in the parent links the same way the list does (#116).
 */
internal fun subtreeIds(rootId: String, childrenOf: (String) -> List<String>): List<String> {
    val out = mutableListOf<String>()
    val seen = HashSet<String>()
    val stack = ArrayDeque<String>().apply { addFirst(rootId) }
    while (stack.isNotEmpty()) {
        val id = stack.removeFirst()
        if (!seen.add(id)) continue
        out += id
        childrenOf(id).asReversed().forEach { stack.addFirst(it) }
    }
    return out
}

/**
 * The sortOrder a profile being saved should carry so that it lands *after*
 * its siblings, or null to leave its sortOrder alone.
 *
 * Only for a profile arriving under a parent — newly created there, duplicated
 * there, or moved there from somewhere else. Without this it arrives with the
 * default sortOrder 0 (or its source's), which drops it at the top of — or
 * into the middle of — an order the user arranged by hand.
 */
internal fun sortOrderAfterSiblings(
    profile: ConnectionProfile,
    existing: ConnectionProfile?,
    all: List<ConnectionProfile>,
): Int? {
    val others = all.filter { it.id != profile.id }
    val knownIds = others.mapTo(HashSet()) { it.id }
    val tlsOwners = others
        .filter { it.isTls && !it.tunnelConfigId.isNullOrBlank() }
        .associate { it.tunnelConfigId!! to it.id }
    val parentId = dependentParentId(profile, knownIds, tlsOwners) ?: return null
    if (existing != null && dependentParentId(existing, knownIds, tlsOwners) == parentId) return null
    val siblings = others.filter { dependentParentId(it, knownIds, tlsOwners) == parentId }
    return (siblings.maxOfOrNull { it.sortOrder } ?: -1) + 1
}

/**
 * Whether [profile] is one the list's search field is asking for: [text]
 * appears in its label, host, username or `user@host:port`, ignoring case. Blank text matches
 * nothing — an empty field is not a search.
 */
internal fun matchesConnectionFilter(profile: ConnectionProfile, text: String): Boolean {
    if (text.isBlank()) return false
    val query = text.lowercase()
    return profile.label.lowercase().contains(query) ||
        profile.host.lowercase().contains(query) ||
        profile.username.lowercase().contains(query) ||
        // The address as the row shows it, so typing user@host for a machine
        // that is already saved finds it instead of only offering to dial.
        "${profile.username}@${profile.host}:${profile.port}".lowercase().contains(query)
}

/**
 * Whether [rootId] or any dependent nested beneath it (at any depth) matches
 * the list's search filter [text].
 */
internal fun subtreeMatchesFilter(
    rootId: String,
    profileMap: Map<String, ConnectionProfile>,
    childrenOf: (String) -> List<String>,
    text: String,
): Boolean {
    if (text.isBlank()) return false
    return subtreeIds(rootId, childrenOf).any { id ->
        profileMap[id]?.let { matchesConnectionFilter(it, text) } == true
    }
}

/** One dependent row emitted by [visibleDependentsUnder] in list order. */
internal data class DependentEntry(
    val profile: ConnectionProfile,
    val parentId: String,
    val indent: Int,
    val isLastAtLevel: Boolean,
)

/**
 * Total number of dependent descendants beneath [rootId] (excluding [rootId]
 * itself), guarded against cycles in parent links (#116).
 */
internal fun dependentDescendantCount(
    rootId: String,
    childrenOf: (String) -> List<String>,
): Int = (subtreeIds(rootId, childrenOf).size - 1).coerceAtLeast(0)

/**
 * Depth-first list of dependent rows to render beneath [rootId] (#925).
 *
 * Parents listed in [collapsedParentIds] hide their subtrees during normal
 * browsing so long jump-host lists stay compact and draggable; when
 * [isFiltering] is true, collapsed subtrees expand automatically so matching
 * sub-connections remain visible.
 */
internal fun visibleDependentsUnder(
    rootId: String,
    collapsedParentIds: Set<String>,
    isFiltering: Boolean,
    childrenOf: (String) -> List<ConnectionProfile>,
): List<DependentEntry> {
    if (!isFiltering && rootId in collapsedParentIds) return emptyList()
    val out = mutableListOf<DependentEntry>()
    val visited = HashSet<String>().apply { add(rootId) }
    val stack = ArrayDeque<DependentEntry>()
    val topKids = childrenOf(rootId)
    for (i in topKids.indices.reversed()) {
        stack.addFirst(
            DependentEntry(
                profile = topKids[i],
                parentId = rootId,
                indent = 1,
                isLastAtLevel = i == topKids.lastIndex,
            ),
        )
    }
    while (stack.isNotEmpty()) {
        val row = stack.removeFirst()
        val dep = row.profile
        if (!visited.add(dep.id)) continue
        out += row
        if (!isFiltering && dep.id in collapsedParentIds) continue
        val grandKids = childrenOf(dep.id)
        for (i in grandKids.indices.reversed()) {
            stack.addFirst(
                DependentEntry(
                    profile = grandKids[i],
                    parentId = dep.id,
                    indent = row.indent + 1,
                    isLastAtLevel = i == grandKids.lastIndex,
                ),
            )
        }
    }
    return out
}

/** Flip [id]'s membership in a collapsed-IDs set (#925). */
internal fun toggleCollapsedId(current: Set<String>, id: String): Set<String> =
    if (id in current) current - id else current + id
