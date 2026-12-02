package ai.storyteller.lightcraft.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * One line of words that never spills out of its room, whatever the language: at [fontSize] when it
 * fits, else a step smaller down to [minFontSize], else cut with "…". The words are read in full by
 * a screen reader either way.
 */
@Composable
fun FitText(
    text: String,
    color: Color,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
    minFontSize: TextUnit = 8.sp,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign = TextAlign.Start,
    style: TextStyle? = null,
) {
    BasicText(
        text,
        modifier,
        style = (style ?: TextStyle(fontFamily = Inter)).merge(TextStyle(color = color, fontSize = fontSize, fontWeight = fontWeight, textAlign = textAlign)),
        overflow = TextOverflow.Ellipsis,
        maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = minFontSize, maxFontSize = fontSize, stepSize = 0.5.sp),
    )
}

/**
 * A bar of [items] in cells of one width: they share the room equally (each [minCell] to [maxCell]
 * wide, the bar centred), or, when even [minCell] each doesn't fit, keep [minCell] and the bar
 * scrolls sideways. [modifier] is the bar's (its height, fill and corners).
 */
@Composable
fun <T> EqualCellsRow(
    items: List<T>,
    minCell: Dp,
    maxCell: Dp,
    modifier: Modifier = Modifier,
    scroll: ScrollState = rememberScrollState(),
    cell: @Composable (item: T, cellModifier: Modifier) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val n = items.size.coerceAtLeast(1)
        if (maxWidth >= minCell * n) {
            Row(modifier.width(minOf(maxWidth, maxCell * n))) {
                items.forEach { cell(it, Modifier.weight(1f).fillMaxHeight()) }
            }
        } else {
            Row(modifier.horizontalScroll(scroll)) {
                items.forEach { cell(it, Modifier.width(minCell).fillMaxHeight()) }
            }
        }
    }
}
