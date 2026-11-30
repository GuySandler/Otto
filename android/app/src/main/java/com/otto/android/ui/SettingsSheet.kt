package com.otto.android.ui

import android.accounts.AccountManager
import android.accounts.AccountManagerCallback
import android.accounts.AccountManagerFuture
import android.accounts.AuthenticatorException
import android.accounts.OperationCanceledException
import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.otto.android.R
import com.otto.android.core.AppSettings
import com.otto.android.core.OttoClient
import com.otto.android.core.UiState
import com.otto.android.ui.theme.OttoColors
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The settings sheet: conversation / voice / personality / instruct / listening /
 * capabilities / connections / account. Session-config changes apply immediately
 * through the client; listening knobs stay local (no server round-trip).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    client: OttoClient,
    state: UiState,
    settings: AppSettings,
    onSignOut: () -> Unit,
    onDismiss: () -> Unit,
) {
    val bootstrap = state.bootstrap
    val context = LocalContext.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = OttoColors.SURFACE,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
        ) {
            Section("Conversation")
            DropdownField(
                label = "Model",
                options = (bootstrap?.models ?: emptyList()).map { it.id to it.label },
                selected = settings.model,
                onSelect = { id -> client.updateSessionConfig { it.copy(model = id) } },
            )
            DropdownField(
                label = "Speech-to-text",
                options = (bootstrap?.sttModels ?: emptyList()).map { it.id to it.label },
                selected = settings.sttModel,
                onSelect = { id -> client.updateSessionConfig { it.copy(sttModel = id) } },
            )
            DropdownField(
                label = "Reasoning effort",
                options = listOf("" to "Default", "low" to "Low", "medium" to "Medium", "high" to "High"),
                selected = settings.reasoningEffort,
                onSelect = { value -> client.updateSessionConfig { it.copy(reasoningEffort = value) } },
            )

            Section("Voice")
            DropdownField(
                label = "Voice",
                options = (bootstrap?.voices ?: emptyList()).map { it.id to it.label },
                selected = settings.voice,
                onSelect = { id -> client.updateSessionConfig { it.copy(voice = id) } },
            )

            Section("Personality")
            DropdownField(
                label = "Personality",
                options = (bootstrap?.personalities ?: emptyList()).map { it.id to it.name },
                selected = settings.personality,
                onSelect = { id -> client.updateSessionConfig { it.copy(personality = id) } },
            )

            Section("Instruct")
            OutlinedTextField(
                value = settings.instruct,
                onValueChange = { text -> client.updateSessionConfig { it.copy(instruct = text) } },
                placeholder = { Text("Standing instructions…", color = OttoColors.DIM) },
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = OttoColors.SURFACE2,
                    unfocusedContainerColor = OttoColors.SURFACE2,
                    focusedBorderColor = OttoColors.LINE,
                    unfocusedBorderColor = OttoColors.LINE,
                    cursorColor = OttoColors.ACCENT,
                ),
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )

            Section("Listening")
            SliderRow(
                label = "Sensitivity",
                value = settings.sensitivity.toFloat(),
                valueRange = 0f..100f,
                valueText = "${settings.sensitivity}",
                onValueChange = { v -> client.updateListeningSettings { it.copy(sensitivity = v.toInt()) } },
            )
            SliderRow(
                label = "End-of-speech silence",
                value = settings.silenceMs.toFloat(),
                valueRange = 200f..2000f,
                valueText = "${settings.silenceMs} ms",
                onValueChange = { v ->
                    client.updateListeningSettings { it.copy(silenceMs = v.toInt(), localSilenceOverride = true) }
                },
            )
            SliderRow(
                label = "Interrupt within",
                value = settings.interruptMs.toFloat(),
                valueRange = 150f..600f,
                valueText = "${settings.interruptMs} ms",
                onValueChange = { v -> client.updateListeningSettings { it.copy(interruptMs = v.toInt()) } },
            )

            Section("Capabilities")
            val backgroundAvailable = bootstrap?.capabilities?.backgroundModelAvailable
            SwitchRow(
                label = "Parallel agents",
                checked = settings.parallelAgents,
                onCheckedChange = { checked -> client.updateSessionConfig { it.copy(parallelAgents = checked) } },
            )
            SwitchRow(
                label = "Background model",
                checked = settings.backgroundModel,
                onCheckedChange = { checked -> client.updateSessionConfig { it.copy(backgroundModel = checked) } },
                enabled = backgroundAvailable != false,
                caption = if (backgroundAvailable == false) "not offered for this model" else null,
            )

            Section("Connections")
            val connections = bootstrap?.connections
            val google = connections?.google
            if (google?.connected == true) {
                OutlinedButton(
                    onClick = { client.disconnectGoogle() },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = OttoColors.ERROR,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Disconnect Google") }
            } else {
                val googleScope = client.googleAccountScope()
                var googleError by remember { mutableStateOf<String?>(null) }
                OutlinedButton(
                    // AccountManager one-time server auth code flow: Play Services
                    // shows the account picker/consent and returns a single-use code
                    // the server swaps for tokens (the browser/custom-scheme PKCE
                    // flow is rejected for Android clients: "Custom URI scheme is
                    // not enabled").
                    onClick = {
                        googleError = null
                        val activity = context as? Activity ?: return@OutlinedButton
                        val callback = AccountManagerCallback<Bundle> { future ->
                            try {
                                val code = future.result.getString(AccountManager.KEY_AUTHTOKEN)
                                if (code.isNullOrBlank()) {
                                    googleError = "No auth code from Google"
                                } else {
                                    client.connectGoogleCode(code) { ok ->
                                        if (ok) googleError = null
                                    }
                                }
                            } catch (e: OperationCanceledException) {
                                Log.w("SettingsSheet", "Google auth cancelled", e)
                                googleError = e.message ?: "Google sign-in cancelled"
                            } catch (e: AuthenticatorException) {
                                Log.w("SettingsSheet", "Google auth failed", e)
                                googleError = e.message ?: "Google auth failed"
                            } catch (e: IOException) {
                                Log.w("SettingsSheet", "Google auth failed", e)
                                googleError = e.message ?: "Google auth failed"
                            } catch (e: Exception) {
                                // Play Services' GoogleAuthException can't be named
                                // without a gms dependency — catch it generically.
                                Log.w("SettingsSheet", "Google auth failed", e)
                                googleError = e.message ?: "Google auth failed"
                            }
                        }
                        AccountManager.get(context).getAuthTokenByFeatures(
                            "com.google", googleScope, null, activity, null, null,
                            callback, Handler(Looper.getMainLooper()),
                        )
                    },
                    enabled = googleScope.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = OttoColors.TEXT,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Connect Google") }
                googleError?.let {
                    Text(it, color = OttoColors.ERROR, fontSize = 12.sp)
                }
                if (google != null && !google.configured) {
                    Text(
                        "Google OAuth isn't configured on the server",
                        color = OttoColors.DIM,
                        fontSize = 12.sp,
                    )
                }
            }
            val slack = connections?.slack
            if (slack?.connected == true) {
                Text(
                    slack.team ?: "Connected",
                    color = OttoColors.DIM,
                    fontSize = 13.sp,
                )
                OutlinedButton(
                    onClick = { client.disconnectSlack() },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = OttoColors.ERROR,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Disconnect Slack") }
            } else {
                var slackToken by remember { mutableStateOf("") }
                var slackBusy by remember { mutableStateOf(false) }
                OutlinedTextField(
                    value = slackToken,
                    onValueChange = { slackToken = it },
                    label = { Text("Slack bot token") },
                    placeholder = { Text("xoxb-…", color = OttoColors.DIM) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    visualTransformation = PasswordVisualTransformation(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = OttoColors.SURFACE2,
                        unfocusedContainerColor = OttoColors.SURFACE2,
                        focusedBorderColor = OttoColors.LINE,
                        unfocusedBorderColor = OttoColors.LINE,
                        cursorColor = OttoColors.ACCENT,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = {
                        slackBusy = true
                        client.connectSlack(slackToken.trim()) { ok ->
                            slackBusy = false
                            if (ok) slackToken = ""
                        }
                    },
                    enabled = !slackBusy && slackToken.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = OttoColors.TEXT,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Connect Slack") }
            }

            Section("Connection")
            var serverUrl by remember(settings.serverUrl) { mutableStateOf(settings.serverUrl) }
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text("Server URL") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = OttoColors.SURFACE2,
                    unfocusedContainerColor = OttoColors.SURFACE2,
                    focusedBorderColor = OttoColors.LINE,
                    unfocusedBorderColor = OttoColors.LINE,
                    cursorColor = OttoColors.ACCENT,
                ),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                // reconnecting is expensive: apply on blur, not per keystroke
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focus ->
                        if (!focus.isFocused && serverUrl.trim() != settings.serverUrl) {
                            client.changeServerUrl(serverUrl)
                        }
                    },
            )
            OutlinedTextField(
                value = settings.lunarouteApiKey,
                onValueChange = { text -> client.updateSessionConfig { it.copy(lunarouteApiKey = text) } },
                label = { Text("Lunaroute API key") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                visualTransformation = PasswordVisualTransformation(),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = OttoColors.SURFACE2,
                    unfocusedContainerColor = OttoColors.SURFACE2,
                    focusedBorderColor = OttoColors.LINE,
                    unfocusedBorderColor = OttoColors.LINE,
                    cursorColor = OttoColors.ACCENT,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            Section("Account")
            Text(
                settings.email.ifEmpty { "Signed in" },
                color = OttoColors.DIM,
                fontSize = 13.sp,
            )
            OutlinedButton(
                onClick = onSignOut,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = OttoColors.ERROR,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Sign out") }

            Section(stringResource(R.string.settings_history_title))
            // Read-only list of the sessions persisted on socket close.
            val history = remember { client.sessionHistory() }
            if (history.isEmpty()) {
                Text(
                    stringResource(R.string.settings_history_empty),
                    color = OttoColors.DIM,
                    fontSize = 13.sp,
                )
            } else {
                history.forEach { session ->
                    Column {
                        Text(
                            remember(session.startedAt) {
                                SimpleDateFormat("MMM d, yyyy · HH:mm", Locale.getDefault())
                                    .format(Date(session.startedAt))
                            },
                            color = OttoColors.TEXT,
                            fontSize = 14.sp,
                        )
                        val snippet = session.firstUserText.replace('\n', ' ').trim().take(60)
                        Text(
                            if (snippet.isEmpty()) "${session.entryCount} messages"
                            else "${session.entryCount} messages — $snippet",
                            color = OttoColors.DIM,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(
        title.uppercase(),
        color = OttoColors.DIM,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.2.sp,
    )
}

/** Read-only field with a dropdown of (id, label) options; shows the label, keeps the id. */
@Composable
private fun DropdownField(
    label: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second ?: selected
    Box {
        OutlinedTextField(
            value = selectedLabel,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(label) },
            trailingIcon = { Icon(Icons.Filled.ArrowDropDown, contentDescription = null, tint = OttoColors.DIM) },
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = OttoColors.SURFACE2,
                unfocusedContainerColor = OttoColors.SURFACE2,
                focusedBorderColor = OttoColors.LINE,
                unfocusedBorderColor = OttoColors.LINE,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        // transparent overlay so the whole field opens the menu
        Box(
            Modifier
                .matchParentSize()
                .clickable { expanded = !expanded },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = OttoColors.SURFACE2,
        ) {
            options.forEach { (id, text) ->
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(text, color = OttoColors.TEXT, fontSize = 14.sp)
                            if (id != text) {
                                Spacer(Modifier.width(8.dp))
                                Text(id, color = OttoColors.DIM, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    },
                    onClick = {
                        onSelect(id)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValueChange: (Float) -> Unit,
) {
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                label,
                color = OttoColors.TEXT,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f),
            )
            Text(valueText, color = OttoColors.DIM, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = OttoColors.ACCENT,
                activeTrackColor = OttoColors.ACCENT,
                inactiveTrackColor = OttoColors.LINE,
            ),
        )
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    caption: String? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = if (enabled) OttoColors.TEXT else OttoColors.DIM, fontSize = 14.sp)
            if (caption != null) {
                Spacer(Modifier.height(2.dp))
                Text(caption, color = OttoColors.DIM, fontSize = 11.sp)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = if (enabled) onCheckedChange else null,
        )
    }
}
