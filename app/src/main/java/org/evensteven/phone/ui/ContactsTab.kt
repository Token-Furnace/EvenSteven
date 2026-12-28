package org.evensteven.phone.ui

import org.evensteven.phone.data.RoleConsentStore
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.ui.contacts.GroupedContact
import org.evensteven.phone.ui.contacts.NewContactButton
import org.evensteven.phone.ui.contacts.PhoneTypeLabels

@Composable
internal fun ContactsTab(
    rows: List<GroupedContact>,
    listState: LazyListState,
    hasPermission: Boolean,
    modifier: Modifier = Modifier,
    onRequestPermission: () -> Unit,
    onOpenContactCard: (GroupedContact) -> Unit,
    onQuickCall: (DeviceContact) -> Unit
) {
    if (!hasPermission) {
        Box(
            Modifier.fillMaxSize().then(modifier),
            contentAlignment = Alignment.Center
        ) {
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
                Button(onClick = onRequestPermission, modifier = Modifier.testTag("contacts_permission_allow")) {
                    Text(stringResource(R.string.role_consent_agree))
                }
            }
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize().then(modifier)) {
        NewContactButton(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        )
        if (rows.isEmpty()) {
            Box(
                Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.contacts_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(bottom = 88.dp),
                modifier = Modifier.fillMaxWidth().weight(1f)
            ) {
                items(
                    items = rows,
                    key = { it.id },
                    contentType = { "contact" }
                ) { row ->
                    ContactRowItem(
                        row = row,
                        onOpenContactCard = onOpenContactCard,
                        onQuickCall = onQuickCall
                    )
                }
            }
        }
    }
}

@Composable
private fun ContactRowItem(
    row: GroupedContact,
    onOpenContactCard: (GroupedContact) -> Unit,
    onQuickCall: (DeviceContact) -> Unit
) {
    var showNumberPicker by remember { mutableStateOf(false) }
    val initialChar = row.name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
    val subtitle = numberLabel(row.defaultNumber ?: row.numbers.firstOrNull())
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpenContactCard(row) }
            .testTag("contact_row_item")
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
                text = initialChar,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = row.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(
            onClick = {
                when (row.numbers.size) {
                    1 -> onQuickCall(row.numbers.first())
                    else -> showNumberPicker = true
                }
            },
            modifier = Modifier.testTag("contact_row_call_action")
        ) {
            Icon(
                Icons.Rounded.Call,
                contentDescription = stringResource(R.string.call),
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
    if (showNumberPicker) {
        AlertDialog(
            onDismissRequest = { showNumberPicker = false },
            title = { Text(stringResource(R.string.contacts_choose_number)) },
            text = {
                Column {
                    row.numbers.forEachIndexed { index, number ->
                        TextButton(
                            onClick = {
                                showNumberPicker = false
                                onQuickCall(number)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("contacts_choose_number_row_$index")
                        ) {
                            Text(
                                text = numberLabel(number),
                                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showNumberPicker = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

/** Row subtitle / picker label for one number: "Type · number", bare number when no type label. */
private fun numberLabel(number: DeviceContact?): String {
    val entry = number ?: return ""
    val type = entry.numberTypeLabel
    return if (type != null) "$type · ${entry.number}" else entry.number
}

internal data class LoadedContacts(
    val entries: List<DeviceContact>,
    val emailsByContactId: Map<Long, List<String>>
)

internal fun loadDeviceContacts(context: Context): LoadedContacts {
    if (!RoleConsentStore.canReadContacts(context)) return LoadedContacts(emptyList(), emptyMap())
    val result = LinkedHashMap<String, DeviceContact>()
    runCatching {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.PHOTO_URI,
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone._ID,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.LABEL,
                ContactsContract.CommonDataKinds.Phone.IS_PRIMARY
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
                            contactId = contactId,
                            numberTypeLabel = PhoneTypeLabels.labelFor(
                                cursor.getInt(5),
                                cursor.getString(6)
                            ),
                            isDefaultNumber = cursor.getInt(7) == 1
                        )
                    )
                }
            }
        }
    }.onFailure { return LoadedContacts(emptyList(), emptyMap()) }

    val emailsByContactId = LinkedHashMap<Long, MutableList<String>>()
    runCatching {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                ContactsContract.CommonDataKinds.Email.ADDRESS
            ),
            null,
            null,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.isNull(0)) continue
                val contactId = cursor.getLong(0)
                val address = cursor.getString(1)?.trim().orEmpty()
                if (address.isNotBlank()) {
                    val list = emailsByContactId.getOrPut(contactId) { ArrayList() }
                    if (list.none { it.equals(address, ignoreCase = true) }) list.add(address)
                }
            }
        }
    }
    return LoadedContacts(result.values.toList(), emailsByContactId)
}