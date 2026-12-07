package sh.haven.feature.connections

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.haven.core.data.db.entities.ConnectionProfile

class SshHostImportParserTest {

    @Test
    fun `parses OpenSSH config with first-match-wins wildcards, hostname token expansion, ProxyJump, and group comments`() {
        val sshConfig = """
            # Global fallback at top
            ServerAliveInterval 60

            # group: Bastions
            Host bastion
                HostName bastion.example.com
                User jumpuser
                Port 2222
                ProxyJump none

            # @group: Production
            Host web1 web2
                HostName %h.prod.internal
                User deploy

            Host *.prod.internal web*
                Port 2200
                User fallback-prod
                ProxyJump bastion

            Host *
                User defaultuser
                Port 22

            Match host *.ignored
                User should-not-apply
        """.trimIndent()

        val result = SshHostImportParser.parse(sshConfig)
        assertEquals(SshImportFormat.OPENSSH_CONFIG, result.format)
        assertEquals(listOf("Bastions", "Production"), result.declaredGroups)
        assertEquals(3, result.hosts.size)

        val bastion = result.hosts[0]
        assertEquals("bastion", bastion.label)
        assertEquals("bastion.example.com", bastion.host)
        assertEquals(2222, bastion.port)
        assertEquals("jumpuser", bastion.username)
        assertEquals("Bastions", bastion.groupName)
        assertNull("ProxyJump none must clear jump host", bastion.jumpTargetRef)

        val web1 = result.hosts[1]
        assertEquals("web1", web1.label)
        assertEquals("web1.prod.internal", web1.host)
        assertEquals(2200, web1.port)
        assertEquals("deploy", web1.username) // first-match-wins over wildcard fallback-prod / defaultuser
        assertEquals("Production", web1.groupName)
        assertEquals("bastion", web1.jumpTargetRef)

        val web2 = result.hosts[2]
        assertEquals("web2", web2.label)
        assertEquals("web2.prod.internal", web2.host)
        assertEquals(2200, web2.port)
        assertEquals("deploy", web2.username)
        assertEquals("bastion", web2.jumpTargetRef)
    }

    @Test
    fun `parses Netcatty-mobile export JSON with customGroups, mosh protocol, jump chain, and skips telnet`() {
        val netcattyJson = """
            {
              "customGroups": ["Production", "Staging", "Personal"],
              "hosts": [
                {
                  "id": "host-bastion-1",
                  "label": "Prod Bastion",
                  "hostname": "203.0.113.10",
                  "username": "ops",
                  "port": 2222,
                  "protocol": "ssh",
                  "group": "Production",
                  "authMethod": "key"
                },
                {
                  "id": "host-app-1",
                  "label": "App Roaming",
                  "hostname": "10.10.0.25",
                  "username": "ubuntu",
                  "port": 22,
                  "protocol": "mosh",
                  "group": "Production",
                  "hostChain": { "hostIds": ["host-bastion-1"] }
                },
                {
                  "id": "host-router-telnet",
                  "label": "Legacy Switch",
                  "hostname": "192.168.1.2",
                  "username": "admin",
                  "port": 23,
                  "protocol": "telnet"
                }
              ],
              "keys": [],
              "snippets": []
            }
        """.trimIndent()

        val result = SshHostImportParser.parse(netcattyJson)
        assertEquals(SshImportFormat.NETCATTY_JSON, result.format)
        assertEquals(listOf("Production", "Staging", "Personal"), result.declaredGroups)
        assertEquals(1, result.skippedUnsupported)
        assertEquals(2, result.hosts.size)

        val bastion = result.hosts[0]
        assertEquals("host-bastion-1", bastion.sourceId)
        assertEquals("Prod Bastion", bastion.label)
        assertEquals("203.0.113.10", bastion.host)
        assertEquals(2222, bastion.port)
        assertEquals("ops", bastion.username)
        assertFalse(bastion.useMosh)
        assertEquals("Production", bastion.groupName)

        val app = result.hosts[1]
        assertEquals("App Roaming", app.label)
        assertTrue(app.useMosh)
        assertEquals("host-bastion-1", app.jumpTargetRef)
        assertEquals("Production", app.groupName)
    }

    @Test
    fun `parses CSV with headers, quoted commas, IPv6 endpoints, and headerless rows`() {
        val headerCsv = """
            Display Name,Hostname,Port,Username,Group
            "Prod DB, East",db1.example.com,2222,postgres,Production
            IPv6 Edge,[2001:db8::42]:2201,2201,admin,Staging
            Inline Spec,deploy@10.0.5.9:2202,,,Personal
        """.trimIndent()

        val res1 = SshHostImportParser.parse(headerCsv)
        assertEquals(SshImportFormat.CSV, res1.format)
        assertEquals(3, res1.hosts.size)
        assertEquals("Prod DB, East", res1.hosts[0].label)
        assertEquals("db1.example.com", res1.hosts[0].host)
        assertEquals(2222, res1.hosts[0].port)
        assertEquals("postgres", res1.hosts[0].username)
        assertEquals("Production", res1.hosts[0].groupName)

        assertEquals("2001:db8::42", res1.hosts[1].host)
        assertEquals(2201, res1.hosts[1].port)

        assertEquals("10.0.5.9", res1.hosts[2].host)
        assertEquals(2202, res1.hosts[2].port)
        assertEquals("deploy", res1.hosts[2].username)
        assertEquals("Personal", res1.hosts[2].groupName)

        val headerless = """
            homelab,root@192.168.1.50:2222
            2001:db8::99
        """.trimIndent()
        val res2 = SshHostImportParser.parse(headerless)
        assertEquals(2, res2.hosts.size)
        assertEquals("homelab", res2.hosts[0].label)
        assertEquals("192.168.1.50", res2.hosts[0].host)
        assertEquals(2222, res2.hosts[0].port)
        assertEquals("root", res2.hosts[0].username)
        assertEquals("2001:db8::99", res2.hosts[1].host)
        assertEquals(22, res2.hosts[1].port)
    }

    @Test
    fun `findDuplicateIndices detects saved SSH matches and within-batch duplicates while ignoring non-SSH`() {
        val saved = listOf(
            ConnectionProfile(label = "Prod 1", host = "10.0.0.1", port = 22, username = "ubuntu", connectionType = "SSH"),
            ConnectionProfile(label = "Desktop RDP", host = "10.0.0.2", port = 22, username = "ubuntu", connectionType = "RDP"),
        )
        val candidates = listOf(
            ImportedSshHost(sourceId = "1", label = "p1", host = "10.0.0.1", port = 22, username = "UBUNTU"),
            ImportedSshHost(sourceId = "2", label = "p2", host = "10.0.0.2", port = 22, username = "ubuntu"),
            ImportedSshHost(sourceId = "3", label = "p2-dup", host = "10.0.0.2", port = 22, username = "ubuntu"),
            ImportedSshHost(sourceId = "4", label = "p1-diff-user", host = "10.0.0.1", port = 22, username = "root"),
        )
        val dups = SshHostImportParser.findDuplicateIndices(candidates, saved)
        assertEquals(setOf(0, 2), dups)
    }

    @Test
    fun `executeSshHostImport creates missing file groups, reuses existing groups, and links intra-batch jump hosts`() =
        kotlinx.coroutines.test.runTest {
            val savedGroups = mutableListOf(
                sh.haven.core.data.db.entities.ConnectionGroup(id = "grp-prod", label = "production", sortOrder = 0),
            )
            val savedProfiles = mutableListOf(
                ConnectionProfile(id = "existing-jump", label = "EdgeJump", host = "edge.example.com", port = 22, username = "ops"),
            )
            val groupDao = io.mockk.mockk<sh.haven.core.data.db.ConnectionGroupDao>(relaxed = true) {
                io.mockk.coEvery { getAll() } answers { savedGroups.toList() }
                io.mockk.coEvery { upsert(any()) } answers {
                    val g = firstArg<sh.haven.core.data.db.entities.ConnectionGroup>()
                    savedGroups.removeAll { it.id == g.id }
                    savedGroups.add(g)
                }
            }
            val repo = io.mockk.mockk<sh.haven.core.data.repository.ConnectionRepository>(relaxed = true) {
                io.mockk.coEvery { getAll() } answers { savedProfiles.toList() }
                io.mockk.coEvery { save(any()) } answers {
                    val p = firstArg<ConnectionProfile>()
                    savedProfiles.removeAll { it.id == p.id }
                    savedProfiles.add(p)
                }
            }

            val selected = listOf(
                ImportedSshHost(
                    sourceId = "bastion-1",
                    label = "Prod Bastion",
                    host = "198.51.100.1",
                    port = 2222,
                    username = "ops",
                    groupName = "Production",
                ),
                ImportedSshHost(
                    sourceId = "app-1",
                    label = "Staging App",
                    host = "10.20.0.5",
                    port = 22,
                    username = "deploy",
                    useMosh = true,
                    groupName = "Staging",
                    jumpTargetRef = "bastion-1",
                ),
                ImportedSshHost(
                    sourceId = "db-1",
                    label = "Internal DB",
                    host = "10.20.0.9",
                    port = 22,
                    username = "postgres",
                    jumpTargetRef = "EdgeJump",
                ),
            )

            val summary = executeSshHostImport(
                selected = selected,
                skippedCount = 1,
                destination = ConnectionsViewModel.DestinationGroupChoice.FromFile,
                connectionGroupDao = groupDao,
                repository = repo,
            )

            assertEquals(3, summary.importedCount)
            assertEquals(1, summary.skippedCount)
            assertEquals("only Staging should be newly created; Production reused case-insensitively", 1, summary.createdGroupsCount)

            val bastion = savedProfiles.first { it.label == "Prod Bastion" }
            assertEquals("grp-prod", bastion.groupId)
            assertNull(bastion.jumpProfileId)

            val stagingGroup = savedGroups.first { it.label == "Staging" }
            val app = savedProfiles.first { it.label == "Staging App" }
            assertEquals(stagingGroup.id, app.groupId)
            assertTrue(app.useMosh)
            assertEquals("intra-batch jump host linked to newly assigned UUID", bastion.id, app.jumpProfileId)

            val db = savedProfiles.first { it.label == "Internal DB" }
            assertNull(db.groupId)
            assertEquals("existing saved jump host linked by label", "existing-jump", db.jumpProfileId)
        }
}
