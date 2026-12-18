package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.feature.FeatureAction
import org.evensteven.feature.FeatureReadModel
import org.evensteven.feature.OptionalFeature
import org.evensteven.phone.R

/**
 * Settings rows for optional features (issue #13 activation wiring).
 *
 * Pure projection of the committed [FeatureReadModel]: one row per feature
 * with its committed status, persisted failure (when any), and exactly the
 * actions the state machine currently allows. Retry after failure and
 * removal are the lawful actions the read model derives; nothing here
 * invents operations the manager did not offer. Size/progress have no
 * model source for build-bundled features and are not fabricated.
 */
@Composable
fun FeatureSettingsSection(
    model: FeatureReadModel,
    onAction: (OptionalFeature, FeatureAction) -> Unit,
) {
    Column {
        model.features.forEach { presentation ->
            Text(
                text = stringResource(
                    when (presentation.feature) {
                        OptionalFeature.AMR_CODEC -> R.string.feature_amr_codec
                        OptionalFeature.SMS_ROLE_PROOF -> R.string.feature_sms_role_proof
                        OptionalFeature.TAILSCALE -> R.string.feature_embedded_tailscale
                    }
                ),
                style = MaterialTheme.typography.titleSmall,
            )
            val statusText = buildString {
                append(presentation.status.name)
                presentation.lastFailure?.let { append(" · ").append(it.name) }
            }
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row {
                presentation.actions.forEach { action ->
                    TextButton(onClick = { onAction(presentation.feature, action) }) {
                        Text(stringResource(featureActionLabelRes(action)))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun featureActionLabelRes(action: FeatureAction): Int = when (action) {
    FeatureAction.INSTALL -> R.string.feature_install
    FeatureAction.CANCEL -> R.string.cancel
    FeatureAction.START -> R.string.feature_start
    FeatureAction.STOP -> R.string.feature_stop
    FeatureAction.ENABLE -> R.string.feature_enable
    FeatureAction.DISABLE -> R.string.feature_disable
    FeatureAction.UNINSTALL -> R.string.feature_uninstall
}
