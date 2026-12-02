package de.luwify.stundenplanmd.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import de.luwify.stundenplanmd.R
import de.luwify.stundenplanmd.core.sync.AutoUpdate
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * Asks before a friend's plan is added, or replaces the one I have of them (my name and colors for them stay). A share
 * with automatic updates while receiving is off offers to turn receiving on (unticked: it is off by default).
 */
@Composable
fun FriendConfirmDialog(pending: PendingFriend, onConfirm: (receive: Boolean) -> Unit, onCancel: () -> Unit) {
    var receive by rememberSaveable { mutableStateOf(false) }
    val fmt = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(appLocale())
    fun date(d: LocalDate?) = d?.format(fmt) ?: "–"
    val plan = pending.plan
    val name = pending.existing?.displayName ?: plan.name
    val body = buildString {
        append(stringResource(R.string.friend_confirm_stand, date(plan.planDate)))
        append(" · ")
        append(pluralStringResource(R.plurals.backup_events, plan.events.size, plan.events.size))
        append("\n")
        append(stringResource(R.string.friend_shared_on, date(plan.exportedOn)))
        if (pending.existing != null) {
            append("\n\n")
            append(stringResource(R.string.friend_confirm_replace, name, date(pending.existingPlan?.planDate)))
        }
        if (!plan.complete) {
            append("\n\n")
            append(stringResource(R.string.friend_confirm_qr_notes))
        }
        when (pending.effect) {
            AutoUpdate.ImportEffect.ENDS -> {
                append("\n\n")
                append(stringResource(R.string.friend_confirm_updates_end, name))
            }
            AutoUpdate.ImportEffect.NEW_SOURCE -> {
                append("\n\n")
                append(stringResource(R.string.friend_confirm_updates_source, name))
            }
            AutoUpdate.ImportEffect.NONE, AutoUpdate.ImportEffect.SUBSCRIBES -> Unit
        }
        if (pending.updating) {
            append("\n\n")
            append(stringResource(R.string.friend_confirm_updating))
        }
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(if (pending.existing != null) R.string.friend_confirm_update_title else R.string.friend_confirm_add_title, name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(body)
                if (pending.offerReceive) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(receive, role = Role.Checkbox, onValueChange = { receive = it }),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Checkbox(checked = receive, onCheckedChange = null, modifier = Modifier.padding(end = 12.dp, top = 2.dp))
                        Column {
                            Text(stringResource(R.string.friend_confirm_receive), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                stringResource(R.string.friend_confirm_receive_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(pending.offerReceive && receive) }) { Text(stringResource(if (pending.existing != null) R.string.friend_update else R.string.friend_add)) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
    )
}
