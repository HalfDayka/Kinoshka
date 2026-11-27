package hd.kinoshka.app.ui.components

import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import hd.kinoshka.app.ui.tv.rememberTvLayout
import kotlinx.coroutines.delay

/**
 * Один и тот же выбор на телефоне и на большом экране.
 *
 * Телефон: привычный нижний лист. TV/ПК: панель справа на всю высоту —
 * «Смотреть» открывает выбор серий/озвучек/источника сбоку, не перекрывая
 * постер и не превращаясь в квадратное центрированное окно.
 */
@Composable
fun AdaptiveSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberKinoSheetState(skipPartiallyExpanded = true),
    containerColor: Color = MaterialTheme.colorScheme.surface,
    shape: Shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    dialogShape: Shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
    dialogMaxWidth: Dp = 960.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!rememberTvLayout()) {
        ModalBottomSheet(
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            sheetState = sheetState,
            containerColor = containerColor,
            shape = shape,
            dragHandle = null,
        ) {
            content()
        }
        return
    }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.58f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismissRequest,
                ),
        ) {
            // ~42% окна, но не уже 380dp и не шире 720dp: на 4K-мониторе
            // панель не растягивается на пол-экрана, на планшете остаётся
            // читаемой. На узком окне — не шире самого окна.
            val desired = maxWidth * 0.42f
            val panelWidth = desired
                .coerceAtLeast(380.dp)
                .coerceAtMost(dialogMaxWidth)
                .coerceAtMost(720.dp)
                .coerceAtMost(maxWidth)
            val cardFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                repeat(3) {
                    delay(150)
                    runCatching { cardFocus.requestFocus() }
                }
            }
            Surface(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(panelWidth)
                    .fillMaxHeight()
                    .padding(vertical = 14.dp)
                    .focusRequester(cardFocus)
                    .focusable()
                    .focusGroup()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                shape = dialogShape,
                color = containerColor,
                tonalElevation = 8.dp,
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(vertical = 8.dp),
                    content = content,
                )
            }
        }
    }
}
