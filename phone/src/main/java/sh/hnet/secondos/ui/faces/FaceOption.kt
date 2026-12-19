package sh.hnet.secondos.ui.faces

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * One option of a face's setting (faces SPEC §3.2, the second of the two custom parts): a circle with [content] –
 * the face as it would look, the face's own icon for the option, or nothing – and the option's [name] under it, two
 * lines (the whole of it is what a screen reader says). [chosen] has a ring. One of a `selectableGroup`.
 */
@Composable
fun FaceOption(name: String, chosen: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val ring = MaterialTheme.colorScheme.primary
    Column(
        modifier
            .width(76.dp)
            .clip(MaterialTheme.shapes.medium)
            .selectable(selected = chosen, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            // Room for the ring around the circle
            .padding(top = 6.dp, bottom = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(64.dp)
                .drawBehind { if (chosen) drawCircle(ring, radius = size.minDimension / 2 + 2.dp.toPx() + 1.5.dp.toPx(), style = Stroke(3.dp.toPx())) }
                .background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
        Spacer(Modifier.height(8.dp))
        Text(
            name,
            style = MaterialTheme.typography.labelMedium,
            color = if (chosen) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            // Always two lines' room: a strip of names of one and of two lines keeps one height
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
