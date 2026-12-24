package sh.hnet.secondos.link

import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FacesState

/**
 * The watch's faces as it last reported them (LOGIKA-5 §8) – kept on the watch, never stored here. [fresh]: the
 * report was of the session that is up now; after a session ended, or before the watch spoke in a new one, they are
 * the last known ones.
 */
data class WatchFaces(val state: FacesState, val fresh: Boolean)

/** How a choice of the current face stands, by what the watch reported since it was made. */
enum class FaceChoice { WAITING, DONE, FAILED, NOT_TAKEN }

/**
 * Where the choice of the face [id] stands, sent as this session's [request] among the choices: the watch counts
 * the choices it took ([FacesState.answered]), so the state that answers this one – naming the chosen face, or the
 * faces as they were when the choice wasn't taken – is told from one the watch sent meanwhile for a reason of its
 * own (review). After the answer the watch tells of the face starting and of its end.
 */
fun WatchFaces.choice(id: String, request: Int): FaceChoice = when {
    !fresh || state.answered < request -> FaceChoice.WAITING
    state.current != id -> FaceChoice.NOT_TAKEN
    state.facePhase == FacePhase.STARTING -> FaceChoice.WAITING
    state.facePhase == FacePhase.FAILED -> FaceChoice.FAILED
    else -> FaceChoice.DONE
}


/**
 * A state as the watch sent it, held to what a state may be: no more faces than [FaceLimits.FACES], each id once
 * (a face is known by it) and no longer than an id is, names no longer than a row shows, a picture named by a hash
 * or not at all, the current face one of the faces or none.
 */
internal fun FacesState.checked(): FacesState {
    val kept = faces.asSequence()
        .filter { it.id.isNotEmpty() && it.id.length <= FaceLimits.TEXT }
        .distinctBy { it.id }
        .take(FaceLimits.FACES)
        .map { it.copy(name = it.name.take(FaceLimits.TEXT), pictureHash = it.pictureHash?.takeIf { hash -> BlobAssembler.isHash(hash) }) }
        .toList()
    return copy(faces = kept, current = current.takeIf { id -> kept.any { it.id == id } }.orEmpty(), answered = answered.coerceAtLeast(0))
}
