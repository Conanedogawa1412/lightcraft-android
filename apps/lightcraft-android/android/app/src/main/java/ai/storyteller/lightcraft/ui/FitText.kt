package ai.storyteller.lightcraft.ui

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * A label that keeps to its cell: one line, its size stepping down from [fontSize] to [minFontSize]
 * when the words are wider than the cell (French names are often longer than English ones), then
 * cut with "…" rather than running over its neighbours. Centred by default, as a tool's name.
 */
@Composable
fun FitText(
    text: String,
    color: Color,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
    minFontSize: TextUnit = 8.sp,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign = TextAlign.Center,
) {
    Text(
        text,
        modifier = modifier,
        color = color,
        fontFamily = Inter,
        fontWeight = fontWeight,
        textAlign = textAlign,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        autoSize = TextAutoSize.StepBased(minFontSize = minFontSize, maxFontSize = fontSize, stepSize = 0.5.sp),
    )
}
