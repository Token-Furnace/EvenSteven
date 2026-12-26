package org.evensteven.phone.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * #981: asks for permissions, and opens this app's App info page when Android
 * will no longer show its dialog. [onResult] runs after every request.
 */
@Composable
internal fun rememberPermissionOrAppInfo(onResult: () -> Unit): (Array<String>) -> Unit {
    val context = LocalContext.current
    var rationaleBefore by rememberSaveable { mutableStateOf(emptyList<String>()) }
    fun rationales(names: Collection<String>): Set<String> {
        val activity = context as? Activity ?: return emptySet()
        return names.filter { activity.shouldShowRequestPermissionRationale(it) }.toSet()
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        onResult()
        val denied = result.filterValues { !it }.keys
        if (MainPermissionDecisions.shouldOpenAppInfo(denied, rationaleBefore.toSet(), rationales(denied))) {
            // #1249 F2: the App-info leave invalidates the in-call grant seam's
            // previous-grant marker on return (revoke+regrant while away).
            MicGrantLeaveWatch.arm()
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)
                    )
                )
            }
        }
    }
    return { permissions ->
        rationaleBefore = rationales(permissions.asList()).toList()
        launcher.launch(permissions)
    }
}
