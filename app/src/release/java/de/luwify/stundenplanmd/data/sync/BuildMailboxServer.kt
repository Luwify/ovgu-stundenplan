package de.luwify.stundenplanmd.data.sync

import android.content.Context
import de.luwify.stundenplanmd.BuildConfig
import de.luwify.stundenplanmd.core.sync.MailboxServer

/** The mailbox server of this build (`mailboxUrl` in app/build.gradle.kts); release builds have no override. */
@Suppress("UNUSED_PARAMETER")
fun buildMailboxServer(context: Context): MailboxServer =
    MailboxServer.of(BuildConfig.MAILBOX_URL) ?: error("mailboxUrl is not a bare https origin: ${BuildConfig.MAILBOX_URL}")
