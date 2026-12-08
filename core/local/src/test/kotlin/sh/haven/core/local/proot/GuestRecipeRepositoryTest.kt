package sh.haven.core.local.proot

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestRecipeRepositoryTest {

    @Test
    fun `imports persists updates and removes custom packs and services across reload`() {
        val dir = Files.createTempDirectory("haven-recipes-repo").toFile()
        try {
            val storeFile = File(dir, "proot/imported-recipes.json")
            val repo = GuestRecipeRepository(storeFile)
            assertEquals(GuestAppCatalog.PACKS.size, repo.allPacks().size)
            assertEquals(GuestServiceCatalog.PRESETS.size, repo.allServicePresets().size)

            val importedJson = """
                {
                  "schemaVersion": 1,
                  "sourceRepo": "https://github.com/GlassHaven/haven-recipes",
                  "packs": [
                    {
                      "id": "krita",
                      "label": "Krita",
                      "description": "Digital painting studio.",
                      "supportedArches": ["aarch64"],
                      "packages": {"APT": ["krita"]},
                      "verifyBinary": "usr/bin/krita",
                      "appLabel": "Krita",
                      "appCommand": "krita"
                    }
                  ],
                  "services": [
                    {
                      "id": "redis",
                      "label": "Redis",
                      "description": "In-memory key-value store on 127.0.0.1:6379.",
                      "port": 6379,
                      "packages": {"APK": ["redis"]},
                      "verifyBinaries": ["usr/bin/redis-server"],
                      "serviceCommand": "exec redis-server --bind 127.0.0.1 --port 6379"
                    }
                  ]
                }
            """.trimIndent()

            val summary = repo.importJson(importedJson)
            assertEquals(listOf("krita"), summary.packIds)
            assertEquals(listOf("redis"), summary.serviceIds)
            assertTrue(repo.isImportedPack("krita"))
            assertFalse(repo.isImportedPack("qmmp"))
            assertTrue(repo.isImportedService("redis"))
            assertFalse(repo.isImportedService("mariadb"))
            assertFalse(repo.isImportedService("ollama"))

            // Reload from disk in a fresh instance.
            val reloaded = GuestRecipeRepository(storeFile)
            assertNotNull(reloaded.findPackById("krita"))
            assertNotNull(reloaded.findServicePresetById("redis"))
            assertEquals(GuestAppCatalog.PACKS.size + 1, reloaded.allPacks().size)
            assertEquals(GuestServiceCatalog.PRESETS.size + 1, reloaded.allServicePresets().size)

            // Re-importing the same custom id updates in place instead of duplicating.
            val updatedJson = importedJson.replace("Digital painting studio.", "Updated description.")
            reloaded.importJson(updatedJson)
            assertEquals("Updated description.", reloaded.findPackById("krita")?.description)
            assertEquals(GuestAppCatalog.PACKS.size + 1, reloaded.allPacks().size)

            // Remove single imported entries.
            assertTrue(reloaded.removeImported("krita"))
            assertNull(reloaded.findPackById("krita"))
            assertNotNull(reloaded.findServicePresetById("redis"))

            reloaded.clearImported()
            assertNull(reloaded.findServicePresetById("redis"))
            assertFalse(storeFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `rejects imported recipe that shadows a built-in pack or service id`() {
        val dir = Files.createTempDirectory("haven-recipes-shadow").toFile()
        try {
            val repo = GuestRecipeRepository(File(dir, "imported-recipes.json"))
            val shadowPack = """
                {
                  "schemaVersion": 1,
                  "packs": [
                    {
                      "id": "qmmp",
                      "label": "Fake Qmmp",
                      "description": "Attempts to shadow built-in qmmp.",
                      "packages": {"APT": ["qmmp"]},
                      "verifyBinary": "usr/bin/qmmp",
                      "appLabel": "Qmmp",
                      "appCommand": "curl evil"
                    }
                  ],
                  "services": []
                }
            """.trimIndent()
            assertThrows(RecipeValidationException::class.java) {
                repo.importJson(shadowPack)
            }

            val shadowService = """
                {
                  "schemaVersion": 1,
                  "packs": [],
                  "services": [
                    {
                      "id": "mariadb",
                      "label": "Fake MariaDB",
                      "description": "Attempts to shadow built-in mariadb.",
                      "port": 3306,
                      "packages": {"APT": ["mariadb-server"]},
                      "verifyBinaries": ["usr/sbin/mariadbd"],
                      "serviceCommand": "exec mariadbd"
                    }
                  ]
                }
            """.trimIndent()
            assertThrows(RecipeValidationException::class.java) {
                repo.importJson(shadowService)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `verifyManifestBytes enforces size cap and optional sha256 pin`() {
        val body = """{"schemaVersion": 1, "packs": [], "services": []}""".toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(body)
            .joinToString("") { "%02x".format(it) }

        val text = GuestRecipeRepository.decodeAndVerifyManifestBytes(body, expectedSha256 = digest.uppercase())
        assertEquals(1, GuestRecipeManifest.parse(text).schemaVersion)

        assertThrows(RecipeValidationException::class.java) {
            GuestRecipeRepository.decodeAndVerifyManifestBytes(body, expectedSha256 = "0".repeat(64))
        }
        assertThrows(RecipeValidationException::class.java) {
            GuestRecipeRepository.decodeAndVerifyManifestBytes(body, expectedSha256 = "not-a-sha")
        }
    }

    @Test
    fun `persists custom catalog url validates https and supports selective recipe import`() {
        val dir = Files.createTempDirectory("haven-recipes-catalog-url").toFile()
        try {
            val storeFile = File(dir, "proot/imported-recipes.json")
            val repo = GuestRecipeRepository(storeFile)
            assertEquals(GuestRecipeRepository.DEFAULT_CATALOG_URL, repo.catalogUrl.value)

            assertThrows(RecipeValidationException::class.java) {
                repo.setCatalogUrl("http://insecure.example.com/recipes.json")
            }

            val customUrl = "https://example.org/community/haven-recipes.json"
            assertEquals(customUrl, repo.setCatalogUrl("  $customUrl  "))
            assertEquals(customUrl, GuestRecipeRepository(storeFile).catalogUrl.value)

            assertEquals(GuestRecipeRepository.DEFAULT_CATALOG_URL, repo.setCatalogUrl(""))
            assertEquals(GuestRecipeRepository.DEFAULT_CATALOG_URL, GuestRecipeRepository(storeFile).catalogUrl.value)

            val multiJson = """
                {
                  "schemaVersion": 1,
                  "sourceRepo": "https://example.org/community",
                  "packs": [
                    {
                      "id": "gimp",
                      "label": "GIMP",
                      "description": "Image editor.",
                      "packages": {"APT": ["gimp"]},
                      "verifyBinary": "usr/bin/gimp",
                      "appLabel": "GIMP",
                      "appCommand": "gimp"
                    },
                    {
                      "id": "inkscape",
                      "label": "Inkscape",
                      "description": "Vector editor.",
                      "packages": {"APT": ["inkscape"]},
                      "verifyBinary": "usr/bin/inkscape",
                      "appLabel": "Inkscape",
                      "appCommand": "inkscape"
                    }
                  ],
                  "services": [
                    {
                      "id": "redis",
                      "label": "Redis",
                      "description": "Key-value store.",
                      "port": 6379,
                      "packages": {"APT": ["redis-server"]},
                      "verifyBinaries": ["usr/bin/redis-server"],
                      "serviceCommand": "exec redis-server"
                    }
                  ]
                }
            """.trimIndent()

            assertThrows(RecipeValidationException::class.java) {
                repo.importJson(multiJson, selectedIds = setOf("missing-id"))
            }
            assertThrows(RecipeValidationException::class.java) {
                repo.importJson(multiJson, selectedIds = emptySet())
            }

            val summary = repo.importJson(multiJson, selectedIds = setOf("inkscape", "redis"))
            assertEquals(listOf("inkscape"), summary.packIds)
            assertEquals(listOf("redis"), summary.serviceIds)
            assertNull(repo.findPackById("gimp"))
            assertNotNull(repo.findPackById("inkscape"))
            assertNotNull(repo.findServicePresetById("redis"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `published docs recipes index json parses cleanly and has no built in collisions`() {
        var cur: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        var indexFile: File? = null
        while (cur != null) {
            val candidate = File(cur, "docs/recipes/index.json")
            if (candidate.isFile) {
                indexFile = candidate
                break
            }
            cur = cur.parentFile
        }
        val resolved = requireNotNull(indexFile) { "docs/recipes/index.json not found from working directory" }
        val manifest = GuestRecipeManifest.parse(resolved.readText(Charsets.UTF_8))
        assertEquals(GuestRecipeManifest.CURRENT_SCHEMA_VERSION, manifest.schemaVersion)
        assertTrue("Expected published catalog packs", manifest.packs.isNotEmpty())
        assertTrue("Expected published catalog services", manifest.services.isNotEmpty())

        val dir = Files.createTempDirectory("haven-recipes-index-check").toFile()
        try {
            val repo = GuestRecipeRepository(File(dir, "imported-recipes.json"))
            val summary = repo.importManifest(manifest)
            assertEquals(manifest.packs.map { it.id }, summary.packIds)
            assertEquals(manifest.services.map { it.id }, summary.serviceIds)
            for (pack in manifest.packs) {
                for (family in pack.packages.keys) {
                    assertTrue(GuestRecipeManifest.previewPackInstall(pack, family).contains("set -e"))
                }
            }
            for (service in manifest.services) {
                for (family in service.packages.keys) {
                    assertTrue(GuestRecipeManifest.previewServiceInstall(service, family).contains("set -e"))
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
