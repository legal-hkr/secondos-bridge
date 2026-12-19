@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package sh.hnet.secondos.ui.faces

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.link.LinkState

/** What a face's picture carries on its edge, at the bottom end. */
enum class FaceBadge { NONE, CURRENT, FAILED, BUSY }

/**
 * A watch face's picture (faces SPEC §3.1, one of the two custom parts): the watch's picture as it is, clipped to a
 * circle – content, never tinted –, with a thin rim that sets it off the page, a placeholder circle until it comes,
 * then fading in. [ring]: the current face among the others. The picture named by [hash] is asked of the watch when it isn't here; while a face's new picture
 * is on its way the one before it stays. Give each face its own place in the composition (a key): the picture
 * remembered is that face's.
 *
 * @param outline What the picture lies on: a badge keeps a rim of it
 * @param onClick The picture itself is a button, named [description]: the tap is the circle's, so the badge on its edge isn't cut
 */
@Composable
fun FacePicture(
    hash: String?,
    size: Dp,
    modifier: Modifier = Modifier,
    ring: Boolean = false,
    badge: FaceBadge = FaceBadge.NONE,
    outline: Color = MaterialTheme.colorScheme.surface,
    onClick: (() -> Unit)? = null,
    description: String? = null,
) = FacePicture(rememberFaceImage(hash), size, modifier, ring, badge, outline, onClick, description)

/** A face's picture already here ([image]; null: the placeholder), as the other [FacePicture] draws it. */
@Composable
fun FacePicture(
    image: ImageBitmap?,
    size: Dp,
    modifier: Modifier = Modifier,
    ring: Boolean = false,
    badge: FaceBadge = FaceBadge.NONE,
    outline: Color = MaterialTheme.colorScheme.surface,
    onClick: (() -> Unit)? = null,
    description: String? = null,
) {
    val ringColor = MaterialTheme.colorScheme.primary
    Box(modifier.size(size)) {
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    // Outside the picture, a gap of the page from it: drawn beyond the bounds, so the faces stay in line
                    if (ring) drawCircle(ringColor, radius = this.size.minDimension / 2 + RING_GAP.toPx() + RING.toPx() / 2, style = Stroke(RING.toPx()))
                }
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                // A thin rim, a little lighter than the page in the dark theme and darker in the light one: a black face
                // doesn't melt into a dark page (owner, 19 Dec 2026)
                .border(RIM, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                .then(
                    if (onClick != null) {
                        Modifier.clickable(role = Role.Button, onClick = onClick).semantics { description?.let { contentDescription = it } }
                    } else {
                        Modifier
                    },
                ),
        ) {
            Crossfade(image, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()) { shown ->
                if (shown != null) Image(shown, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }
        when (badge) {
            FaceBadge.NONE -> Unit
            FaceBadge.BUSY -> {
                val inset = edgeInset(size, BUSY)
                ContainedLoadingIndicator(Modifier.align(Alignment.BottomEnd).offset(x = -inset, y = -inset).size(BUSY))
            }
            FaceBadge.CURRENT, FaceBadge.FAILED -> {
                val failed = badge == FaceBadge.FAILED
                val inset = edgeInset(size, BADGE + BADGE_OUTLINE * 2)
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = -inset, y = -inset)
                        .size(BADGE + BADGE_OUTLINE * 2)
                        .background(outline, CircleShape)
                        .padding(BADGE_OUTLINE)
                        .background(if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(if (failed) R.drawable.ic_error else R.drawable.ic_check),
                        contentDescription = null,
                        tint = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/**
 * How far in from the bottom end a badge [badge] across stands, for its middle to lie on the edge of a circle
 * [picture] across: the circle's edge at 45° is 1 − 1/√2 of the radius in from the corner of its square.
 */
private fun edgeInset(picture: Dp, badge: Dp): Dp = picture * 0.1464f - badge / 2

/**
 * The picture named [hash], asked of the watch when it isn't here; the one shown before stays until it comes, and
 * goes with [hash] – no picture named, none shown.
 */
@Composable
fun rememberFaceImage(hash: String?): ImageBitmap? {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val pictures = app.link.pictures
    val arrivals by app.link.blobs.arrivals.collectAsState()
    val state by app.link.state.collectAsState()
    var shown by remember { mutableStateOf(hash?.let(pictures::cached)) }
    LaunchedEffect(hash, arrivals, state) {
        if (hash == null) {
            shown = null
            return@LaunchedEffect
        }
        val image = pictures.decode(hash)
        if (image != null) shown = image else if (state == LinkState.Connected) app.link.blobs.want(hash)
    }
    return shown
}

private val RIM = 1.dp
private val RING = 3.dp
private val RING_GAP = 3.dp
private val BADGE = 28.dp
private val BADGE_OUTLINE = 3.dp
private val BUSY = 40.dp
