package org.evensteven.phone.ui

import android.content.Context
import android.provider.ContactsContract
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.DeviceContact

@Composable
internal fun ContactsTab(
    contacts: List<DeviceContact>,
    listState: LazyListState,
    hasPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpenContactCard: (DeviceContact) -> Unit,
    onQuickCall: (DeviceContact) -> Unit
) {
    if (!hasPermission) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(32.dp)
            ) {
                Text(
                    text = stringResource(R.string.contacts_permission_msg),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(14.dp))
                Button(onClick = onRequestPermission) {
                    Text(stringResource(R.string.allow))
                }
            }
        }
        return
    }

    if (contacts.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(R.string.contacts_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    } else {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(bottom = 88.dp)
        ) {
            items(
                items = contacts,
                key = { it.id },
                contentType = { "contact" }
            ) { contact ->
                ContactRowItem(
                    contact = contact,
                    onOpenContactCard = onOpenContactCard,
                    onQuickCall = onQuickCall
                )
            }
        }
    }
}

@Composable
private fun ContactRowItem(
    contact: DeviceContact,
    onOpenContactCard: (DeviceContact) -> Unit,
    onQuickCall: (DeviceContact) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpenContactCard(contact) }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.secondaryContainer)
        ) {
            Text(
                text = contact.initialChar,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = contact.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = contact.number,
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = { onQuickCall(contact) }) {
            Icon(
                Icons.Rounded.Call,
                contentDescription = stringResource(R.string.call),
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}

internal fun loadDeviceContacts(context: Context): List<DeviceContact> {
    val result = LinkedHashMap<String, DeviceContact>()
    runCatching {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.PHOTO_URI,
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone._ID
            ),
            null,
            null,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE LOCALIZED ASC"
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0)?.trim().orEmpty()
                val rawNum = cursor.getString(1)?.trim().orEmpty()
                val photo = cursor.getString(2)
                val contactId = cursor.getLong(3)
                if (name.isNotBlank() && rawNum.isNotBlank()) {
                    val normalizedKey = "$contactId:${cursor.getLong(4)}"
                    result.putIfAbsent(
                        normalizedKey,
                        DeviceContact(
                            id = normalizedKey,
                            name = name,
                            number = rawNum,
                            photoUri = photo,
                            contactId = contactId
                        )
                    )
                }
            }
        }
    }.onFailure { return emptyList() }
    return result.values.toList()
}
