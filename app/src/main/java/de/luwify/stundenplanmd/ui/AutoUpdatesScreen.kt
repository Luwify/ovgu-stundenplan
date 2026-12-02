package de.luwify.stundenplanmd.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.luwify.stundenplanmd.R

/**
 * "Automatische Updates": the two switches (both off by default), what they do, that the plans are end-to-end
 * encrypted, what the server still sees, how to turn it off and delete the mailbox, "Zugang zurücksetzen", and that a
 * backup holds the keys.
 */
@Composable
fun AutoUpdatesScreen(
    ui: AutoUpdatesUi,
    onSend: (Boolean) -> Unit,
    onReceive: (Boolean) -> Unit,
    onReset: () -> Unit,
    onSetName: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var confirmOff by rememberSaveable { mutableStateOf(false) }
    val body = MaterialTheme.typography.bodyMedium
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    @Composable
    fun Para(text: String) = Text(text, Modifier.padding(top = 8.dp), style = body, color = muted)

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) { Icon(BackIcon, contentDescription = stringResource(R.string.back)) }
                Text(stringResource(R.string.auto_title), style = MaterialTheme.typography.titleLarge)
            }
            LazyColumn(
                Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Horizontal)),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = bottom + 24.dp),
            ) {
                item(key = "intro") { Text(stringResource(R.string.auto_intro), style = body) }

                item(key = "send") {
                    Column {
                        SwitchRow(stringResource(R.string.auto_send), stringResource(R.string.auto_send_hint), ui.send) { on ->
                            when {
                                on && !ui.canSend -> onSetName()
                                on -> onSend(true)
                                else -> confirmOff = true
                            }
                        }
                        val status = when {
                            !ui.send && !ui.canSend -> stringResource(R.string.auto_send_needs_name)
                            !ui.send && ui.stopped -> stringResource(R.string.auto_send_stopped)
                            !ui.send -> null
                            ui.uploadFailures > 0 -> stringResource(R.string.auto_send_failing)
                            !ui.claimed -> stringResource(R.string.auto_send_pending)
                            ui.uploadedAt != null -> stringResource(R.string.auto_send_uploaded, agoText(ui.uploadedAt))
                            else -> null
                        }
                        status?.let { Text(it, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = muted) }
                        if (ui.send && ui.claimed) {
                            Text(stringResource(R.string.auto_send_share_hint), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = muted)
                        }
                    }
                }
                item(key = "receive") {
                    Column {
                        SwitchRow(stringResource(R.string.auto_receive), stringResource(R.string.auto_receive_hint), ui.receive, onReceive)
                        Text(
                            if (ui.friendsWithUpdates == 0) stringResource(R.string.auto_receive_none)
                            else pluralStringResource(R.plurals.auto_receive_friends, ui.friendsWithUpdates, ui.friendsWithUpdates),
                            Modifier.padding(top = 4.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = muted,
                        )
                    }
                }

                item(key = "privacy-title") { SectionHeading(stringResource(R.string.auto_privacy_title)) }
                item(key = "privacy") {
                    Column {
                        Text(stringResource(R.string.auto_privacy_e2e), style = body)
                        Para(stringResource(R.string.auto_privacy_server))
                        Para(stringResource(R.string.auto_privacy_keys))
                    }
                }

                item(key = "off-title") { SectionHeading(stringResource(R.string.auto_off_title)) }
                item(key = "off") {
                    Column {
                        Text(stringResource(R.string.auto_off_send), style = body)
                        Para(stringResource(R.string.auto_off_receive))
                        Para(stringResource(R.string.auto_off_friend))
                    }
                }

                item(key = "reset-title") { SectionHeading(stringResource(R.string.auto_reset_title)) }
                item(key = "reset") {
                    Column {
                        Text(stringResource(R.string.auto_reset_hint), style = body)
                        OutlinedButton(onClick = { confirmReset = true }, enabled = ui.send, modifier = Modifier.padding(top = 8.dp)) {
                            Text(stringResource(R.string.auto_reset))
                        }
                    }
                }

                item(key = "backup-title") { SectionHeading(stringResource(R.string.auto_backup_title)) }
                item(key = "backup") {
                    Column {
                        Text(stringResource(R.string.auto_backup_hint), style = body)
                        Para(stringResource(R.string.auto_backup_two_devices))
                    }
                }
            }
        }
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.auto_reset_confirm_title)) },
            text = { Text(stringResource(R.string.auto_reset_confirm)) },
            confirmButton = { TextButton(onClick = { confirmReset = false; onReset() }) { Text(stringResource(R.string.auto_reset)) } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (confirmOff) {
        AlertDialog(
            onDismissRequest = { confirmOff = false },
            title = { Text(stringResource(R.string.auto_off_confirm_title)) },
            text = { Text(stringResource(R.string.auto_off_confirm)) },
            confirmButton = { TextButton(onClick = { confirmOff = false; onSend(false) }) { Text(stringResource(R.string.auto_off_confirm_ok)) } },
            dismissButton = { TextButton(onClick = { confirmOff = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
