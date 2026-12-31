package sh.haven.app.agent

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import sh.haven.core.data.agent.ConsentLevel
import sh.haven.core.data.preferences.TerminalScheme
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.preferences.UserPreferencesRepository.TerminalColorScheme
import sh.haven.core.mcp.McpError

class TerminalSchemeToolProviderTest {

    private val nord = TerminalColorScheme.NORD.scheme
    private val mine = nord.copy(key = "custom:1", label = "Mine")
    private val custom = MutableStateFlow(listOf(mine))
    private val prefs = mockk<UserPreferencesRepository> {
        every { terminalCustomSchemes } returns custom
        every { terminalColorScheme } returns MutableStateFlow(nord)
        coEvery { saveTerminalCustomScheme(any()) } answers {
            val scheme = firstArg<TerminalScheme>()
            custom.value = custom.value.filterNot { it.key == scheme.key } + scheme
        }
        coEvery { deleteTerminalCustomScheme(any()) } answers {
            custom.value = custom.value.filterNot { it.key == firstArg<String>() }
        }
    }
    private val tools = TerminalSchemeToolProvider(prefs).tools()

    private suspend fun call(name: String, vararg args: Pair<String, Any>): JSONObject =
        tools.getValue(name).handle(JSONObject(args.toMap())).structured!!

    private suspend fun assertRejected(expected: String, name: String, vararg args: Pair<String, Any>) {
        val before = custom.value
        try {
            call(name, *args)
        } catch (e: McpError) {
            assertTrue(e.message, e.message!!.contains(expected))
            assertEquals(before, custom.value)
            return
        }
        fail("expected McpError containing \"$expected\"")
    }

    @Test
    fun `reading is free, saving asks once and deleting asks every time`() {
        assertEquals(ConsentLevel.NEVER, tools.getValue("list_terminal_color_schemes").consentLevel)
        assertEquals(ConsentLevel.ONCE_PER_SESSION, tools.getValue("save_terminal_color_scheme").consentLevel)
        assertEquals(ConsentLevel.EVERY_CALL, tools.getValue("delete_terminal_color_scheme").consentLevel)
    }

    @Test
    fun `list reports every scheme with its colours and the active one`() = runTest {
        val result = call("list_terminal_color_schemes")
        assertEquals("NORD", result.getString("active"))
        val schemes = result.getJSONArray("schemes")
        assertEquals(TerminalColorScheme.entries.size + 1, schemes.length())
        val byKey = (0 until schemes.length()).map(schemes::getJSONObject).associateBy { it.getString("key") }
        val listed = byKey.getValue("custom:1")
        assertEquals("Mine", listed.getString("name"))
        assertTrue(listed.getBoolean("custom"))
        assertEquals("#2E3440", listed.getString("background"))
        assertEquals(16, listed.getJSONArray("ansi").length())
        assertFalse(byKey.getValue("NORD").getBoolean("custom"))
        assertTrue(byKey.getValue("MATERIAL_YOU").getBoolean("dynamic"))
    }

    @Test
    fun `create copies the base and changes only the given colours`() = runTest {
        val result = call(
            "save_terminal_color_scheme",
            "name" to "Night", "base" to "dracula", "background" to "#000000",
        )
        val saved = custom.value.last()
        val dracula = TerminalColorScheme.DRACULA.scheme
        assertTrue(saved.isCustom)
        assertEquals(dracula.copy(key = saved.key, label = "Night", background = 0xFF000000), saved)
        assertEquals(saved.key, result.getString("key"))
        assertEquals("#000000", result.getString("background"))
    }

    @Test
    fun `create without a base copies the scheme in use`() = runTest {
        call("save_terminal_color_scheme", "name" to "Copy")
        val saved = custom.value.last()
        assertEquals(nord.copy(key = saved.key, label = "Copy"), saved)
    }

    @Test
    fun `edit finds the scheme by name and keeps its key`() = runTest {
        val ansi = List(16) { "#%06X".format(it) }
        call(
            "save_terminal_color_scheme",
            "scheme" to "mine", "name" to "Renamed", "foreground" to "ABCDEF", "ansi" to JSONArray(ansi),
        )
        assertEquals(
            mine.copy(label = "Renamed", foreground = 0xFFABCDEF, ansi = List(16) { 0xFF000000L + it }),
            custom.value.single(),
        )
    }

    @Test
    fun `invalid saves change nothing`() = runTest {
        val save = "save_terminal_color_scheme"
        assertRejected("name is required", save, "base" to "NORD")
        assertRejected("already exists", save, "name" to "nord")
        assertRejected("already exists", save, "name" to "Mine")
        assertRejected("longer than", save, "name" to "x".repeat(41))
        assertRejected("Unknown colour scheme", save, "name" to "New", "base" to "nope")
        assertRejected("built in", save, "scheme" to "NORD", "background" to "#000000")
        assertRejected("background must be", save, "scheme" to "Mine", "background" to "black")
        assertRejected("array of 16", save, "scheme" to "Mine", "ansi" to JSONArray(listOf("#000000")))
        assertRejected("ansi[0]", save, "scheme" to "Mine", "ansi" to JSONArray(List(16) { "red" }))
        coVerify(exactly = 0) { prefs.saveTerminalCustomScheme(any()) }
    }

    @Test
    fun `a shared name is refused and a key picks the scheme`() = runTest {
        val twin = mine.copy(key = "custom:2")
        custom.value = listOf(mine, twin)
        assertRejected("custom:1, custom:2", "delete_terminal_color_scheme", "scheme" to "Mine")
        assertRejected("custom:1, custom:2", "save_terminal_color_scheme", "scheme" to "Mine", "background" to "#000000")
        call("delete_terminal_color_scheme", "scheme" to "custom:1")
        assertEquals(listOf(twin), custom.value)
    }

    @Test
    fun `Material You cannot be copied and base is refused when editing`() = runTest {
        assertRejected("follows the device theme", "save_terminal_color_scheme", "name" to "New", "base" to "MATERIAL_YOU")
        assertRejected("only for creating", "save_terminal_color_scheme", "scheme" to "Mine", "base" to "NORD")
    }

    @Test
    fun `the delete prompt names a scheme passed by key`() {
        val prompt = tools.getValue("delete_terminal_color_scheme").summarise(JSONObject().put("scheme", "custom:1"))
        assertEquals("Delete terminal colour scheme \"Mine\" (custom:1)?", prompt)
    }

    @Test
    fun `delete removes the user's schemes only`() = runTest {
        assertRejected("built in", "delete_terminal_color_scheme", "scheme" to "NORD")
        assertRejected("Unknown colour scheme", "delete_terminal_color_scheme", "scheme" to "")
        call("delete_terminal_color_scheme", "scheme" to "Mine")
        assertTrue(custom.value.isEmpty())
    }
}
