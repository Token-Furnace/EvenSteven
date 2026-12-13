package org.evensteven.phone.ui.dialpad

import android.media.AudioManager
import android.media.ToneGenerator
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.focusGroup
import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.routing.SipTarget

private data class DialKey(val digit: String, val letters: String, val tone: Int)

private val DIAL_ROWS = listOf(
    listOf(
        DialKey("1", "", ToneGenerator.TONE_DTMF_1),
        DialKey("2", "ABC", ToneGenerator.TONE_DTMF_2),
        DialKey("3", "DEF", ToneGenerator.TONE_DTMF_3)
    ),
    listOf(
        DialKey("4", "GHI", ToneGenerator.TONE_DTMF_4),
        DialKey("5", "JKL", ToneGenerator.TONE_DTMF_5),
        DialKey("6", "MNO", ToneGenerator.TONE_DTMF_6)
    ),
    listOf(
        DialKey("7", "PQRS", ToneGenerator.TONE_DTMF_7),
        DialKey("8", "TUV", ToneGenerator.TONE_DTMF_8),
        DialKey("9", "WXYZ", ToneGenerator.TONE_DTMF_9)
    ),
    listOf(
        DialKey("*", "", ToneGenerator.TONE_DTMF_S),
        DialKey("0", "+", ToneGenerator.TONE_DTMF_0),
        DialKey("#", "", ToneGenerator.TONE_DTMF_P)
    )
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DialpadSheet(
    initialNumber: String = "",
    lines: AvailableLinesSnapshot,
    selectedLineId: CallLineId?,
    forceEmergencyViaSim: Boolean,
    listTapBehavior: ListTapBehavior = ListTapBehavior.SMART_REMEMBER,
    callButtonMode: DialpadCallButtonMode = DialpadCallButtonMode.SELECTED_LINE,
    skin: DialpadSkin = DialpadSkin.MATERIAL_PILLS,
    emergencyDetector: EmergencyNumberDetector,
    contacts: List<DeviceContact>,
    onSelectLine: (CallLineId) -> Unit,
    onCall: (number: String, lineId: CallLineId?, displayName: String, withVideo: Boolean) -> Unit,
    onAskLine: (
        number: String,
        displayName: String,
        filterKind: LineTransportKind?,
        withVideo: Boolean
    ) -> Unit = { _, _, _, _ -> },
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var number by rememberSaveable(initialNumber) { mutableStateOf(initialNumber) }
    var keyboardMode by rememberSaveable { mutableStateOf(false) }
    var showLineMenu by remember { mutableStateOf(false) }
    var lineMenuSipOnly by remember { mutableStateOf(false) }
    var sessionPickedLine by remember { mutableStateOf(false) }
    val view = LocalView.current
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val numberScrollState = rememberScrollState()

    // Keep soft keyboard strictly hidden in numeric keypad mode; only show it when user toggles ABC keyboard mode
    LaunchedEffect(keyboardMode) {
        if (keyboardMode) {
            focusRequester.requestFocus()
            keyboardController?.show()
        } else {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
    }

    LaunchedEffect(number) {
        if (!keyboardMode) {
            numberScrollState.scrollTo(numberScrollState.maxValue)
        }
    }

    val toneGen = remember {
        runCatching { ToneGenerator(AudioManager.STREAM_DTMF, 65) }.getOrNull()
    }
    DisposableEffect(Unit) {
        onDispose { runCatching { toneGen?.release() } }
    }

    val enabledSips = lines.enabledSips
    val selectedSim = (selectedLineId as? CallLineId.Sim)?.let { lines.findSim(it) }
    val selectedSip = (selectedLineId as? CallLineId.Sip)?.let { id ->
        enabledSips.firstOrNull { it.id == id }
    }
    val hasValidSelectedLine = selectedSim != null || selectedSip != null

    val currentLineLabel = when {
        selectedSim != null -> selectedSim.effectiveLabel
        selectedSip != null -> selectedSip.effectiveLabel
        else -> stringResource(R.string.select_line)
    }

    val emergencyCandidate = CallRouter.extractEmergencyCandidate(number)
    val isEmergencyNumber = emergencyCandidate.isNotEmpty() &&
        emergencyDetector.isEmergencyNumber(emergencyCandidate)
    val showEmergencyOverrideNotice = isEmergencyNumber && forceEmergencyViaSim && selectedSip != null

    val isSipLikeInput = remember(number) { SipTarget.looksLikeSipTarget(number) }
    val sipNeedsLine = callButtonMode == DialpadCallButtonMode.SELECTED_LINE &&
        selectedSim != null && isSipLikeInput
    val previewSip = selectedSip ?: enabledSips.singleOrNull()
    val resolvedPreview = remember(number, previewSip?.accountId, previewSip?.domain) {
        if (previewSip == null || number.isBlank()) null
        else (SipTarget.resolve(number, previewSip.domain) as? SipTarget.Result.Resolved)
            ?.takeIf { it.uri != number.trim() }
    }
    val showResolvedPreview = resolvedPreview != null &&
        !(isEmergencyNumber && forceEmergencyViaSim) &&
        (selectedSip != null || (callButtonMode == DialpadCallButtonMode.SIM_AND_SIP && isSipLikeInput))

    // Fast T9 / digits suggestion using pre-indexed fields (zero allocations per contact).
    // Only numeric queries participate; SIP addresses/names are not T9 input.
    val quickMatches = remember(number, contacts) {
        val digits = DeviceContact.searchDigits(number, dialpadOnly = true)
        if (digits.length < 2) emptyList()
        else buildList(2) {
            for (c in contacts) {
                if (c.digitsOnly.contains(digits) || c.t9Name.contains(digits)) {
                    add(c)
                    if (size == 2) break
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            keyboardController?.hide()
            onDismiss()
        },
        sheetState = sheetState,
        scrimColor = if (skin == DialpadSkin.MINIMAL_FLAT) {
            Color.Black.copy(alpha = 0.20f)
        } else {
            Color.Black.copy(alpha = 0.36f)
        },
        containerColor = when (skin) {
            DialpadSkin.OUTLINE_OLED -> MaterialTheme.colorScheme.background
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Unified SIM + SIP Line Selector Pill (from user's design)
            Box {
                val pillContainerColor = when {
                    !hasValidSelectedLine -> MaterialTheme.colorScheme.errorContainer
                    selectedSim != null -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.secondaryContainer
                }
                val pillContentColor = when {
                    !hasValidSelectedLine -> MaterialTheme.colorScheme.onErrorContainer
                    selectedSim != null -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onSecondaryContainer
                }

                Surface(
                    shape = CircleShape,
                    color = pillContainerColor,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable {
                            lineMenuSipOnly = false
                            showLineMenu = true
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        when {
                            selectedSim != null -> {
                                Icon(
                                    Icons.Rounded.SimCard,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = pillContentColor
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            selectedSip != null -> {
                                val dotColor = when (selectedSip.registrationState) {
                                    RegistrationState.REGISTERED -> Color(0xFF34A853)
                                    RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                                    RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                                    RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                                }
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                        }
                        Text(
                            text = currentLineLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = pillContentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.Rounded.KeyboardArrowDown,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = pillContentColor
                        )
                    }
                }

                DropdownMenu(
                    expanded = showLineMenu,
                    onDismissRequest = {
                        showLineMenu = false
                        lineMenuSipOnly = false
                    }
                ) {
                    if (!lineMenuSipOnly && lines.sims.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.section_sim_cards),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                        )
                        lines.sims.forEach { sim ->
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(
                                        Icons.Rounded.SimCard,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                text = {
                                    Column {
                                        Text(sim.effectiveLabel, fontWeight = FontWeight.Medium)
                                        val sub = listOfNotNull(
                                            sim.systemLabel.takeIf { it != sim.effectiveLabel && it.isNotBlank() },
                                            sim.phoneNumber.takeIf { it.isNotBlank() }
                                        ).joinToString(" • ")
                                        if (sub.isNotBlank()) {
                                            Text(
                                                sub,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    sessionPickedLine = true
                                    onSelectLine(sim.id)
                                    showLineMenu = false
                                    lineMenuSipOnly = false
                                }
                            )
                        }
                    }

                    if (!lineMenuSipOnly && lines.sims.isNotEmpty() && enabledSips.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    }

                    if (enabledSips.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.section_sip_accounts),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                        )
                        enabledSips.forEach { sip ->
                            val dotColor = when (sip.registrationState) {
                                RegistrationState.REGISTERED -> Color(0xFF34A853)
                                RegistrationState.REGISTERING -> Color(0xFFFBBC04)
                                RegistrationState.ERROR -> MaterialTheme.colorScheme.error
                                RegistrationState.UNREGISTERED -> MaterialTheme.colorScheme.outline
                            }
                            DropdownMenuItem(
                                leadingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(dotColor)
                                    )
                                },
                                text = {
                                    Column {
                                        Text(sip.effectiveLabel, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${sip.username}@${sip.domain} • ${stringResource(sip.registrationState.labelRes)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                },
                                onClick = {
                                    sessionPickedLine = true
                                    onSelectLine(sip.id)
                                    showLineMenu = false
                                    lineMenuSipOnly = false
                                }
                            )
                        }
                    }

                    if (enabledSips.isEmpty() && (lineMenuSipOnly || lines.sims.isEmpty())) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (lineMenuSipOnly) R.string.sip_uri_needs_sip_line
                                        else R.string.no_lines_available
                                    )
                                )
                            },
                            onClick = {
                                showLineMenu = false
                                lineMenuSipOnly = false
                            }
                        )
                    }
                }
            }

            if (showEmergencyOverrideNotice) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.emergency_override_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            if (sipNeedsLine) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            lineMenuSipOnly = true
                            showLineMenu = true
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.AlternateEmail,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.sip_uri_needs_sip_line),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }

            // Compact T9 suggestion strip
            if (!keyboardMode && quickMatches.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    quickMatches.forEach { contact ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { number = contact.number }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = contact.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = contact.number,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Number display & 3x4 T9 Keypad forced LTR so phone digits and 1-2-3 never reverse in RTL locales
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Balancing spacer keeps dialed digits centered
                    if (number.isNotEmpty()) {
                        Spacer(Modifier.width(44.dp))
                    }
                    if (keyboardMode) {
                        BasicTextField(
                            value = number,
                            onValueChange = { number = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.displaySmall.copy(
                                fontSize = if (number.length > 12) 22.sp else 28.sp,
                                fontWeight = FontWeight.Normal,
                                textDirection = TextDirection.Ltr,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Email,
                                imeAction = ImeAction.Go,
                                autoCorrectEnabled = false,
                                capitalization = KeyboardCapitalization.None
                            ),
                            keyboardActions = KeyboardActions(
                                onGo = {
                                    val trimmed = number.trim()
                                    if (trimmed.isNotEmpty()) {
                                        val matchedName = quickMatches.firstOrNull { it.number == trimmed }?.name ?: trimmed
                                        when {
                                            selectedSip != null -> onCall(trimmed, selectedSip.id, matchedName, false)
                                            enabledSips.size == 1 && SipTarget.looksLikeSipTarget(trimmed) ->
                                                onCall(trimmed, enabledSips.first().id, matchedName, false)
                                            SipTarget.looksLikeSipTarget(trimmed) ->
                                                onAskLine(trimmed, matchedName, LineTransportKind.SIP, false)
                                            selectedSim != null -> onCall(trimmed, selectedSim.id, matchedName, false)
                                            else -> onAskLine(trimmed, matchedName, null, false)
                                        }
                                    }
                                }
                            ),
                            decorationBox = { innerTextField ->
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (number.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.enter_number_or_sip),
                                            style = MaterialTheme.typography.displaySmall.copy(
                                                fontSize = 20.sp,
                                                fontWeight = FontWeight.Normal,
                                                textDirection = TextDirection.Ltr
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Box(
                                        modifier = Modifier.fillMaxWidth(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        innerTextField()
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(focusRequester)
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(numberScrollState),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = number.ifEmpty { stringResource(R.string.enter_number_or_sip) },
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontSize = when {
                                        number.isEmpty() -> 20.sp
                                        number.length > 16 -> 24.sp
                                        number.length > 12 -> 28.sp
                                        else -> 32.sp
                                    },
                                    fontWeight = FontWeight.Normal,
                                    textDirection = TextDirection.Ltr
                                ),
                                color = if (number.isEmpty()) {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .clickable { keyboardMode = !keyboardMode }
                            .semantics { role = Role.Button }
                    ) {
                        Icon(
                            imageVector = if (keyboardMode) Icons.Rounded.Dialpad else Icons.Rounded.Keyboard,
                            contentDescription = stringResource(
                                if (keyboardMode) R.string.dialpad_keypad_open
                                else R.string.dialpad_keyboard_open
                            ),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    if (number.isNotEmpty()) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .semantics { role = Role.Button }
                                .combinedClickable(
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        number = number.dropLast(1)
                                    },
                                    onLongClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        number = ""
                                    }
                                )
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.Backspace,
                                contentDescription = stringResource(R.string.backspace),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (showResolvedPreview) {
                    resolvedPreview?.let { preview ->
                        Text(
                            text = stringResource(R.string.resolved_target_hint, preview.uri),
                            style = MaterialTheme.typography.labelMedium.copy(
                                textDirection = TextDirection.Ltr
                            ),
                            color = MaterialTheme.colorScheme.primary,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                }

                if (!keyboardMode) {
                Spacer(Modifier.height(10.dp))

                // Responsive 3x4 T9 Keypad styled by active DialpadSkin
                val rowSpacing = when (skin) {
                    DialpadSkin.MINIMAL_FLAT -> 4.dp
                    DialpadSkin.CLASSIC_CIRCLES -> 12.dp
                    else -> 10.dp
                }
                Column(
                    verticalArrangement = Arrangement.spacedBy(rowSpacing),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup()
                ) {
                    DIAL_ROWS.forEach { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            row.forEach { key ->
                                val onKeyTap = {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    runCatching { toneGen?.startTone(key.tone, 90) }
                                    number += key.digit
                                }
                                val onKeyLongPress = {
                                    if (key.digit == "0") {
                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        number += "+"
                                    }
                                }
                                when (skin) {
                                    DialpadSkin.MINIMAL_FLAT -> {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(54.dp)
                                                .clip(RoundedCornerShape(18.dp))
                                                .combinedClickable(
                                                    onClick = onKeyTap,
                                                    onLongClick = onKeyLongPress
                                                )
                                                .semantics { role = Role.Button }
                                        ) {
                                            Column(
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.Center
                                            ) {
                                                Text(
                                                    text = key.digit,
                                                    style = MaterialTheme.typography.headlineMedium.copy(fontSize = 28.sp),
                                                    fontWeight = FontWeight.Normal,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                if (key.letters.isNotEmpty()) {
                                                    Text(
                                                        text = key.letters,
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            letterSpacing = 1.1.sp,
                                                            fontSize = 9.sp
                                                        ),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    DialpadSkin.CLASSIC_CIRCLES -> {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Surface(
                                                shape = CircleShape,
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                modifier = Modifier
                                                    .size(64.dp)
                                                    .clip(CircleShape)
                                                    .combinedClickable(
                                                        onClick = onKeyTap,
                                                        onLongClick = onKeyLongPress
                                                    )
                                                    .semantics { role = Role.Button }
                                            ) {
                                                Column(
                                                    modifier = Modifier.fillMaxSize(),
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.Center
                                                ) {
                                                    Text(
                                                        text = key.digit,
                                                        style = MaterialTheme.typography.headlineMedium,
                                                        fontWeight = FontWeight.Normal,
                                                        color = MaterialTheme.colorScheme.onSurface
                                                    )
                                                    if (key.letters.isNotEmpty()) {
                                                        Text(
                                                            text = key.letters,
                                                            style = MaterialTheme.typography.labelSmall.copy(
                                                                letterSpacing = 1.0.sp,
                                                                fontSize = 9.sp
                                                            ),
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    DialpadSkin.OUTLINE_OLED -> {
                                        Surface(
                                            shape = RoundedCornerShape(20.dp),
                                            color = Color.Transparent,
                                            border = BorderStroke(
                                                1.dp,
                                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                                            ),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(58.dp)
                                                .clip(RoundedCornerShape(20.dp))
                                                .combinedClickable(
                                                    onClick = onKeyTap,
                                                    onLongClick = onKeyLongPress
                                                )
                                                .semantics { role = Role.Button }
                                        ) {
                                            Column(
                                                modifier = Modifier.fillMaxSize(),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.Center
                                            ) {
                                                Text(
                                                    text = key.digit,
                                                    style = MaterialTheme.typography.headlineMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                if (key.letters.isNotEmpty()) {
                                                    Text(
                                                        text = key.letters,
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            letterSpacing = 1.2.sp,
                                                            fontSize = 10.sp
                                                        ),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    DialpadSkin.MATERIAL_PILLS -> {
                                        Surface(
                                            shape = RoundedCornerShape(28.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(60.dp)
                                                .clip(RoundedCornerShape(28.dp))
                                                .combinedClickable(
                                                    onClick = onKeyTap,
                                                    onLongClick = onKeyLongPress
                                                )
                                                .semantics { role = Role.Button }
                                        ) {
                                            Column(
                                                modifier = Modifier.fillMaxSize(),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.Center
                                            ) {
                                                Text(
                                                    text = key.digit,
                                                    style = MaterialTheme.typography.headlineMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                if (key.letters.isNotEmpty()) {
                                                    Text(
                                                        text = key.letters,
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            letterSpacing = 1.2.sp,
                                                            fontSize = 10.sp
                                                        ),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                }
            }

            Spacer(Modifier.height(18.dp))

            if (callButtonMode == DialpadCallButtonMode.SIM_AND_SIP) {
                // Dual explicit Call via SIM & Call via SIP buttons (strict transport separation, zero fallback)
                val canCallSim = number.isNotBlank() && !isSipLikeInput &&
                    (lines.sims.isNotEmpty() || (isEmergencyNumber && forceEmergencyViaSim))
                val canCallSip = number.isNotBlank() && enabledSips.isNotEmpty()

                val simBtnLabel = when {
                    lines.sims.size == 1 -> lines.sims.first().effectiveLabel
                    selectedSim != null && listTapBehavior != ListTapBehavior.ALWAYS_ASK -> selectedSim.effectiveLabel
                    else -> stringResource(R.string.call_via_sim)
                }

                val sipCallHandler: (Boolean) -> Unit = { withVideo ->
                    val trimmed = number.trim()
                    if (trimmed.isNotEmpty()) {
                        val matchedName = quickMatches.firstOrNull { it.number == trimmed }?.name ?: trimmed
                        when {
                            enabledSips.size == 1 ->
                                onCall(trimmed, enabledSips.first().id, matchedName, withVideo)
                            selectedSip != null && (listTapBehavior != ListTapBehavior.ALWAYS_ASK || sessionPickedLine) ->
                                onCall(trimmed, selectedSip.id, matchedName, withVideo)
                            enabledSips.isNotEmpty() ->
                                onAskLine(trimmed, matchedName, LineTransportKind.SIP, withVideo)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            val trimmed = number.trim()
                            if (trimmed.isEmpty()) return@Button
                            val matchedName = quickMatches.firstOrNull { it.number == trimmed }?.name ?: trimmed
                            when {
                                isEmergencyNumber && forceEmergencyViaSim ->
                                    onCall(trimmed, selectedSim?.id, matchedName, false)
                                lines.sims.size == 1 ->
                                    onCall(trimmed, lines.sims.first().id, matchedName, false)
                                selectedSim != null && (listTapBehavior != ListTapBehavior.ALWAYS_ASK || sessionPickedLine) ->
                                    onCall(trimmed, selectedSim.id, matchedName, false)
                                lines.sims.isNotEmpty() ->
                                    onAskLine(trimmed, matchedName, LineTransportKind.SIM, false)
                            }
                        },
                        enabled = canCallSim,
                        shape = RoundedCornerShape(28.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isEmergencyNumber && forceEmergencyViaSim) Color(0xFFD93025) else Color(0xFF1E8E3E),
                            contentColor = Color.White
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SimCard,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (isEmergencyNumber && forceEmergencyViaSim) stringResource(R.string.call) else simBtnLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    SipCallActionButton(
                        label = stringResource(R.string.audio),
                        icon = Icons.Rounded.Call,
                        enabled = canCallSip,
                        onClick = { sipCallHandler(false) },
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp)
                    )

                    SipCallActionButton(
                        label = stringResource(R.string.video),
                        icon = Icons.Rounded.Videocam,
                        enabled = canCallSip,
                        onClick = { sipCallHandler(true) },
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp)
                    )
                }
            } else {
                // Single Call Button — respects "Always ask which line to use" unless user picked a line this session
                val askOnDial = listTapBehavior == ListTapBehavior.ALWAYS_ASK &&
                    !sessionPickedLine &&
                    !(isEmergencyNumber && forceEmergencyViaSim)
                val canPlace = number.isNotBlank() && !sipNeedsLine &&
                    (askOnDial || hasValidSelectedLine || (isEmergencyNumber && forceEmergencyViaSim))
                val callBtnColor = when {
                    sipNeedsLine -> MaterialTheme.colorScheme.surfaceContainerHighest
                    isEmergencyNumber && forceEmergencyViaSim -> Color(0xFFD93025)
                    askOnDial -> Color(0xFF1E8E3E)
                    selectedSim != null -> Color(0xFF1E8E3E)
                    selectedSip != null -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.surfaceContainerHighest
                }
                val callBtnTextColor = when {
                    !canPlace -> MaterialTheme.colorScheme.onSurfaceVariant
                    isEmergencyNumber && forceEmergencyViaSim -> Color.White
                    askOnDial -> Color.White
                    selectedSim != null -> Color.White
                    selectedSip != null -> MaterialTheme.colorScheme.onPrimary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }

                val attemptSingleCall: () -> Unit = {
                    val trimmed = number.trim()
                    if (trimmed.isNotEmpty()) {
                        val matchedName = quickMatches.firstOrNull { it.number == trimmed }?.name ?: trimmed
                        when {
                            sipNeedsLine -> {
                                lineMenuSipOnly = true
                                showLineMenu = true
                            }
                            askOnDial -> onAskLine(
                                trimmed,
                                matchedName,
                                if (isSipLikeInput) LineTransportKind.SIP else null,
                                false
                            )
                            !hasValidSelectedLine && !(isEmergencyNumber && forceEmergencyViaSim) -> {
                                lineMenuSipOnly = isSipLikeInput
                                showLineMenu = true
                            }
                            else -> onCall(trimmed, selectedLineId, matchedName, false)
                        }
                    }
                }

                val placeSelectedSipCall: (Boolean) -> Unit = { withVideo ->
                    val trimmed = number.trim()
                    if (trimmed.isNotEmpty()) {
                        val matchedName = quickMatches.firstOrNull { it.number == trimmed }?.name ?: trimmed
                        when {
                            askOnDial ->
                                onAskLine(trimmed, matchedName, LineTransportKind.SIP, withVideo)
                            selectedSip != null ->
                                onCall(trimmed, selectedSip.id, matchedName, withVideo)
                        }
                    }
                }

                // An explicitly selected SIP account gets dedicated Audio and Video call buttons
                val showSipAudioVideoButtons = selectedSip != null && !isEmergencyNumber

                if (showSipAudioVideoButtons) {
                    if (skin == DialpadSkin.MINIMAL_FLAT || skin == DialpadSkin.CLASSIC_CIRCLES) {
                        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                            SipCircleActionButton(
                                icon = Icons.Rounded.Call,
                                contentDescription = stringResource(R.string.audio),
                                enabled = number.isNotBlank(),
                                onClick = { placeSelectedSipCall(false) }
                            )
                            SipCircleActionButton(
                                icon = Icons.Rounded.Videocam,
                                contentDescription = stringResource(R.string.video),
                                enabled = number.isNotBlank(),
                                onClick = { placeSelectedSipCall(true) }
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(0.92f),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            SipCallActionButton(
                                label = stringResource(R.string.audio),
                                icon = Icons.Rounded.Call,
                                enabled = number.isNotBlank(),
                                onClick = { placeSelectedSipCall(false) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(56.dp)
                            )
                            SipCallActionButton(
                                label = stringResource(R.string.video),
                                icon = Icons.Rounded.Videocam,
                                enabled = number.isNotBlank(),
                                onClick = { placeSelectedSipCall(true) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(56.dp)
                            )
                        }
                    }
                } else if (skin == DialpadSkin.MINIMAL_FLAT || skin == DialpadSkin.CLASSIC_CIRCLES) {
                    // Clean floating circular Call button (OxygenOS / Classic look)
                    Button(
                        onClick = attemptSingleCall,
                        enabled = number.isNotBlank(),
                        shape = CircleShape,
                        contentPadding = PaddingValues(0.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = callBtnColor,
                            contentColor = callBtnTextColor
                        ),
                        modifier = Modifier.size(62.dp)
                    ) {
                        Icon(
                            imageVector = if (sipNeedsLine) Icons.Rounded.AlternateEmail else Icons.Rounded.Call,
                            contentDescription = stringResource(R.string.call),
                            modifier = Modifier.size(28.dp)
                        )
                    }
                } else {
                    Button(
                        onClick = attemptSingleCall,
                        enabled = number.isNotBlank(),
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = callBtnColor,
                            contentColor = callBtnTextColor
                        ),
                        modifier = Modifier
                            .fillMaxWidth(0.72f)
                            .height(56.dp)
                    ) {
                        Icon(
                            imageVector = when {
                                sipNeedsLine -> Icons.Rounded.AlternateEmail
                                askOnDial -> Icons.Rounded.Call
                                selectedSim != null -> Icons.Rounded.SimCard
                                selectedSip != null -> Icons.Rounded.AlternateEmail
                                else -> Icons.Rounded.Call
                            },
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                sipNeedsLine -> stringResource(R.string.select_line)
                                isEmergencyNumber && forceEmergencyViaSim -> stringResource(R.string.call)
                                askOnDial -> stringResource(R.string.call)
                                hasValidSelectedLine -> stringResource(R.string.call_via_line, currentLineLabel)
                                else -> stringResource(R.string.select_line)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/** Pill-shaped SIP call action (Audio / Video) used in the dialer's call button row. */
@Composable
private fun SipCallActionButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(28.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ),
        modifier = modifier
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Circular SIP call action used by the minimal / classic dialer skins. */
@Composable
private fun SipCircleActionButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        contentPadding = PaddingValues(0.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ),
        modifier = Modifier.size(62.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(28.dp)
        )
    }
}

