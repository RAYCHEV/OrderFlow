package com.thexcoder.orderflow.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

private val LocalKeyboardFields = staticCompositionLocalOf<MutableMap<Any, LayoutCoordinates>?> { null }

@Composable
internal fun rememberKeyboardDismissal(): () -> Unit {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    return remember(focus, keyboard) {
        {
            focus.clearFocus()
            if (keyboard != null) keyboard.hide()
        }
    }
}

/** Observes taps without consuming them. Each dialog has its own coordinates and field registry. */
@Composable
internal fun KeyboardDismissArea(content: @Composable (Modifier) -> Unit) {
    val fields = remember { mutableMapOf<Any, LayoutCoordinates>() }
    val dismiss by rememberUpdatedState(rememberKeyboardDismissal())
    val coordinates = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val modifier = Modifier.onGloballyPositioned { coordinates[0] = it }.pointerInput(fields) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val layout = coordinates[0]?.takeIf { it.isAttached }
            val point = layout?.localToRoot(down.position)
            val insideField = point == null || fields.values.any { it.isAttached && it.boundsInRoot().contains(point) }
            if (waitForUpOrCancellation(PointerEventPass.Initial) != null && !insideField) dismiss()
        }
    }
    CompositionLocalProvider(LocalKeyboardFields provides fields) { content(modifier) }
}

@Composable
internal fun FormDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit
) {
    val dismissIme = remember { arrayOfNulls<() -> Boolean>(1) }
    Dialog(onDismissRequest = { if (dismissIme[0]?.invoke() != true) onDismissRequest() }) {
        val dismissKeyboard = rememberKeyboardDismissal()
        val ime = WindowInsets.ime
        val density = LocalDensity.current
        SideEffect {
            dismissIme[0] = {
                val visible = ime.getBottom(density) > 0
                if (visible) dismissKeyboard()
                visible
            }
        }
        KeyboardDismissArea { keyboardArea ->
            Surface(keyboardArea, shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    ProvideTextStyle(MaterialTheme.typography.headlineSmall) { title() }
                    Column(Modifier.weight(1f, fill = false)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) { text() }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        dismissButton()
                        confirmButton()
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrderTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    onSubmit: (() -> Unit)? = null
) {
    val fields = LocalKeyboardFields.current
    val key = remember { Any() }
    val dismiss = rememberKeyboardDismissal()
    DisposableEffect(fields, key) { onDispose { fields?.remove(key) } }
    OutlinedTextField(
        value = value, onValueChange = onValueChange, label = label, enabled = enabled,
        modifier = modifier.onGloballyPositioned { if (enabled) fields?.set(key, it) else fields?.remove(key) },
        supportingText = supportingText, isError = isError, visualTransformation = visualTransformation,
        keyboardOptions = if (singleLine && keyboardOptions.imeAction == ImeAction.Default) {
            keyboardOptions.copy(imeAction = ImeAction.Done)
        } else keyboardOptions,
        keyboardActions = KeyboardActions(
            onDone = { dismiss(); onSubmit?.invoke() },
            onSearch = onSubmit?.let { submit -> { dismiss(); submit() } }
        ),
        singleLine = singleLine, minLines = minLines, maxLines = maxLines
    )
}
