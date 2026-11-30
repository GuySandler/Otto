package com.otto.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.otto.android.core.User
import com.otto.android.net.OttoApi
import com.otto.android.ui.theme.OttoColors
import kotlinx.coroutines.launch

/** Sign in / create account against the Otto server. Calls onAuthed exactly once per success. */
@Composable
fun LoginScreen(
    initialServerUrl: String,
    api: OttoApi,
    onAuthed: (token: String, user: User, serverUrl: String) -> Unit,
) {
    var serverUrl by remember { mutableStateOf(initialServerUrl) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var signup by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var authed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (busy || authed) return
        val server = serverUrl.trim().ifEmpty { "http://10.0.2.2:8800" }
        val mail = email.trim()
        val pass = password
        val person = name.trim()
        error = ""
        when {
            mail.isEmpty() || pass.isEmpty() -> {
                error = "Email and password are required."
                return
            }
            signup && person.isEmpty() -> {
                error = "Please add your name."
                return
            }
        }
        busy = true
        scope.launch {
            try {
                val (token, user) =
                    if (signup) api.signup(server, mail, pass, person) else api.login(server, mail, pass)
                if (!authed) {
                    authed = true
                    onAuthed(token, user, api.baseUrl(server))
                }
            } catch (e: OttoApi.ApiError) {
                error = e.message ?: "That didn't work."
            } catch (e: Exception) {
                error = "Could not reach the server."
            }
            busy = false
        }
    }

    Box(Modifier.fillMaxSize().background(OttoColors.BG)) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 360.dp)
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .padding(horizontal = 24.dp, vertical = 32.dp),
        ) {
            Text("Otto", fontSize = 32.sp, fontWeight = FontWeight.Bold, color = OttoColors.TEXT)
            Spacer(Modifier.height(28.dp))

            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text("Server") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = fieldColors(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("Email") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = fieldColors(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = fieldColors(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            if (signup) {
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(4.dp))
            Row {
                TextButton(onClick = { signup = false }) {
                    Text(
                        "Sign in",
                        color = if (signup) OttoColors.DIM else OttoColors.TEXT,
                        fontWeight = if (signup) FontWeight.Normal else FontWeight.SemiBold,
                    )
                }
                TextButton(onClick = { signup = true }) {
                    Text(
                        "Create account",
                        color = if (signup) OttoColors.TEXT else OttoColors.DIM,
                        fontWeight = if (signup) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }

            Button(
                onClick = { submit() },
                enabled = !busy,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = OttoColors.ACCENT,
                    contentColor = androidx.compose.ui.graphics.Color(0xFF171405),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = androidx.compose.ui.graphics.Color(0xFF171405),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text(if (signup) "Create account" else "Sign in", fontSize = 15.sp)
                }
            }

            if (error.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    error,
                    color = OttoColors.ERROR,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = OttoColors.SURFACE,
    unfocusedContainerColor = OttoColors.SURFACE,
    focusedBorderColor = OttoColors.LINE,
    unfocusedBorderColor = OttoColors.LINE,
    cursorColor = OttoColors.ACCENT,
)
