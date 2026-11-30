package sh.haven.feature.keys

import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import sh.haven.core.data.agent.AgentUiCommandBus
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.db.entities.SshIdentity
import sh.haven.core.data.db.entities.SshKey
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.AgeIdentityRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.data.repository.SshIdentityRepository
import sh.haven.core.data.repository.SshKeyRepository
import sh.haven.core.data.repository.StepCaConfigRepository
import sh.haven.core.data.repository.TotpSecretRepository
import sh.haven.core.fido.FidoAuthenticator
import sh.haven.core.scan.BarcodeDecoder
import sh.haven.core.security.BiometricAuthenticator
import sh.haven.core.security.Keystore
import sh.haven.core.stepca.StepCaSignFlow

@OptIn(ExperimentalCoroutinesApi::class)
class KeysViewModelRotationTest {

    private val repository: SshKeyRepository = mockk(relaxed = true)
    private val connectionRepository: ConnectionRepository = mockk(relaxed = true)
    private val sshIdentityRepository: SshIdentityRepository = mockk(relaxed = true)
    private lateinit var viewModel: KeysViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val preferences: UserPreferencesRepository = mockk(relaxed = true) {
            every { sshKeyOrder } returns flowOf(emptyList())
            every { keysSortMode } returns flowOf(null)
            every { keysCollapsedSections } returns flowOf(null)
        }
        viewModel = KeysViewModel(
            repository = repository,
            connectionRepository = connectionRepository,
            keystore = mockk<Keystore>(relaxed = true),
            stepCaConfigRepository = mockk<StepCaConfigRepository>(relaxed = true),
            stepCaSignFlow = mockk<StepCaSignFlow>(relaxed = true),
            fidoAuthenticator = mockk<FidoAuthenticator>(relaxed = true),
            appContext = mockk<Context>(relaxed = true),
            totpSecretRepository = mockk<TotpSecretRepository>(relaxed = true),
            ageIdentityRepository = mockk<AgeIdentityRepository>(relaxed = true),
            sshIdentityRepository = sshIdentityRepository,
            barcodeDecoder = mockk<BarcodeDecoder>(relaxed = true),
            preferencesRepository = preferences,
            biometricAuthenticator = mockk<BiometricAuthenticator>(relaxed = true),
            agentUiCommandBus = AgentUiCommandBus(),
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun awaitGenerationDone() {
        val deadline = System.currentTimeMillis() + 5_000
        while (viewModel.generating.value) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("rotation coroutine did not finish within 5s")
            }
            Thread.sleep(10)
        }
    }

    @Test
    fun `prepareRsaRotation finds referencing profiles and identities`() {
        val oldKey = SshKey(
            id = "rsa-1",
            label = "Legacy Work",
            keyType = "ssh-rsa",
            privateKeyBytes = ByteArray(1),
            publicKeyOpenSsh = "ssh-rsa AAAAB3NzaC1yc2E=",
            fingerprintSha256 = "SHA256:old",
        )
        val legacyProfile = ConnectionProfile(
            id = "p-1",
            label = "Bastion",
            host = "10.0.0.1",
            username = "ops",
            authType = ConnectionProfile.AuthType.KEY,
            keyId = "rsa-1",
        )
        val chainProfile = ConnectionProfile(
            id = "p-2",
            label = "Prod DB",
            host = "10.0.0.2",
            username = "ops",
            authMethods = "KEY:rsa-1\nPASSWORD",
        )
        val unrelatedProfile = ConnectionProfile(
            id = "p-3",
            label = "Other",
            host = "10.0.0.3",
            username = "ops",
            keyId = "ed-9",
        )
        val ident = SshIdentity(
            id = "id-1",
            name = "Ops Identity",
            username = "ops",
            keyId = "rsa-1",
        )
        coEvery { connectionRepository.getAll() } returns listOf(legacyProfile, chainProfile, unrelatedProfile)
        every { sshIdentityRepository.observeAll() } returns flowOf(listOf(ident))

        viewModel.prepareRsaRotation(oldKey)

        val preview = viewModel.rsaRotationPreview.value
        assertNotNull(preview)
        assertEquals("Legacy Work (Ed25519)", preview!!.suggestedLabel)
        assertEquals(listOf("Bastion", "Prod DB"), preview.referencingProfileLabels)
        assertEquals(listOf("Ops Identity"), preview.referencingIdentityNames)
    }

    @Test
    fun `executeRsaRotation generates Ed25519, repoints profiles and identities, and preserves old key`() {
        val oldKey = SshKey(
            id = "rsa-1",
            label = "Legacy Work",
            keyType = "ssh-rsa",
            privateKeyBytes = ByteArray(1),
            publicKeyOpenSsh = "ssh-rsa AAAAB3NzaC1yc2E=",
            fingerprintSha256 = "SHA256:old",
            enabledForAuth = true,
        )
        val legacyProfile = ConnectionProfile(
            id = "p-1",
            label = "Bastion",
            host = "10.0.0.1",
            username = "ops",
            authType = ConnectionProfile.AuthType.KEY,
            keyId = "rsa-1",
        )
        val chainProfile = ConnectionProfile(
            id = "p-2",
            label = "Prod DB",
            host = "10.0.0.2",
            username = "ops",
            authMethods = "KEY:rsa-1\nPASSWORD",
        )
        val ident = SshIdentity(
            id = "id-1",
            name = "Ops Identity",
            username = "ops",
            keyId = "rsa-1",
        )
        coEvery { connectionRepository.getAll() } returns listOf(legacyProfile, chainProfile)
        every { sshIdentityRepository.observeAll() } returns flowOf(listOf(ident))

        val savedKeySlot = slot<SshKey>()
        coEvery { repository.save(capture(savedKeySlot)) } returns Unit
        val savedProfiles = mutableListOf<ConnectionProfile>()
        coEvery { connectionRepository.save(capture(savedProfiles)) } returns Unit

        viewModel.executeRsaRotation(
            oldKey = oldKey,
            newLabel = "Work Ed25519",
            updateProfiles = true,
            disableOldKeyForAuth = true,
        )
        awaitGenerationDone()

        assertNull(viewModel.error.value)
        val result = viewModel.rsaRotationResult.value
        assertNotNull(result)
        assertEquals("Work Ed25519", result!!.newKey.label)
        assertEquals("ssh-ed25519", result.newKey.keyType)
        assertTrue(result.newKey.publicKeyOpenSsh.startsWith("ssh-ed25519 "))
        assertEquals(2, result.updatedProfiles)
        assertEquals(1, result.updatedIdentities)
        assertTrue(result.oldKeyDisabled)

        // Old key must NOT be deleted (safe non-destructive migration), only disabled for auto-auth.
        coVerify(exactly = 0) { repository.delete(oldKey.id) }
        coVerify(exactly = 1) { repository.setEnabledForAuth(oldKey.id, false) }

        // Both profiles updated to point to the newly generated Ed25519 key id.
        val newId = savedKeySlot.captured.id
        assertEquals(2, savedProfiles.size)
        assertEquals(newId, savedProfiles.first { it.id == "p-1" }.keyId)
        assertEquals("KEY:$newId\nPASSWORD", savedProfiles.first { it.id == "p-2" }.authMethods)

        // Identity updated with newPassword = null (preserves stored password).
        coVerify(exactly = 1) {
            sshIdentityRepository.upsertFromEditor(
                id = "id-1",
                name = "Ops Identity",
                username = "ops",
                newPassword = null,
                keyId = newId,
            )
        }
        assertFalse(viewModel.generating.value)
    }
}
