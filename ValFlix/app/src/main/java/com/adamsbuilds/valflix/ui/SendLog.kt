package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SendStage { ASK, SENDING, SENT, FAILED }

/**
 * Settings › About › Send log (and the crash screen): the tester says what went wrong, then the
 * report (with sign-ins, passwords and keys removed) goes straight to ValFlix's private log drop.
 */
@Composable
fun SendLogDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val graph = context.graph
    val scope = rememberCoroutineScope()
    var issue by remember { mutableStateOf("") }
    var stage by remember { mutableStateOf(SendStage.ASK) }
    var code by remember { mutableStateOf("") }
    var needText by remember { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }
    val okFocus = remember { FocusRequester() }
    // On a TV the box is a button until OK is pressed (like the other text boxes): then the keyboard opens on
    // purpose, and Back or Send closes it and returns to the button, so the keyboard can't pop straight back up.
    val tv = LocalLayout.current.isTv
    var editing by remember { mutableStateOf(!tv) }
    var backToBox by remember { mutableStateOf(false) }
    val boxFocus = remember { FocusRequester() }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    fun closeKeyboard() { keyboard?.hide(); editing = false; backToBox = true }

    fun send() {
        if (issue.isBlank()) { needText = true; return }
        stage = SendStage.SENDING
        scope.launch {
            val report = withContext(Dispatchers.IO) { AppLog.report(context, graph) }
            val sent = runCatching { AppLog.send(issue, report) }.getOrNull()
            if (sent != null) { code = sent; stage = SendStage.SENT } else stage = SendStage.FAILED
        }
    }

    VfDialog(onDismiss = { if (stage != SendStage.SENDING) onDismiss() }) {
        Text("Send log", color = VF.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        when (stage) {
            SendStage.ASK -> {
                Text("What went wrong? A short description helps match the log to the problem.", color = VF.TextDim, fontSize = 15.sp)
                Spacer(Modifier.height(12.dp))
                if (!editing) {
                    Focusable(
                        onClick = { editing = true },
                        shape = RoundedCornerShape(12.dp), scale = 1f, ring = false, focusRequester = boxFocus,
                        modifier = Modifier.fillMaxWidth(),
                    ) { focused ->
                        Box(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else VF.GlassBorder, RoundedCornerShape(12.dp))
                                .padding(horizontal = 16.dp, vertical = 17.dp),
                        ) {
                            Text(
                                issue.ifBlank { if (focused) "Press OK to type" else "e.g. voice search didn't hear me" },
                                color = if (issue.isBlank()) VF.TextFaint else Color.White, fontSize = 16.sp, maxLines = 4,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (backToBox) LaunchedEffect(Unit) { kotlinx.coroutines.delay(50); runCatching { boxFocus.requestFocus() }; backToBox = false }
                } else {
                    OutlinedTextField(
                        value = issue,
                        onValueChange = { issue = it; if (it.isNotBlank()) needText = false },
                        placeholder = { Text("e.g. voice search didn't hear me", color = VF.TextFaint) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { if (tv) closeKeyboard(); send() }),
                        maxLines = 4,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                            focusedBorderColor = Color.White, unfocusedBorderColor = VF.GlassBorder,
                            focusedContainerColor = VF.Glass, unfocusedContainerColor = VF.Glass, cursorColor = Color.White,
                        ),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).focusRequester(fieldFocus)
                            .tvBackClosesKeyboard(tv) { closeKeyboard() },
                    )
                    if (tv) LaunchedEffect(Unit) {
                        kotlinx.coroutines.delay(50)
                        runCatching { fieldFocus.requestFocus() }
                        kotlinx.coroutines.delay(120)
                        keyboard?.show()
                    }
                }
                if (needText) {
                    Spacer(Modifier.height(6.dp))
                    Text("Please type what went wrong first.", color = VF.Warn, fontSize = 14.sp)
                }
                Spacer(Modifier.height(8.dp))
                Text("Sign-ins, passwords and API keys are removed before it's sent.", color = VF.TextFaint, fontSize = 13.sp)
                Spacer(Modifier.height(16.dp))
                Row {
                    PillButton("Send", onClick = { send() }, primary = true)
                    Spacer(Modifier.width(12.dp))
                    PillButton("Cancel", onClick = onDismiss)
                }
                RequestFocusOnce(if (tv) boxFocus else fieldFocus)
            }
            SendStage.SENDING -> Row(verticalAlignment = Alignment.CenterVertically) {
                Loading()
                Spacer(Modifier.width(14.dp))
                Text("Sending…", color = VF.TextDim, fontSize = 15.sp)
            }
            SendStage.SENT -> {
                Text("Log sent ✓", color = VF.Cached, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text("Thanks! If you're asked which one is yours, it's $code.", color = VF.TextDim, fontSize = 15.sp)
                Spacer(Modifier.height(16.dp))
                PillButton("Done", onClick = onDismiss, focusRequester = okFocus, primary = true)
                RequestFocusOnce(okFocus, stage)
            }
            SendStage.FAILED -> {
                Text("Couldn't send the log. Check the connection and try again.", color = VF.TextDim, fontSize = 15.sp)
                Spacer(Modifier.height(16.dp))
                Row {
                    PillButton("Try again", onClick = { send() }, focusRequester = okFocus, primary = true)
                    Spacer(Modifier.width(12.dp))
                    PillButton("Close", onClick = onDismiss)
                }
                RequestFocusOnce(okFocus, stage)
            }
        }
    }
}
