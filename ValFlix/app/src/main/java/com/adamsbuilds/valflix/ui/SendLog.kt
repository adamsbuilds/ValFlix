package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.layout.Row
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
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val view = androidx.compose.ui.platform.LocalView.current
    var sending by remember { mutableStateOf(false) }

    /** Whether Android says the keyboard is showing over this dialog. */
    fun keyboardUp(): Boolean = runCatching {
        androidx.core.view.ViewCompat.getRootWindowInsets(view)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
    }.getOrDefault(false)

    /**
     * Closes the keyboard while the text box still has focus: Android only closes it for the box it's
     * typing into, so asking after the box lost focus (or was gone) did nothing, and on the Shield it stayed
     * up until Send or Back was pressed on it again. Asked every way Android offers, up to 4 times while it
     * still shows. (On the Shield it never closes this way; see the dialog windows below.)
     */
    suspend fun closeKeyboard(): Boolean {
        repeat(2) {
            keyboard?.hide()
            runCatching { androidx.core.view.ViewCompat.getWindowInsetsController(view)?.hide(androidx.core.view.WindowInsetsCompat.Type.ime()) }
            runCatching {
                val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.hideSoftInputFromWindow(view.windowToken, 0)
            }
            kotlinx.coroutines.delay(150)
            if (!keyboardUp()) return true
        }
        return false
    }

    fun send() {
        if (issue.isBlank()) { needText = true; return }
        // Send pressed again on a keyboard that stayed up: don't send the log twice.
        if (sending) return
        sending = true
        scope.launch {
            val wasUp = keyboardUp()
            val closed = closeKeyboard()
            AppLog.i("sendlog", "keyboard " + when { !wasUp -> "wasn't showing"; closed -> "closed"; else -> "still showing after asking twice (a new dialog window clears it)" })
            focusManager.clearFocus(force = true)
            stage = SendStage.SENDING
            val report = withContext(Dispatchers.IO) { AppLog.report(context, graph) }
            val sent = runCatching { AppLog.send(issue, report) }.getOrNull()
            if (sent != null) { code = sent; stage = SendStage.SENT } else stage = SendStage.FAILED
            sending = false
        }
    }

    // The question and the "sending / sent" answer are two dialog windows, not one. On the Shield the
    // keyboard's picture stayed on screen (frozen, not taking keys) after the text box went, for as long
    // as that dialog's window stayed open, whatever was asked of Android: closing that window clears it.
    androidx.compose.runtime.key(stage == SendStage.ASK) {
    VfDialog(onDismiss = { if (stage != SendStage.SENDING) onDismiss() }) {
        Text("Send log", color = VF.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        when (stage) {
            SendStage.ASK -> {
                Text("What went wrong? A short description helps match the log to the problem.", color = VF.TextDim, fontSize = 15.sp)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = issue,
                    onValueChange = { issue = it; if (it.isNotBlank()) needText = false },
                    placeholder = { Text("e.g. voice search didn't hear me", color = VF.TextFaint) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    maxLines = 4,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                        focusedBorderColor = Color.White, unfocusedBorderColor = VF.GlassBorder,
                        focusedContainerColor = VF.Glass, unfocusedContainerColor = VF.Glass, cursorColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).focusRequester(fieldFocus),
                )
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
                RequestFocusOnce(fieldFocus)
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
}
