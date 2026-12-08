package sh.haven.feature.connections

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile

/**
 * The connection list's tree: which profiles nest under which, and reordering
 * a parent's children among themselves.
 *
 * The fixture is a bastion with a jump-host child, a deeper chain under that
 * child, and a VNC profile tunnelled over the same bastion — the mix a real
 * list ends up with, since all of them are drawn as children of the bastion.
 */
class ConnectionTreeTest {

    private fun ssh(id: String, jump: String? = null, sortOrder: Int = 0) = ConnectionProfile(
        id = id, label = id, host = "$id.example", username = "u",
        jumpProfileId = jump, sortOrder = sortOrder,
    )

    private val bastion = ssh("bastion")
    private val win = ssh("win", jump = "bastion", sortOrder = 0)
    private val mac = ssh("mac", jump = "bastion", sortOrder = 1)
    private val pad = ssh("pad", jump = "mac")
    private val vnc = ConnectionProfile(
        id = "vnc", label = "vnc", host = "127.0.0.1", username = "",
        connectionType = "VNC", vncSshProfileId = "bastion", sortOrder = 2,
    )
    private val standalone = ssh("standalone")

    /** In DAO order: sortOrder, then label. */
    private val all = listOf(bastion, pad, standalone, win, mac, vnc)

    private fun childIds(parent: String, list: List<ConnectionProfile> = all) =
        groupDependents(list)[parent].orEmpty().map { it.id }

    // --- nesting ---------------------------------------------------------

    @Test fun jumpHostsAndSshForwardsNestUnderTheSameParent() {
        assertEquals(listOf("win", "mac", "vnc"), childIds("bastion"))
        assertEquals(listOf("pad"), childIds("mac"))
        assertEquals(emptyList<String>(), childIds("standalone"))
    }

    @Test fun aParentThatIsNotInTheListLeavesTheProfileTopLevel() {
        val orphan = ssh("orphan", jump = "deleted")
        assertNull(dependentParentId(orphan, setOf("orphan", "bastion")))
        assertEquals(emptyMap<String, List<ConnectionProfile>>(), groupDependents(listOf(orphan)))
    }

    @Test fun aDirectVncProfileWithAStaleSshProfileIsNotNested() {
        val direct = vnc.copy(vncSshForward = false)
        assertNull(dependentParentId(direct, setOf("bastion", "vnc")))
    }

    @Test fun smbOnlyNestsWhenItsForwardIsOn() {
        val smb = ConnectionProfile(
            id = "smb", label = "smb", host = "nas", username = "u",
            connectionType = "SMB", smbSshProfileId = "bastion",
        )
        assertNull(dependentParentId(smb, setOf("bastion", "smb")))
        assertEquals("bastion", dependentParentId(smb.copy(smbSshForward = true), setOf("bastion", "smb")))
    }

    @Test fun spiceAndGlkvmOnlyNestWhenTheirSshForwardIsOn() {
        val spice = ConnectionProfile(
            id = "spice", label = "spice", host = "vm", username = "",
            connectionType = "SPICE", spiceSshProfileId = "bastion",
        )
        assertNull(dependentParentId(spice, setOf("bastion", "spice")))
        assertEquals("bastion", dependentParentId(spice.copy(spiceSshForward = true), setOf("bastion", "spice")))

        val glkvm = ConnectionProfile(
            id = "kvm", label = "kvm", host = "pikvm", username = "admin",
            connectionType = "GLKVM", glkvmSshProfileId = "bastion",
        )
        assertNull(dependentParentId(glkvm, setOf("bastion", "kvm")))
        assertEquals("bastion", dependentParentId(glkvm.copy(glkvmSshForward = true), setOf("bastion", "kvm")))
    }

    // --- sibling order ---------------------------------------------------

    @Test fun moveSiblingSwapsWithTheNeighbour() {
        val siblings = listOf("win", "mac", "vnc")
        assertEquals(listOf("mac", "win", "vnc"), moveSibling(siblings, "win", down = true))
        assertEquals(listOf("win", "vnc", "mac"), moveSibling(siblings, "vnc", down = false))
    }

    @Test fun moveSiblingStopsAtEitherEndAndNeverLeavesTheParent() {
        val siblings = listOf("win", "mac", "vnc")
        assertNull(moveSibling(siblings, "win", down = false))
        assertNull(moveSibling(siblings, "vnc", down = true))
        assertNull(moveSibling(siblings, "standalone", down = true))
    }

    @Test fun anOverrideReordersTheStoredChildren() {
        val stored = listOf(win, mac, vnc)
        assertEquals(
            listOf("vnc", "win", "mac"),
            applySiblingOrder(stored, listOf("vnc", "win", "mac")).map { it.id },
        )
        assertEquals(stored, applySiblingOrder(stored, null))
    }

    /**
     * The override is a drag's result waiting for the database. If the
     * children changed in the meantime it describes a list that is gone, and
     * applying it would drop the new child or resurrect the deleted one.
     */
    @Test fun aStaleOverrideIsIgnored() {
        val stored = listOf(win, mac, vnc)
        assertEquals(stored, applySiblingOrder(stored, listOf("mac", "win")))
        assertEquals(stored, applySiblingOrder(stored, listOf("mac", "win", "gone")))
        assertEquals(stored, applySiblingOrder(stored, listOf("mac", "mac", "win")))
    }

    // --- blocks ----------------------------------------------------------

    @Test fun aSubtreeIsTheRowAndEverythingDrawnUnderItInListOrder() {
        val kids = groupDependents(all)
        fun childrenOf(id: String) = kids[id].orEmpty().map { it.id }
        assertEquals(listOf("bastion", "win", "mac", "pad", "vnc"), subtreeIds("bastion", ::childrenOf))
        assertEquals(listOf("mac", "pad"), subtreeIds("mac", ::childrenOf))
        assertEquals(listOf("win"), subtreeIds("win", ::childrenOf))
    }

    @Test fun aCycleInTheParentLinksTerminates() {
        val a = ssh("a", jump = "b")
        val b = ssh("b", jump = "a")
        val kids = groupDependents(listOf(a, b))
        assertEquals(listOf("a", "b"), subtreeIds("a") { id -> kids[id].orEmpty().map { it.id } })
    }

    // --- where a new child lands -----------------------------------------

    @Test fun aNewChildGoesAfterItsSiblings() {
        val fresh = ssh("fresh", jump = "bastion")
        assertEquals(3, sortOrderAfterSiblings(fresh, existing = null, all))
    }

    @Test fun theFirstChildOfAParentStartsAtZero() {
        val fresh = ssh("fresh", jump = "standalone")
        assertEquals(0, sortOrderAfterSiblings(fresh, existing = null, all))
    }

    /** A duplicate copies its source's sortOrder, which would tie with it. */
    @Test fun aDuplicatedChildGoesAfterItsSiblingsToo() {
        val copy = win.copy(id = "win-copy")
        assertEquals(3, sortOrderAfterSiblings(copy, existing = null, all))
    }

    @Test fun editingAChildInPlaceKeepsItsPosition() {
        assertNull(sortOrderAfterSiblings(win.copy(label = "renamed"), existing = win, all))
    }

    @Test fun movingAChildToAnotherParentAppendsItThere() {
        val moved = win.copy(jumpProfileId = "mac")
        assertEquals(1, sortOrderAfterSiblings(moved, existing = win, all))
    }

    @Test fun topLevelProfilesAreLeftAlone() {
        assertNull(sortOrderAfterSiblings(ssh("fresh"), existing = null, all))
        assertNull(sortOrderAfterSiblings(standalone.copy(sortOrder = 9), existing = standalone, all))
    }

    // --- search ----------------------------------------------------------

    @Test fun theFilterMatchesLabelHostAndUsernameIgnoringCase() {
        val p = ConnectionProfile(id = "p", label = "Work Mac", host = "mini.example", port = 2200, username = "ywr")
        assertTrue(matchesConnectionFilter(p, "mac"))
        assertTrue(matchesConnectionFilter(p, "MINI"))
        assertTrue(matchesConnectionFilter(p, "yw"))
        assertFalse(matchesConnectionFilter(p, "nas"))
    }

    /**
     * The field doubles as the quick-connect bar, so an address is a normal
     * thing to type into it. One that is already saved has to be found.
     */
    @Test fun theFilterMatchesAnAddressTypedTheWayTheRowShowsIt() {
        val p = ConnectionProfile(id = "p", label = "Work Mac", host = "mini.example", port = 2200, username = "ywr")
        assertTrue(matchesConnectionFilter(p, "ywr@mini.example"))
        assertTrue(matchesConnectionFilter(p, "mini.example:2200"))
        assertFalse(matchesConnectionFilter(p, "root@mini.example"))
    }

    @Test fun anEmptyFieldIsNotASearch() {
        assertFalse(matchesConnectionFilter(bastion, ""))
        assertFalse(matchesConnectionFilter(bastion, "   "))
    }

    @Test fun subtreeMatchesFilterFindsDeepGrandchildren() {
        val profileMap = all.associateBy { it.id }
        val kids = groupDependents(all)
        fun childrenOf(id: String) = kids[id].orEmpty().map { it.id }
        assertTrue(subtreeMatchesFilter("bastion", profileMap, ::childrenOf, "pad"))
        assertTrue(subtreeMatchesFilter("mac", profileMap, ::childrenOf, "pad"))
        assertFalse(subtreeMatchesFilter("win", profileMap, ::childrenOf, "pad"))
        assertFalse(subtreeMatchesFilter("bastion", profileMap, ::childrenOf, ""))
    }

    // --- collapsible jump-host subtrees (#925) ---------------------------

    @Test fun expandedParentRendersFullDepthFirstSubtreeWithIndents() {
        val kids = groupDependents(all)
        val rows = visibleDependentsUnder(
            rootId = "bastion",
            collapsedParentIds = emptySet(),
            isFiltering = false,
            childrenOf = { kids[it].orEmpty() },
        )
        assertEquals(listOf("win", "mac", "pad", "vnc"), rows.map { it.profile.id })
        assertEquals(listOf(1, 1, 2, 1), rows.map { it.indent })
        assertEquals(listOf(false, false, true, true), rows.map { it.isLastAtLevel })
        assertEquals(listOf("bastion", "bastion", "mac", "bastion"), rows.map { it.parentId })
    }

    @Test fun collapsingTopLevelJumpHostHidesAllDescendants() {
        val kids = groupDependents(all)
        val rows = visibleDependentsUnder(
            rootId = "bastion",
            collapsedParentIds = setOf("bastion"),
            isFiltering = false,
            childrenOf = { kids[it].orEmpty() },
        )
        assertEquals(emptyList<DependentEntry>(), rows)
        assertEquals(4, dependentDescendantCount("bastion") { kids[it].orEmpty().map { c -> c.id } })
    }

    @Test fun collapsingNestedJumpHostHidesOnlyItsOwnSubtree() {
        val kids = groupDependents(all)
        val rows = visibleDependentsUnder(
            rootId = "bastion",
            collapsedParentIds = setOf("mac"),
            isFiltering = false,
            childrenOf = { kids[it].orEmpty() },
        )
        assertEquals(listOf("win", "mac", "vnc"), rows.map { it.profile.id })
        assertEquals(1, dependentDescendantCount("mac") { kids[it].orEmpty().map { c -> c.id } })
        assertEquals(0, dependentDescendantCount("win") { kids[it].orEmpty().map { c -> c.id } })
    }

    @Test fun activeSearchFilterExpandsCollapsedJumpHostsSoMatchesStayVisible() {
        val kids = groupDependents(all)
        val rows = visibleDependentsUnder(
            rootId = "bastion",
            collapsedParentIds = setOf("bastion", "mac"),
            isFiltering = true,
            childrenOf = { kids[it].orEmpty() },
        )
        assertEquals(listOf("win", "mac", "pad", "vnc"), rows.map { it.profile.id })
    }

    @Test fun visibleDependentsUnderTerminatesOnParentCycles() {
        val a = ssh("a", jump = "b")
        val b = ssh("b", jump = "a")
        val kids = groupDependents(listOf(a, b))
        val rows = visibleDependentsUnder(
            rootId = "a",
            collapsedParentIds = emptySet(),
            isFiltering = false,
            childrenOf = { kids[it].orEmpty() },
        )
        assertEquals(listOf("b"), rows.map { it.profile.id })
        assertEquals(1, dependentDescendantCount("a") { kids[it].orEmpty().map { c -> c.id } })
    }

    @Test fun toggleCollapsedIdFlipsMembership() {
        val s1 = toggleCollapsedId(emptySet(), "bastion")
        assertEquals(setOf("bastion"), s1)
        val s2 = toggleCollapsedId(s1, "mac")
        assertEquals(setOf("bastion", "mac"), s2)
        val s3 = toggleCollapsedId(s2, "bastion")
        assertEquals(setOf("mac"), s3)
    }

    @Test fun profilesRoutedThroughTlsConnectionNestUnderTlsProfile() {
        val tlsGateway = ConnectionProfile(
            id = "tls-gw",
            label = "TLS Gateway",
            host = "proxy.example.com",
            port = 443,
            username = "",
            connectionType = "TLS",
            tunnelConfigId = "tunnel-stunnel-1",
        )
        val innerSsh = ssh("inner-ssh").copy(tunnelConfigId = "tunnel-stunnel-1")
        val innerRdp = ConnectionProfile(
            id = "inner-rdp",
            label = "WinBox",
            host = "10.0.0.20",
            port = 3389,
            username = "admin",
            connectionType = "RDP",
            tunnelConfigId = "tunnel-stunnel-1",
        )
        val kids = groupDependents(listOf(tlsGateway, innerSsh, innerRdp))
        assertEquals(listOf("inner-ssh", "inner-rdp"), kids["tls-gw"]?.map { it.id })
        assertNull(kids["inner-ssh"])
    }
}
