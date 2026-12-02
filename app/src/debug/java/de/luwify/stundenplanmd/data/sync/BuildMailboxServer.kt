package de.luwify.stundenplanmd.data.sync

import android.content.Context
import de.luwify.stundenplanmd.BuildConfig
import de.luwify.stundenplanmd.core.sync.MailboxServer
import java.io.File

/**
 * DEBUG BUILDS ONLY (src/debug; release builds use src/release, which has no override): the mailbox server can be
 * replaced for tests on the .preview copy, by a file in the app's private storage:
 *
 *   adb shell run-as de.luwify.stundenplanmd.preview sh -c 'echo http://127.0.0.1:8787 > files/debug_mailbox_url'
 *
 * (plain http only to 127.0.0.1/localhost, `adb reverse tcp:8787 tcp:8787`). Delete the file to go back to the build's
 * server. Read once per process.
 */
fun buildMailboxServer(context: Context): MailboxServer =
    File(context.filesDir, "debug_mailbox_url").takeIf { it.isFile }?.readText()?.let(MailboxServer::of)
        ?: MailboxServer.of(BuildConfig.MAILBOX_URL) ?: error("mailboxUrl is not a bare https origin: ${BuildConfig.MAILBOX_URL}")
