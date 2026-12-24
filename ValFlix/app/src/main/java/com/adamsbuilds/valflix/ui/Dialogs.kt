package com.adamsbuilds.valflix.ui

import androidx.compose.ui.input.key.onPreviewKeyEvent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.type
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.adamsbuilds.valflix.accounts.DeviceCode
import com.adamsbuilds.valflix.accounts.PollResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun VfDialog(onDismiss: () -> Unit, maxWidth: androidx.compose.ui.unit.Dp = 720.dp, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassPanel(Modifier.padding(20.dp).widthIn(max = maxWidth).background(Color(0xF21C1C22), RoundedCornerShape(20.dp))) {
            Column(Modifier.onPreviewKeyEvent { LongPressGuard.swallow(it) }.padding(24.dp), content = content)
        }
    }
}

@Composable
fun ConfirmDialog(title: String, message: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val fr = remember { FocusRequester() }
    VfDialog(onDismiss) {
        Text(title, color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Text(message, color = VF.TextDim, fontSize = 16.sp)
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            PillButton("Cancel", onClick = onDismiss, focusRequester = fr)
            PillButton(confirm, onClick = { onConfirm(); onDismiss() })
        }
        RequestFocusOnce(fr)
    }
}

/** Text entry (API keys, add-on URLs). [onSubmit] returns an error to show, or null to close. */
@Composable
fun InputDialog(
    title: String,
    help: String,
    initial: String = "",
    onDismiss: () -> Unit,
    submitLabel: String = "Save",
    busyLabel: String = "Checking…",
    placeholder: String = "Type or paste it here",
    /** Addresses, keys and logins: no autocorrect, suggestions or capitals (keyboards add spaces after suggestions). */
    plain: Boolean = true,
    /** Long text (an add-on link with its settings in it): shown over several lines and scrollable, not cut off. */
    long: Boolean = false,
    /** Digits only (a pairing code): the number keyboard, and no Paste from phone. */
    numeric: Boolean = false,
    onSubmit: suspend (String) -> String?,
) {
    val l = LocalLayout.current
    var text by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var fromPhone by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val fieldFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    // On a TV, focusing the text box straight away pops the on-screen keyboard over the dialog.
    val focusFieldFirst = l.isPhone
    // On a TV the box is a button until OK is pressed (like Search): then the keyboard opens on purpose and
    // takes the remote. Just moving onto a text box could pop the keyboard while the remote stayed behind it.
    val tv = l.isTv
    var editing by remember { mutableStateOf(!tv) }
    val boxFocus = remember { FocusRequester() }
    var fieldHadFocus by remember { mutableStateOf(false) }
    var backToBox by remember { mutableStateOf(false) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current

    fun submit() {
        if (busy) return
        busy = true
        scope.launch {
            val err = onSubmit(text.trim())
            busy = false
            if (err == null) onDismiss() else error = err
        }
    }

    VfDialog(onDismiss) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(title, color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(help, color = VF.TextDim, fontSize = 15.sp)
                Spacer(Modifier.height(18.dp))
                if (!editing) {
                    Focusable(
                        onClick = { fieldHadFocus = false; editing = true },
                        shape = RoundedCornerShape(8.dp), scale = 1f, ring = false, focusRequester = boxFocus,
                        modifier = Modifier.fillMaxWidth(),
                    ) { focused ->
                        Box(
                            Modifier.fillMaxWidth()
                                .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else VF.GlassBorder, RoundedCornerShape(8.dp))
                                .padding(horizontal = 16.dp, vertical = 17.dp),
                        ) {
                            Text(
                                text.ifBlank { if (focused) "Press OK to type" else placeholder },
                                color = if (text.isBlank()) VF.TextFaint else Color.White, fontSize = 16.sp, maxLines = if (long) 4 else 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (backToBox) LaunchedEffect(Unit) { kotlinx.coroutines.delay(50); runCatching { boxFocus.requestFocus() }; backToBox = false }
                } else {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it; error = null },
                        singleLine = !long,
                        maxLines = if (long) 5 else 1,
                        placeholder = { Text(placeholder, color = VF.TextFaint) },
                        keyboardOptions = if (numeric) KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword,
                            imeAction = ImeAction.Done,
                        ) else if (plain) KeyboardOptions(
                            capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ) else KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = {
                            // TV: the keyboard closes and the remote goes back to the box, then it's checked.
                            if (tv) { keyboard?.hide(); editing = false; backToBox = true }
                            submit()
                        }),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                            focusedBorderColor = Color.White, unfocusedBorderColor = VF.GlassBorder, cursorColor = Color.White,
                        ),
                        modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus)
                            .tvBackClosesKeyboard(tv) { keyboard?.hide(); editing = false; backToBox = true }
                            .onFocusChanged { f ->
                            if (f.isFocused) fieldHadFocus = true
                            // Moved off the box on a TV: back to the button form.
                            else if (tv && fieldHadFocus) editing = false
                        },
                    )
                    if (tv) LaunchedEffect(Unit) {
                        kotlinx.coroutines.delay(50)
                        runCatching { fieldFocus.requestFocus() }
                        kotlinx.coroutines.delay(120)
                        keyboard?.show()
                    }
                }
                if (error != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(error ?: "", color = VF.Warn, fontSize = 14.sp)
                }
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    PillButton(if (busy) busyLabel else submitLabel, onClick = { submit() }, primary = true)
                    PillButton("Cancel", onClick = onDismiss, focusRequester = cancelFocus)
                    // Long links and keys are easier to paste on a phone than to type with a remote.
                    if (plain && !numeric && !l.isPhone) PillButton("Paste from phone", onClick = { fromPhone = true })
                }
            }
        }
        RequestFocusOnce(if (focusFieldFirst) fieldFocus else if (tv) boxFocus else cancelFocus)
    }
    if (fromPhone) PhonePasteDialog(onText = { text = it; error = null }, onDismiss = { fromPhone = false })
}

/** Device-code linking: shows the code, the site and a QR code, and polls until approved. */
@Composable
fun LinkDialog(
    serviceName: String,
    start: suspend () -> DeviceCode?,
    missingSetupHint: String?,
    onLinked: () -> Unit,
    onDismiss: () -> Unit,
) {
    var code by remember { mutableStateOf<DeviceCode?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var secondsLeft by remember { mutableIntStateOf(0) }
    val cancelFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        val c = start()
        if (c == null) {
            message = missingSetupHint ?: "Couldn't start linking with $serviceName. Check your connection and try again."
            return@LaunchedEffect
        }
        code = c
        val deadline = System.currentTimeMillis() + c.expiresInSec * 1000L
        var interval = c.intervalSec.coerceAtLeast(2)
        while (System.currentTimeMillis() < deadline) {
            secondsLeft = ((deadline - System.currentTimeMillis()) / 1000).toInt()
            delay(interval * 1000L)
            when (runCatching { c.poll() }.getOrDefault(PollResult.PENDING)) {
                PollResult.DONE -> { onLinked(); onDismiss(); return@LaunchedEffect }
                // The sign-in standard: "slow_down" means wait 5 seconds longer from now on.
                PollResult.SLOW_DOWN -> interval += 5
                PollResult.FAILED -> { message = c.failureReason() ?: "$serviceName didn't accept the link. Close this and try again."; return@LaunchedEffect }
                PollResult.PENDING -> Unit
            }
        }
        message = "The code expired. Close this and try again."
    }

    VfDialog(onDismiss) {
        Text("Link $serviceName", color = VF.Text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(18.dp))
        val c = code
        when {
            message != null -> Text(message ?: "", color = VF.TextDim, fontSize = 17.sp)
            c == null -> Loading(Modifier.fillMaxWidth(), "Getting a code…")
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    QrImage(c.qrUrl, 190.dp)
                    Spacer(Modifier.height(8.dp))
                    Text("Scan to approve", color = VF.TextFaint, fontSize = 13.sp)
                }
                Spacer(Modifier.width(30.dp))
                Column {
                    Text("Or on any browser, go to", color = VF.TextDim, fontSize = 16.sp)
                    if (LocalLayout.current.isTv) Text(c.verifyUrl.removePrefix("https://"), color = VF.Text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    else {
                        // Phones and tablets: tap it to open the page the QR code goes to, with the code copied for pages that ask for it.
                        val context = androidx.compose.ui.platform.LocalContext.current
                        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                        Text(
                            c.verifyUrl.removePrefix("https://"), color = Color(0xFF6EA8FE), fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                            textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                            modifier = Modifier.clickable {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(c.userCode))
                                runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(c.qrUrl))) }
                                    .onFailure { android.widget.Toast.makeText(context, "No browser to open the link with.", android.widget.Toast.LENGTH_SHORT).show() }
                            }.padding(vertical = 4.dp),
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Text("and enter", color = VF.TextDim, fontSize = 16.sp)
                    Text(c.userCode, color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = 4.sp)
                    Spacer(Modifier.height(10.dp))
                    Text("Waiting for approval… ${secondsLeft / 60}:%02d left".format(secondsLeft % 60), color = VF.TextFaint, fontSize = 14.sp)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        PillButton("Close", onClick = onDismiss, focusRequester = cancelFocus)
        RequestFocusOnce(cancelFocus)
    }
}

/** Pick one option from a list; the current one is focused and ticked. */
@Composable
fun ChoiceDialog(
    title: String,
    options: List<Pair<String, String>>,
    current: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val l = LocalLayout.current
    val currentFocus = remember { FocusRequester() }
    VfDialog(onDismiss) {
        Text(title, color = VF.Text, fontSize = l.pageTitle * 0.85f, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        androidx.compose.foundation.lazy.LazyColumn(
            modifier = Modifier.heightIn(max = l.screenH * 0.6f).width(360.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(4.dp),
        ) {
            items(options.size) { i ->
                val (value, label) = options[i]
                val selected = value == current
                Focusable(
                    onClick = { onPick(value); onDismiss() },
                    focusRequester = if (selected || (i == 0 && options.none { it.first == current })) currentFocus else null,
                    shape = RoundedCornerShape(10.dp), scale = 1.02f, ring = false,
                    modifier = Modifier.fillMaxWidth(),
                ) { focused ->
                    Row(
                        Modifier.fillMaxWidth().background(if (focused) Color.White else Color.Transparent).padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, color = if (focused) Color.Black else VF.Text, fontSize = l.body, modifier = Modifier.weight(1f))
                        if (selected) Text("✓", color = if (focused) Color.Black else VF.Cached, fontSize = l.body, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        RequestFocusOnce(currentFocus)
    }
}

val LANGUAGES = listOf(
    "en" to "English", "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian",
    "pt" to "Portuguese", "nl" to "Dutch", "sv" to "Swedish", "da" to "Danish", "no" to "Norwegian",
    "fi" to "Finnish", "pl" to "Polish", "ru" to "Russian", "uk" to "Ukrainian", "tr" to "Turkish",
    "ar" to "Arabic", "he" to "Hebrew", "hi" to "Hindi", "ja" to "Japanese", "ko" to "Korean",
    "zh" to "Chinese", "th" to "Thai", "vi" to "Vietnamese", "id" to "Indonesian", "el" to "Greek",
    "cs" to "Czech", "hu" to "Hungarian", "ro" to "Romanian",
)

/**
 * TV: Back while typing closes the keyboard and hands the remote back to the box (as a button), caught before
 * the keyboard sees it. Left to the keyboard, Back hid it but left the box focused, and some TV keyboards
 * popped straight back up.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun Modifier.tvBackClosesKeyboard(tv: Boolean, close: () -> Unit): Modifier =
    if (!tv) this else onPreInterceptKeyBeforeSoftKeyboard { e ->
        if (e.key != androidx.compose.ui.input.key.Key.Back) return@onPreInterceptKeyBeforeSoftKeyboard false
        if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyUp) close()
        true
    }
