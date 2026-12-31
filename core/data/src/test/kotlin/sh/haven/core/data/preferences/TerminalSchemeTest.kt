package sh.haven.core.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import sh.haven.core.data.preferences.UserPreferencesRepository.TerminalColorScheme

/** The user's own colour schemes: storage, lookup and what happens once one is gone. */
@RunWith(RobolectricTestRunner::class)
class TerminalSchemeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val mine = TerminalScheme(
        key = "custom:1",
        label = "Mine \"quoted\"",
        background = 0xFF000000,
        foreground = 0xFFAAAAFF,
        ansi = List(16) { 0xFF000000L or (it * 0x0F0E0DL) },
    )

    private fun repo() = UserPreferencesRepository(
        RuntimeEnvironment.getApplication(),
        PreferenceDataStoreFactory.create { tempFolder.newFile("p${System.nanoTime()}.preferences_pb") },
    )

    @Test
    fun `schemes round-trip through storage`() {
        val other = mine.copy(key = "custom:2", label = "Other")
        assertEquals(listOf(mine, other), TerminalScheme.decodeList(TerminalScheme.encodeList(listOf(mine, other))))
    }

    @Test
    fun `damaged entries are skipped and the rest kept`() {
        val good = TerminalScheme.encodeList(listOf(mine)).removeSurrounding("[", "]")
        val bad = listOf(
            "7",
            good.replace("custom:1", "HAVEN"),
            good.replace("[\"#000000\",", "["),
            good.replace("#AAAAFF", "blue"),
            good.replace("Mine \\\"quoted\\\"", " "),
        )
        assertEquals(listOf(mine), TerminalScheme.decodeList("[${(bad + good + good).joinToString(",")}]"))
        for (broken in listOf(null, "", "{}", "[")) {
            assertEquals("$broken", emptyList<TerminalScheme>(), TerminalScheme.decodeList(broken))
        }
    }

    @Test
    fun `keys resolve to built-in and custom schemes`() {
        for (scheme in TerminalColorScheme.entries) {
            assertEquals(scheme.scheme, TerminalScheme.resolve(scheme.name, listOf(mine)))
        }
        assertEquals(mine, TerminalScheme.resolve(mine.key, listOf(mine)))
        assertNull(TerminalScheme.resolve(mine.key, emptyList()))
        assertNull(TerminalScheme.resolve(null, listOf(mine)))
    }

    @Test
    fun `saving adds or replaces, and selections follow an edit`() = runBlocking {
        val repo = repo()
        repo.saveTerminalCustomScheme(mine)
        repo.setTerminalColorScheme(mine)
        val renamed = mine.copy(label = "Renamed", background = 0xFF101010)
        repo.saveTerminalCustomScheme(renamed)
        assertEquals(listOf(renamed), repo.terminalCustomSchemes.first())
        assertEquals(renamed, repo.terminalColorScheme.first())
    }

    @Test
    fun `deleting a scheme returns its users to the defaults`() = runBlocking {
        val repo = repo()
        repo.saveTerminalCustomScheme(mine)
        repo.setTerminalColorScheme(mine)
        repo.setTerminalLightColorScheme(mine)
        repo.setTerminalDarkColorScheme(mine)
        repo.deleteTerminalCustomScheme(mine.key)
        assertEquals(emptyList<TerminalScheme>(), repo.terminalCustomSchemes.first())
        assertEquals(TerminalColorScheme.HAVEN.scheme, repo.terminalColorScheme.first())
        assertEquals(TerminalColorScheme.LIGHT.scheme, repo.terminalLightColorScheme.first())
        assertEquals(TerminalColorScheme.HAVEN.scheme, repo.terminalDarkColorScheme.first())
    }

    @Test
    fun `a built-in scheme cannot be overwritten`() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repo().saveTerminalCustomScheme(TerminalColorScheme.NORD.scheme) }
        }
    }

    @Test
    fun `hex colours parse to opaque values and round-trip`() {
        for ((text, colour) in mapOf("#000000" to 0xFF000000, "aaaaff" to 0xFFAAAAFF, " #1A2b3C " to 0xFF1A2B3C)) {
            assertEquals(text, colour, TerminalScheme.parseHex(text))
        }
        assertEquals("#00000A", TerminalScheme.formatHex(0xFF00000A))
        for (bad in listOf(null, "", "#FFF", "#12345G", "#FF000000", "black")) {
            assertNull("$bad", TerminalScheme.parseHex(bad))
        }
    }
}
