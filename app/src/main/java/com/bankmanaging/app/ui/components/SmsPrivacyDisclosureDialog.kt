package com.bankmanaging.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bankmanaging.app.R

/**
 * Prominent, truthful privacy disclosure shown before requesting Android's runtime SMS
 * permissions (`READ_SMS` and `RECEIVE_SMS`). Explains why SMS access is needed, which
 * allowlisted messages are processed, local-only offline execution, and how to deny or revoke.
 */
@Composable
fun SmsPrivacyDisclosureDialog(
    onConfirmProceed: () -> Unit,
    onDecline: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDecline,
        icon = {
            Icon(
                imageVector = Icons.Rounded.PrivacyTip,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(
                text = stringResource(R.string.sms_disclosure_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.sms_disclosure_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                DisclosureItem(text = stringResource(R.string.sms_disclosure_bullet_why))
                DisclosureItem(text = stringResource(R.string.sms_disclosure_bullet_scope))
                DisclosureItem(text = stringResource(R.string.sms_disclosure_bullet_offline))
                DisclosureItem(text = stringResource(R.string.sms_disclosure_bullet_control))
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirmProceed,
                modifier = Modifier.testTag("sms_disclosure_accept_button")
            ) {
                Text(stringResource(R.string.sms_disclosure_accept))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDecline,
                modifier = Modifier.testTag("sms_disclosure_decline_button")
            ) {
                Text(stringResource(R.string.sms_disclosure_decline))
            }
        },
        modifier = Modifier.testTag("sms_privacy_disclosure_dialog")
    )
}

@Composable
private fun DisclosureItem(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
