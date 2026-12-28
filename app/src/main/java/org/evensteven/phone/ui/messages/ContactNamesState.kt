package org.evensteven.phone.ui.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.telecom.ContactNames

/**
 * Saved names for [addresses], looked up off the main thread and again when
 * the contacts change (#1489). Empty until then: screens show the number.
 */
@Composable
fun rememberContactNames(addresses: List<String>): Map<String, String> {
    val context = LocalContext.current.applicationContext
    val version by ContactNames.changes.collectAsState()
    val names by produceState(emptyMap<String, String>(), addresses, version) {
        value = withContext(Dispatchers.IO) {
            addresses.distinct().mapNotNull { address ->
                ContactNames.nameFor(context, address)?.let { address to it }
            }.toMap()
        }
    }
    return names
}
