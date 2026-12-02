package de.luwify.stundenplanmd

import android.content.Context
import de.luwify.stundenplanmd.data.PlanRepository
import de.luwify.stundenplanmd.data.settings.ThemeSettings
import de.luwify.stundenplanmd.data.settings.themeSettings
import de.luwify.stundenplanmd.data.sync.AutoSync
import de.luwify.stundenplanmd.data.sync.MailboxHttp
import de.luwify.stundenplanmd.data.sync.SyncStore
import de.luwify.stundenplanmd.data.sync.buildMailboxServer
import de.luwify.stundenplanmd.data.update.CompanionLauncher
import de.luwify.stundenplanmd.data.update.Updates
import de.luwify.stundenplanmd.data.update.buildUpdateSource
import de.luwify.stundenplanmd.data.update.updateSettings
import java.io.File

/** Manual DI: one instance per process, owned by [StundenplanApp]. */
class AppContainer(context: Context) {
    private val app = context.applicationContext

    val plans: PlanRepository by lazy { PlanRepository(File(app.filesDir, "plans")) }

    val theme: ThemeSettings by lazy { themeSettings(app) }

    /** Mensa MD for the settings banner: installed or not, opening it, its release page. */
    val companion: CompanionLauncher by lazy { CompanionLauncher(app) }

    val updates: Updates by lazy { Updates(app, updateSettings(app), buildUpdateSource(app)) }

    /** Automatic plan updates through the encrypted mailbox (off unless switched on; then the only other server). */
    val sync: AutoSync by lazy {
        AutoSync(plans, SyncStore(File(app.filesDir, "sync.json")), MailboxHttp(buildMailboxServer(app), updates.installed.name))
    }
}
