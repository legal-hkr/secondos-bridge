package sh.hnet.watch.bridge

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.net.toUri
import androidx.core.os.BundleCompat
import sh.hnet.secondos.protocol.wire.BlobAssembler
import sh.hnet.secondos.protocol.wire.BlobLimits
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.WatchFace

/**
 * The watch's faces, kept by the launcher, through its provider behind the signature permission
 * `sh.hnet.watch.permission.FACES` (LOGIKA-5 §8): the bridge passes them to the phone and the phone's choices back.
 * The provider's contract, `call` only:
 *
 * - `get`: every face installed, a bundle each in `faces` – `id`, `name`, `picture` (its picture's hash), `visible`
 *   (in the watch's picker), `editable`, `failed` (it didn't start when last chosen), `system` (the system's own
 *   face) –, the id of the `current` face and its `phase` (`running`, `starting`, `failed`);
 * - `set`, a face's id as the argument: that face becomes the current one;
 * - `visible`, a face's id as the argument: shown in the picker or not (`visible` in the extras);
 * - `picture`, a hash as the argument: the picture, as `bytes`.
 *
 * A change is told on [uri]. Used on the bridge's options thread.
 */
class FacesClient(private val context: Context) {
    val uri: Uri = "content://$AUTHORITY/".toUri()

    /** The pictures the faces last read named, and those of the reading before (the phone may still ask for one): only these are asked of the launcher. */
    private var pictures = emptySet<String>()
    private var picturesBefore = emptySet<String>()

    /** The faces as the phone gets them; null when the launcher has nothing to say now (the watch not unlocked since it started). */
    fun get(): FacesState? = try {
        // An answer without the faces is no answer (review)
        context.contentResolver.call(uri, "get", null, null)?.takeIf { it.containsKey("faces") }?.let { bundle ->
            val named = HashSet<String>()
            val faces = BundleCompat.getParcelableArrayList(bundle, "faces", Bundle::class.java).orEmpty().asSequence()
                .mapNotNull { face ->
                    val id = face.getString("id")?.takeIf { it.isNotEmpty() && it.length <= FaceLimits.TEXT } ?: return@mapNotNull null
                    WatchFace(
                        id = id,
                        name = face.getString("name").orEmpty().take(FaceLimits.TEXT),
                        pictureHash = face.getString("picture")?.takeIf { HASH.matches(it) },
                        visible = face.getBoolean("visible", true),
                        editable = face.getBoolean("editable", false),
                        failed = face.getBoolean("failed", false),
                        system = face.getBoolean("system", false),
                    )
                }
                .distinctBy { it.id }
                .take(FaceLimits.FACES)
                .toList()
            faces.mapNotNullTo(named) { it.pictureHash }
            if (named != pictures) {
                picturesBefore = pictures
                pictures = named
            }
            val phase = when (bundle.getString("phase")) {
                "running" -> FacePhase.RUNNING
                "starting" -> FacePhase.STARTING
                "failed" -> FacePhase.FAILED
                else -> FacePhase.UNKNOWN
            }
            // The current face is one of the faces, or none is (it is gone, and the watch draws its own in its place)
            FacesState(faces, current = bundle.getString("current")?.takeIf { current -> faces.any { it.id == current } }.orEmpty(), phase = phase.code)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Faces not read: ${e.javaClass.simpleName}")
        null
    }

    /** The phone's choice of the current face, to the launcher: it takes a face it has. */
    fun set(id: String) = call("set", id, null)

    fun setVisible(id: String, visible: Boolean) = call("visible", id, Bundle().apply { putBoolean("visible", visible) })

    /** The faces last read, or those before them, named a picture by this [hash]. */
    fun names(hash: String) = hash in pictures || hash in picturesBefore

    /** A face's picture by its [hash], when the faces named it and the launcher has it now; a picture is what its name says or it isn't given. */
    fun blob(hash: String): ByteArray? {
        if (!names(hash)) return null
        return try {
            context.contentResolver.call(uri, "picture", hash, null)?.getByteArray("bytes")?.takeIf { it.size <= BlobLimits.MAX && BlobAssembler.hash(it) == hash }
        } catch (e: Exception) {
            Log.w(TAG, "Face picture not read: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun call(method: String, id: String, extras: Bundle?) {
        // No face has such an id: not cut to one that another face may have (review)
        if (id.isEmpty() || id.length > FaceLimits.TEXT) return
        try {
            context.contentResolver.call(uri, method, id, extras)
        } catch (e: Exception) {
            Log.w(TAG, "Faces: $method not done: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "FacesClient"
        const val AUTHORITY = "sh.hnet.watch.launcher.faces"
        val HASH = Regex("[0-9a-f]{64}")
    }
}
