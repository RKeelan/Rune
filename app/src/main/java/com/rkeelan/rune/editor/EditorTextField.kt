package com.rkeelan.rune.editor

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rkeelan.rune.editor.syntax.SyntaxHighlightTransformation

@Composable
fun EditorTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    fontSize: Int,
    wordWrap: Boolean,
    modifier: Modifier = Modifier,
    syntaxHighlighting: Boolean = true,
    verticalScrollState: androidx.compose.foundation.ScrollState = rememberScrollState()
) {
    val horizontalScrollState = rememberScrollState()
    val textColor = MaterialTheme.colorScheme.onSurface
    val isDarkTheme = isSystemInDarkTheme()

    val textStyle = remember(fontSize, textColor) {
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = fontSize.sp,
            color = textColor,
            lineHeight = (fontSize * 1.5).sp
        )
    }

    val visualTransformation = remember(syntaxHighlighting, isDarkTheme, textColor) {
        if (syntaxHighlighting) {
            SyntaxHighlightTransformation(isDarkTheme, textColor)
        } else {
            VisualTransformation.None
        }
    }

    val scrollModifier = if (wordWrap) {
        Modifier.verticalScroll(verticalScrollState)
    } else {
        Modifier
            .verticalScroll(verticalScrollState)
            .horizontalScroll(horizontalScrollState)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(scrollModifier)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = textStyle,
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            visualTransformation = visualTransformation,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}
