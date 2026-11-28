package sh.haven.core.data.preferences

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpTunnelPrefsDefaultTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun freshInstallDefaultsMcpTunnelExposureToFalseWhilePreservingSavedValues() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds = PreferenceDataStoreFactory.create(scope = scope) {
            tempFolder.newFile("prefs.preferences_pb")
        }
        val repo = UserPreferencesRepository(mockk<Context>(relaxed = true), ds)
        assertFalse(
            "Fresh install must default mcpWireguardEnabled (tunnel MCP exposure) to false",
            repo.mcpWireguardEnabled.first(),
        )
        assertTrue(
            "Fresh install must default mcpAllowNewPairings to true",
            repo.mcpAllowNewPairings.first(),
        )
        assertEquals("", repo.mcpTunnelAllowedPeers.first())
        assertEquals(
            UserPreferencesRepository.McpTunnelTlsMode.AUTO,
            repo.mcpTunnelTlsMode.first(),
        )

        repo.setMcpWireguardEnabled(true)
        repo.setMcpAllowNewPairings(false)
        repo.setMcpTunnelAllowedPeers("100.64.0.0/10, 200::/7")
        repo.setMcpTunnelTlsMode(UserPreferencesRepository.McpTunnelTlsMode.ALWAYS_TLS)

        assertTrue(repo.mcpWireguardEnabled.first())
        assertFalse(repo.mcpAllowNewPairings.first())
        assertEquals("100.64.0.0/10, 200::/7", repo.mcpTunnelAllowedPeers.first())
        assertEquals(
            UserPreferencesRepository.McpTunnelTlsMode.ALWAYS_TLS,
            repo.mcpTunnelTlsMode.first(),
        )
    }
}
