package sh.haven.core.data.db

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Room migration tests for [HavenDatabase]. Each test materializes the
 * *previous* schema straight from the committed JSON under
 * `core/data/schemas` (via [MigrationTestHelper]), seeds rows at the old
 * shape, then reopens the file through `Room.databaseBuilder` with the
 * real migration registered — so the migration itself runs and the DAO
 * reads prove the new column exists with the right type and default.
 *
 * Opening through the builder (rather than the helper's
 * `runMigrationsAndValidate`) deliberately avoids depending on the
 * freshly generated schema JSON being packaged into test assets before
 * first build; the compiled Room implementation is authoritative.
 */
@RunWith(RobolectricTestRunner::class)
class HavenDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        HavenDatabase::class.java,
    )

    @Test
    fun `migration 87 to 88 adds nullable hardwareAlias to ssh_keys`() {
        val dbName = "migration-test-87.db"
        helper.createDatabase(dbName, 87).apply {
            execSQL(
                """
                INSERT INTO ssh_keys (
                    id, label, keyType, privateKeyBytes,
                    publicKeyOpenSsh, fingerprintSha256, createdAt,
                    isEncrypted, biometricProtected, enabledForAuth
                ) VALUES (
                    'legacy-1', 'work laptop', 'ssh-ed25519', x'010203',
                    'ssh-ed25519 AAAA', 'SHA256:legacy', 42,
                    0, 0, 1
                )
                """.trimIndent()
            )
            close()
        }

        val db = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            HavenDatabase::class.java,
            dbName,
        )
            .addMigrations(
                HavenDatabase.MIGRATION_87_88,
                HavenDatabase.MIGRATION_88_89,
                HavenDatabase.MIGRATION_89_90,
                HavenDatabase.MIGRATION_90_91,
                HavenDatabase.MIGRATION_91_92,
                HavenDatabase.MIGRATION_92_93,
                HavenDatabase.MIGRATION_93_94,
                HavenDatabase.MIGRATION_94_95,
                HavenDatabase.MIGRATION_95_96,
                HavenDatabase.MIGRATION_96_97,
                HavenDatabase.MIGRATION_97_98,
                HavenDatabase.MIGRATION_98_99,
                HavenDatabase.MIGRATION_99_100,
                HavenDatabase.MIGRATION_100_101,
                HavenDatabase.MIGRATION_101_102,
            )
            .build()

        db.openHelper.writableDatabase // force open + migration
        try {
            runBlocking {
                val dao = db.sshKeyDao()

                // Pre-existing software rows migrate to hardwareAlias = NULL
                // (they are software keys by definition).
                assertNull(dao.getById("legacy-1")?.hardwareAlias)

                // A hardware-resident row round-trips its Android Keystore alias.
                dao.upsert(hardwareKey("hw-1", alias = "haven_hw_hw-1"))
                assertEquals("haven_hw_hw-1", dao.getById("hw-1")?.hardwareAlias)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration 88 to 89 adds nullable keyboardLayout to connection_profiles`() {
        val dbName = "migration-test-88.db"
        helper.createDatabase(dbName, 88).close()

        val db = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            HavenDatabase::class.java,
            dbName,
        )
            .addMigrations(
                HavenDatabase.MIGRATION_88_89,
                HavenDatabase.MIGRATION_89_90,
                HavenDatabase.MIGRATION_90_91,
                HavenDatabase.MIGRATION_91_92,
                HavenDatabase.MIGRATION_92_93,
                HavenDatabase.MIGRATION_93_94,
                HavenDatabase.MIGRATION_94_95,
                HavenDatabase.MIGRATION_95_96,
                HavenDatabase.MIGRATION_96_97,
                HavenDatabase.MIGRATION_97_98,
                HavenDatabase.MIGRATION_98_99,
                HavenDatabase.MIGRATION_99_100,
                HavenDatabase.MIGRATION_100_101,
                HavenDatabase.MIGRATION_101_102,
            )
            .build()

        db.openHelper.writableDatabase
        try {
            runBlocking {
                val dao = db.connectionDao()
                val spiceProfile = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "spice-es-1",
                    label = "Debian 13 SPICE",
                    host = "192.168.122.10",
                    port = 5900,
                    username = "",
                    connectionType = "SPICE",
                    spicePort = 5900,
                    keyboardLayout = "es-ES",
                )
                dao.upsert(spiceProfile)
                assertEquals("es-ES", dao.getById("spice-es-1")?.keyboardLayout)

                val defaultProfile = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "spice-auto-1",
                    label = "Auto Layout SPICE",
                    host = "192.168.122.11",
                    port = 5900,
                    username = "",
                    connectionType = "SPICE",
                    spicePort = 5900,
                )
                dao.upsert(defaultProfile)
                assertNull(dao.getById("spice-auto-1")?.keyboardLayout)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration 89 to 90 adds nullable localShellMode to connection_profiles`() {
        val dbName = "migration-test-89.db"
        helper.createDatabase(dbName, 89).close()

        val db = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            HavenDatabase::class.java,
            dbName,
        )
            .addMigrations(
                HavenDatabase.MIGRATION_89_90,
                HavenDatabase.MIGRATION_90_91,
                HavenDatabase.MIGRATION_91_92,
                HavenDatabase.MIGRATION_92_93,
                HavenDatabase.MIGRATION_93_94,
                HavenDatabase.MIGRATION_94_95,
                HavenDatabase.MIGRATION_95_96,
                HavenDatabase.MIGRATION_96_97,
                HavenDatabase.MIGRATION_97_98,
                HavenDatabase.MIGRATION_98_99,
                HavenDatabase.MIGRATION_99_100,
                HavenDatabase.MIGRATION_100_101,
                HavenDatabase.MIGRATION_101_102,
            )
            .build()

        db.openHelper.writableDatabase
        try {
            runBlocking {
                val dao = db.connectionDao()
                val shizukuProfile = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "local-shizuku-1",
                    label = "Shizuku Shell",
                    host = "",
                    port = 22,
                    username = "",
                    connectionType = "LOCAL",
                    localShellMode = "SHIZUKU",
                )
                dao.upsert(shizukuProfile)
                val loaded = dao.getById("local-shizuku-1")
                assertEquals("SHIZUKU", loaded?.localShellMode)
                assertEquals(
                    sh.haven.core.data.db.entities.ConnectionProfile.LocalShellMode.SHIZUKU,
                    loaded?.resolvedLocalShellMode,
                )

                val legacyAndroid = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "local-android-legacy",
                    label = "Android Shell",
                    host = "",
                    port = 22,
                    username = "",
                    connectionType = "LOCAL",
                    useAndroidShell = true,
                )
                dao.upsert(legacyAndroid)
                val loadedLegacy = dao.getById("local-android-legacy")
                assertNull(loadedLegacy?.localShellMode)
                assertEquals(
                    sh.haven.core.data.db.entities.ConnectionProfile.LocalShellMode.ANDROID_SHELL,
                    loadedLegacy?.resolvedLocalShellMode,
                )
            }
        } finally {
            db.close()
        }
    }

    /**
     * The full registered chain from the last shipped schema (85) to the
     * current one (90): GLKVM's five connection_profiles columns (86→87),
     * ssh_keys.hardwareAlias (87→88), connection_profiles.keyboardLayout
     * (88→89), and connection_profiles.localShellMode (89→90) must all land —
     * a renumbered migration that skipped or reordered a step would fail here,
     * not at a user's next app update.
     */
    @Test
    fun `migration 99 to 100 adds nullable glkvmMouseMode to connection_profiles`() {
        val dbName = "migration-test-99.db"
        helper.createDatabase(dbName, 99).close()

        val db = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            HavenDatabase::class.java,
            dbName,
        )
            .addMigrations(
                HavenDatabase.MIGRATION_99_100,
                HavenDatabase.MIGRATION_100_101,
                HavenDatabase.MIGRATION_101_102,
            )
            .build()

        db.openHelper.writableDatabase
        try {
            runBlocking {
                val dao = db.connectionDao()
                val profile = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "glkvm-rel",
                    label = "KVM",
                    host = "kvm.lan",
                    port = 443,
                    username = "admin",
                    connectionType = "GLKVM",
                    glkvmMouseMode = "RELATIVE",
                )
                dao.upsert(profile)
                assertEquals(
                    sh.haven.core.data.db.entities.ConnectionProfile.GlkvmMouseMode.RELATIVE,
                    dao.getById("glkvm-rel")?.resolvedGlkvmMouseMode,
                )
                // Rows saved before the column existed (null) mean Auto.
                dao.upsert(profile.copy(id = "glkvm-legacy", glkvmMouseMode = null))
                assertEquals(
                    sh.haven.core.data.db.entities.ConnectionProfile.GlkvmMouseMode.AUTO,
                    dao.getById("glkvm-legacy")?.resolvedGlkvmMouseMode,
                )
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration 100 to 101 adds nullable openaiSystemPrompt and chat_messages reasoning`() {
        val dbName = "migration-test-100.db"
        helper.createDatabase(dbName, 100).close()

        val db = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            HavenDatabase::class.java,
            dbName,
        )
            .addMigrations(
                HavenDatabase.MIGRATION_100_101,
                HavenDatabase.MIGRATION_101_102,
            )
            .build()

        db.openHelper.writableDatabase
        try {
            runBlocking {
                val dao = db.connectionDao()
                val profile = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "openai-sys",
                    label = "Local Muse",
                    host = "127.0.0.1",
                    port = 8092,
                    username = "",
                    connectionType = "OPENAI",
                    openaiSystemPrompt = "Answer concisely in plain text.",
                )
                dao.upsert(profile)
                assertEquals("Answer concisely in plain text.", dao.getById("openai-sys")?.openaiSystemPrompt)

                val convDao = db.chatConversationDao()
                val msgDao = db.chatMessageDao()
                convDao.upsert(
                    sh.haven.core.data.db.entities.ChatConversation(
                        id = "conv-101",
                        profileId = "openai-sys",
                        title = "ENC:title",
                    ),
                )
                msgDao.upsert(
                    sh.haven.core.data.db.entities.ChatMessage(
                        id = "msg-101",
                        conversationId = "conv-101",
                        role = "assistant",
                        content = "ENC:answer",
                        model = "muse-glimmer-1.5-30b",
                        reasoning = "ENC:thought",
                    ),
                )
                assertEquals("ENC:thought", msgDao.getMessages("conv-101").single().reasoning)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration 101 to 102 adds chat_memories table and profile memory policy columns`() {
        val dbName = "migration-test-101.db"
        helper.createDatabase(dbName, 101).close()

        val db = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            HavenDatabase::class.java,
            dbName,
        )
            .addMigrations(HavenDatabase.MIGRATION_101_102)
            .build()

        db.openHelper.writableDatabase
        try {
            runBlocking {
                val dao = db.connectionDao()
                val profile = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "muse-local",
                    label = "Muse Glimmer",
                    host = "127.0.0.1",
                    port = 8092,
                    username = "",
                    connectionType = "OPENAI",
                    openaiMemoryMode = "AUTO_NOTICE",
                    openaiMemoryBiometricLock = true,
                )
                dao.upsert(profile)
                val loaded = dao.getById("muse-local")
                assertEquals("AUTO_NOTICE", loaded?.openaiMemoryMode)
                assertEquals(true, loaded?.openaiMemoryBiometricLock)

                val memDao = db.chatMemoryDao()
                memDao.upsert(
                    sh.haven.core.data.db.entities.ChatMemory(
                        id = "mem-102",
                        profileId = "muse-local",
                        memoryKey = "morning_routine",
                        shelf = "personal",
                        title = "ENC:title",
                        hook = "ENC:hook",
                        body = "ENC:body",
                        pinned = true,
                    ),
                )
                val stored = memDao.getByKey("muse-local", "morning_routine")
                assertEquals("mem-102", stored?.id)
                assertEquals(true, stored?.pinned)
                assertEquals("ENC:body", stored?.body)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration chain 85 to 89 runs every step in order`() {
        val dbName = "migration-chain-85.db"
        helper.createDatabase(dbName, 85).apply {
            execSQL(
                """
                INSERT INTO ssh_keys (
                    id, label, keyType, privateKeyBytes,
                    publicKeyOpenSsh, fingerprintSha256, createdAt,
                    isEncrypted, biometricProtected, enabledForAuth
                ) VALUES (
                    'chain-1', 'work laptop', 'ssh-ed25519', x'010203',
                    'ssh-ed25519 AAAA', 'SHA256:chain', 42,
                    0, 0, 1
                )
                """.trimIndent()
            )
            close()
        }

        val db = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            HavenDatabase::class.java,
            dbName,
        )
            .addMigrations(
                HavenDatabase.MIGRATION_85_86,
                HavenDatabase.MIGRATION_86_87,
                HavenDatabase.MIGRATION_87_88,
                HavenDatabase.MIGRATION_88_89,
                HavenDatabase.MIGRATION_89_90,
                HavenDatabase.MIGRATION_90_91,
                HavenDatabase.MIGRATION_91_92,
                HavenDatabase.MIGRATION_92_93,
                HavenDatabase.MIGRATION_93_94,
                HavenDatabase.MIGRATION_94_95,
                HavenDatabase.MIGRATION_95_96,
                HavenDatabase.MIGRATION_96_97,
                HavenDatabase.MIGRATION_97_98,
                HavenDatabase.MIGRATION_98_99,
                HavenDatabase.MIGRATION_99_100,
                HavenDatabase.MIGRATION_100_101,
                HavenDatabase.MIGRATION_101_102,
            )
            .build()

        db.openHelper.writableDatabase // force open + full chain
        try {
            runBlocking {
                // 87→88 landed: the seeded software row is NULL-aliased.
                assertNull(db.sshKeyDao().getById("chain-1")?.hardwareAlias)
            }
            // 86→87, 88→89, 89→90, and 90→91 landed.
            val profileColumns = db.openHelper.readableDatabase
                .query("PRAGMA table_info(connection_profiles)").use { c ->
                    val idx = c.getColumnIndex("name")
                    generateSequence { if (c.moveToNext()) c.getString(idx) else null }
                        .toSet()
                }
            assertTrue(
                profileColumns.containsAll(
                    setOf(
                        "glkvmPort", "glkvmPassword", "glkvmTargetLayout",
                        "glkvmSshForward", "glkvmSshProfileId", "keyboardLayout",
                        "localShellMode", "localShellRoot", "localWorkingDir",
                        "localColorPrompt", "localCustomPs1", "localShellCommand",
                        "rdpClipboard", "rdpAudioMode", "rdpSharedFolderUri",
                        "rdpLocation", "rdpCamera", "rdpMicrophone",
                        "rdpUseKerberos", "rdpKdcUrl",
                    ),
                ),
            )
            assertTrue(db.openHelper.readableDatabase.isDatabaseIntegrityOk)
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration 90 to 92 adds rdpClipboard rdpAudioMode and rdpSharedFolderUri with safe defaults`() {
        val dbName = "migration-test-90.db"
        helper.createDatabase(dbName, 90).close()

        val db = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            HavenDatabase::class.java,
            dbName,
        )
            .addMigrations(
                HavenDatabase.MIGRATION_90_91,
                HavenDatabase.MIGRATION_91_92,
                HavenDatabase.MIGRATION_92_93,
                HavenDatabase.MIGRATION_93_94,
                HavenDatabase.MIGRATION_94_95,
                HavenDatabase.MIGRATION_95_96,
                HavenDatabase.MIGRATION_96_97,
                HavenDatabase.MIGRATION_97_98,
                HavenDatabase.MIGRATION_98_99,
                HavenDatabase.MIGRATION_99_100,
                HavenDatabase.MIGRATION_100_101,
                HavenDatabase.MIGRATION_101_102,
            )
            .build()

        db.openHelper.writableDatabase
        try {
            runBlocking {
                val dao = db.connectionDao()
                val customRdp = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "rdp-custom-1",
                    label = "Win11 Workstation",
                    host = "192.168.1.50",
                    port = 3389,
                    username = "alice",
                    connectionType = "RDP",
                    rdpClipboard = true,
                    rdpAudioMode = "PLAY_ON_SERVER",
                    rdpSharedFolderUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload",
                    rdpLocation = true,
                    rdpCamera = true,
                    rdpMicrophone = true,
                )
                dao.upsert(customRdp)
                val loaded = dao.getById("rdp-custom-1")
                assertEquals(true, loaded?.rdpClipboard)
                assertEquals(
                    sh.haven.core.data.db.entities.ConnectionProfile.RdpAudioMode.PLAY_ON_SERVER,
                    loaded?.resolvedRdpAudioMode,
                )
                assertEquals(
                    "content://com.android.externalstorage.documents/tree/primary%3ADownload",
                    loaded?.rdpSharedFolderUri,
                )
                assertEquals(true, loaded?.rdpLocation)
                assertEquals(true, loaded?.rdpCamera)
                assertEquals(true, loaded?.rdpMicrophone)

                val defaultRdp = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "rdp-default-1",
                    label = "Default RDP",
                    host = "192.168.1.51",
                    port = 3389,
                    username = "bob",
                    connectionType = "RDP",
                )
                dao.upsert(defaultRdp)
                val loadedDefault = dao.getById("rdp-default-1")
                assertEquals(false, loadedDefault?.rdpClipboard)
                assertEquals(
                    sh.haven.core.data.db.entities.ConnectionProfile.RdpAudioMode.PLAY_ON_DEVICE,
                    loadedDefault?.resolvedRdpAudioMode,
                )
                assertEquals(null, loadedDefault?.rdpSharedFolderUri)
                assertEquals(false, loadedDefault?.rdpLocation)
                assertEquals(false, loadedDefault?.rdpCamera)
                assertEquals(false, loadedDefault?.rdpMicrophone)
                assertEquals(false, loadedDefault?.rdpUseKerberos)
                assertNull(loadedDefault?.rdpKdcUrl)
                assertEquals(false, loadedDefault?.localShellRoot)
                assertNull(loadedDefault?.localWorkingDir)
                assertEquals(false, loadedDefault?.localColorPrompt)
                assertNull(loadedDefault?.localCustomPs1)
                assertNull(loadedDefault?.localShellCommand)

                val rootLocal = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "local-root-894",
                    label = "Root Android Shell",
                    host = "localhost",
                    port = 0,
                    username = "",
                    connectionType = "LOCAL",
                    useAndroidShell = true,
                    localShellMode = "ANDROID_SHELL",
                    localShellRoot = true,
                    localWorkingDir = "/",
                    localColorPrompt = true,
                    localCustomPs1 = "[haven] # ",
                    localShellCommand = "/data/adb/ksu/bin/zsh",
                )
                dao.upsert(rootLocal)
                val loadedRootLocal = dao.getById("local-root-894")
                assertEquals(true, loadedRootLocal?.localShellRoot)
                assertEquals("/", loadedRootLocal?.localWorkingDir)
                assertEquals(true, loadedRootLocal?.localColorPrompt)
                assertEquals("[haven] # ", loadedRootLocal?.localCustomPs1)
                assertEquals("/data/adb/ksu/bin/zsh", loadedRootLocal?.localShellCommand)

                val krbRdp = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "rdp-krb-920",
                    label = "Corp Kerberos RDP",
                    host = "win11.corp.example",
                    port = 3389,
                    username = "alice@corp.example",
                    connectionType = "RDP",
                    rdpUseNla = true,
                    rdpUseKerberos = true,
                    rdpKdcUrl = "tcp://dc01.corp.example:88",
                )
                dao.upsert(krbRdp)
                val loadedKrb = dao.getById("rdp-krb-920")
                assertEquals(true, loadedKrb?.rdpUseKerberos)
                assertEquals("tcp://dc01.corp.example:88", loadedKrb?.rdpKdcUrl)
                assertEquals("AUTO", loadedKrb?.spiceCompression)

                val lz4Spice = sh.haven.core.data.db.entities.ConnectionProfile(
                    id = "spice-lz4-607",
                    label = "Virtio-3D Guest",
                    host = "192.168.122.70",
                    port = 5900,
                    username = "",
                    connectionType = "SPICE",
                    spicePort = 5900,
                    spiceCompression = "LZ4",
                )
                dao.upsert(lz4Spice)
                assertEquals("LZ4", dao.getById("spice-lz4-607")?.spiceCompression)
            }
        } finally {
            db.close()
        }
    }

    private fun hardwareKey(id: String, alias: String) = sh.haven.core.data.db.entities.SshKey(
        id = id,
        label = id,
        keyType = "ecdsa-sha2-nistp256",
        // Storage convention: no local private material for hardware keys.
        privateKeyBytes = ByteArray(0),
        publicKeyOpenSsh = "ecdsa-sha2-nistp256 AAAA",
        fingerprintSha256 = "SHA256:$id",
        hardwareAlias = alias,
    )
}
