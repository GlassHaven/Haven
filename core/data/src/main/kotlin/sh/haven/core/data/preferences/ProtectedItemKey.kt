package sh.haven.core.data.preferences

import sh.haven.core.data.keystore.BiometricGate

/**
 * Namespaced DataStore item keys for Pin-to-top (`pinned_item_keys`) and
 * biometric/device-credential Delete-Lock (`locked_item_keys`) across
 * Connections, PRoot distros, and QEMU System VM images (#940).
 */
object ProtectedItemKey {
    fun connection(profileId: String): String = "conn:$profileId"
    fun distro(distroId: String): String = "distro:$distroId"
    fun systemVm(imageId: String): String = "vm:$imageId"

    /**
     * Stable partition placing items whose [keyOf] is in [pinnedKeys] ahead of
     * unpinned items while preserving each partition's existing relative order.
     */
    fun <T> sortPinnedFirst(
        items: List<T>,
        pinnedKeys: Set<String>,
        keyOf: (T) -> String,
    ): List<T> {
        if (items.size <= 1 || pinnedKeys.isEmpty()) return items
        val (pinned, unpinned) = items.partition { keyOf(it) in pinnedKeys }
        return if (pinned.isEmpty() || unpinned.isEmpty()) items else pinned + unpinned
    }

    /**
     * Fail-closed authorization helper (#252, #940):
     * - Unprotected items (`currentlyLocked == false`) pass without prompting.
     * - Unlocking or deleting a locked item (`currentlyLocked == true`) demands
     *   a fresh [BiometricGate] prompt (`requireFreshAuth = true`) and returns
     *   `false` on `DENY` or `UNAVAILABLE`.
     */
    suspend fun authorizeProtectedMutation(
        currentlyLocked: Boolean,
        biometricGate: BiometricGate,
        promptTitle: String,
        promptSubtitle: String,
    ): Boolean {
        if (!currentlyLocked) return true
        return biometricGate.request(
            label = promptTitle,
            detail = promptSubtitle,
            requireFreshAuth = true,
        ) == BiometricGate.Decision.ALLOW
    }
}
