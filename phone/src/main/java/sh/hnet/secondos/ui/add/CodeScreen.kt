package sh.hnet.secondos.ui.add

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.insert
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.then
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.PairingCode
import sh.hnet.secondos.link.PairingState
import sh.hnet.secondos.protocol.pairing.NumericCode
import sh.hnet.secondos.ui.components.FormPage

/**
 * Typing the code (SPEC §4.3): digits only, grouped by three as shown on the watch (drawn, never typed), "Connect"
 * once complete. A wrong code keeps the digits for fixing; too many attempts clear them (the watch shows a new code).
 */
@Composable
fun CodeScreen(onBack: () -> Unit, onSubmitted: () -> Unit) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val field = rememberTextFieldState()
    val focus = remember { FocusRequester() }
    val pairing by app.pairing.state.collectAsState()
    var error by remember { mutableStateOf<String?>(null) }
    val wrong = (pairing as? PairingState.WrongCode)?.attemptsLeft
    val wrongText = wrong?.let { stringResource(R.string.error_code_wrong, it) }
    val tooMany = stringResource(R.string.error_code_attempts)
    LaunchedEffect(pairing) {
        when (pairing) {
            is PairingState.WrongCode -> error = wrongText
            PairingState.TooManyAttempts -> {
                field.clearText()
                error = tooMany
            }
            else -> Unit
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val complete = field.text.length == NumericCode.LENGTH
    val submit = {
        if (complete) {
            error = null
            app.pairing.start(PairingCode.Typed(field.text.toString()))
            onSubmitted()
        }
    }
    // Back after a wrong code: the association kept for retyping goes (review, 17 Dec 2026)
    val leave = {
        if (pairing is PairingState.WrongCode || pairing == PairingState.TooManyAttempts) app.pairing.cancel()
        onBack()
    }
    androidx.activity.compose.BackHandler(onBack = leave)
    FormPage(title = stringResource(R.string.title_type_code), confirmLabel = stringResource(R.string.button_connect), onConfirm = submit, onBack = leave, confirmEnabled = complete) {
        OutlinedTextField(
            state = field,
            label = { Text(stringResource(R.string.label_code)) },
            inputTransformation = DigitsOnly.then(InputTransformation.maxLengthTrim(NumericCode.LENGTH)),
            outputTransformation = GroupsOfThree,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            onKeyboardAction = { submit() },
            lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine,
            isError = error != null,
            supportingText = error?.let { { Text(it) } },
            trailingIcon = error?.let { { Icon(painterResource(R.drawable.ic_error), contentDescription = null) } },
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
    }
}

/** Only digits get in. */
private val DigitsOnly = InputTransformation {
    if (!asCharSequence().all { it in '0'..'9' }) revertAllChanges()
}

/** Spaces between groups of three, a last group of one joining the one before ("482 913 075"), as NumericCode.group. */
private val GroupsOfThree = OutputTransformation {
    // Each space goes in at its place in the grouped text; earlier insertions have already shifted the rest
    NumericCode.group(asCharSequence().toString()).forEachIndexed { index, c -> if (c == ' ') insert(index, " ") }
}
