package hd.kinoshka.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Центрированная панель контента для широких экранов (ПК, Android TV, планшет-landscape).
 *
 * В отличие от фиксированного `widthIn(max = ...)`, ширина считается долей окна:
 * после глобального масштаба плотности фиксированные dp визуально растягиваются
 * вместе с интерфейсом и снова занимают почти весь монитор. Доля же сохраняет
 * «панель на пол экрана» при любом размере окна и любом UI-масштабе.
 *
 * На компактных экранах (< [wideFrom]) контент занимает всю доступную ширину.
 */
@Composable
fun AdaptiveContentFrame(
    modifier: Modifier = Modifier,
    /** Ширина панели как доля окна на широком экране. */
    widthFraction: Float = 0.62f,
    /** Верхний предел ширины панели, чтобы на 4K она не стала гигантской. */
    maxContentWidth: Dp = 1280.dp,
    /** Ниже этой ширины окна панель не сужаем. */
    wideFrom: Dp = 840.dp,
    /** Цвет «карточки» панели. null — просто центрированная область без фона. */
    containerColor: Color? = null,
    containerShape: Shape = RoundedCornerShape(28.dp),
    /** Высота карточки как доля окна (оставляет поля сверху/снизу). */
    containerHeightFraction: Float = 0.9f,
    content: @Composable BoxScope.() -> Unit
) {
    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.TopCenter
    ) {
        val wide = maxWidth >= wideFrom
        val panelWidth = if (wide) {
            (maxWidth * widthFraction).coerceAtMost(maxContentWidth)
        } else {
            maxWidth
        }
        val panelModifier = Modifier
            .then(
                if (wide && containerColor != null) {
                    Modifier.fillMaxHeight(containerHeightFraction)
                } else {
                    Modifier.fillMaxHeight()
                }
            )
            .widthIn(max = panelWidth)
            .fillMaxWidth()
        if (wide && containerColor != null) {
            Box(
                modifier = panelModifier
                    .clip(containerShape)
                    .background(containerColor),
                content = content
            )
        } else {
            Box(modifier = panelModifier, content = content)
        }
    }
}
