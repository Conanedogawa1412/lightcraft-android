package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/**
 * Find dust: the sensor's dust spots (small soft dark spots on smooth areas: a sky, a wall) found
 * by the engine (`spot.findDust`) and healed, one undo step per search. Three sensitivities; ✕
 * takes back every spot the tool added.
 */
object DustTool : CustomTool {
    private val levels = listOf(R.string.var_low to 30.0, R.string.var_medium to 50.0, R.string.var_high to 75.0)

    override fun open(vm: AppViewModel, ed: EditorState) {
        ed.toolState = null
    }

    private fun search(vm: AppViewModel, ed: EditorState, sensitivity: Double) {
        ed.toolState = sensitivity
        var n = 0
        vm.toolEdit(after = {
            vm.refreshStack()
            vm.tell(if (n == 0) tr(R.string.msg_no_dust) else trn(R.plurals.dust_found, n, n))
        }) { s -> n = JSONObject(s.execute("spot.findDust", JSONObject().put("sensitivity", sensitivity).toString())).optInt("added") }
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        LazyRow(Modifier.fillMaxWidth().height(44.dp), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            items(levels, key = { it.first }) { (label, v) -> ToolChip(tr(label), on = ed.toolState == v) { search(vm, ed, v) } }
        }
    }
}
