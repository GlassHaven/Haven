package sh.haven.core.mail

import dagger.Binds
import dagger.MapKey
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap

/** Dagger map key for the per-[MailEngine] [MailClient] registry. */
@MapKey
annotation class MailEngineKey(val value: MailEngine)

/**
 * Binds the mail engines into a `Map<MailEngine, MailClient>` that
 * [MailSessionManager] routes by the session's engine.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class MailModule {
    @Binds
    @IntoMap
    @MailEngineKey(MailEngine.IMAP)
    abstract fun bindImapClient(impl: ImapMailClient): MailClient
}
