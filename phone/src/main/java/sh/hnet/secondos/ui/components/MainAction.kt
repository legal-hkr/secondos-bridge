package sh.hnet.secondos.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/** The room a list keeps under its last row for the main action over it. */
val MAIN_ACTION_CLEARANCE = 88.dp

/** Where a screen's main action stands: centred at the bottom, over the system's navigation bar, 16 dp from the edges (as News's; the snackbar shows above it, so nothing rises). */
fun Modifier.mainActionPlace(): Modifier = navigationBarsPadding().padding(16.dp)

/**
 * A screen's main action as a pill centred at the bottom with its icon and its words (the family's, from News: the owner, 1 Dec 2026; decisions-m3 item 9): M3's extended FAB in its full shape, always expanded, on primaryContainer. The caller aligns it (`Alignment.BottomCenter` with [mainActionPlace]) and keeps [MAIN_ACTION_CLEARANCE] under its list's last row.
 */
@Composable
fun MainActionButton(@DrawableRes icon: Int, text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ExtendedFloatingActionButton(
        onClick = onClick,
        icon = { Icon(painterResource(icon), contentDescription = null) },
        text = { Text(text) },
        shape = CircleShape,
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        modifier = modifier,
    )
}
