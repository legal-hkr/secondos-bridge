package sh.hnet.secondos.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import sh.hnet.secondos.R

/**
 * A form dialog with one name field, as Music's and Clock's: the field focused with the keyboard
 * open and the current text all selected; Cancel and Save. [maxLength] for a shorter limit than the family's (the
 * watch's name: 30), [counter] to show how much of it is used. The name is checked in the field
 * ([problem] gives the sentence shown under it, or null); an empty name can't be saved.
 */
@Composable
fun NameDialog(
    title: String,
    fieldLabel: String,
    initial: String,
    onDismiss: () -> Unit,
    problem: @Composable (String) -> String? = { null },
    maxLength: Int = MAX_NAME,
    counter: Boolean = false,
    onConfirm: (String) -> Unit,
) {
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val name = value.text.trim()
    val error = if (name == initial) null else problem(name)
    val valid = name.isNotEmpty() && error == null
    val confirm = { if (valid) onConfirm(name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { if (it.text.length <= maxLength) value = it },
                label = { Text(fieldLabel) },
                singleLine = true,
                isError = error != null,
                // M3's character counter at the field's end ("15/40"), where the limit is short enough to be met
                supportingText = if (error != null || counter) {
                    {
                        Row {
                            Text(error.orEmpty(), Modifier.weight(1f))
                            if (counter) Text("${value.text.length}/$maxLength")
                        }
                    }
                } else null,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { confirm() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        dismissButton = { DialogDismissButton(onClick = onDismiss) { Text(stringResource(R.string.button_cancel)) } },
        confirmButton = { DialogConfirmButton(onClick = confirm, enabled = valid) { Text(stringResource(R.string.button_save)) } },
    )
}

const val MAX_NAME = 80
