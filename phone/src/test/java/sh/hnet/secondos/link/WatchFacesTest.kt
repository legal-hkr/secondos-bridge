package sh.hnet.secondos.link

import org.junit.Assert.assertEquals
import org.junit.Test
import sh.hnet.secondos.protocol.wire.FaceLimits
import sh.hnet.secondos.protocol.wire.FacePhase
import sh.hnet.secondos.protocol.wire.FacesState
import sh.hnet.secondos.protocol.wire.WatchFace

class WatchFacesTest {
    private val hash = "ab".repeat(32)

    @Test fun aStateAsItShouldBeIsKeptAsItIs() {
        val state = FacesState(listOf(WatchFace("a/.A", "A", hash, visible = false, editable = true), WatchFace("own", "SecondOS")), current = "own", phase = FacePhase.RUNNING.code)
        assertEquals(state, state.checked())
    }

    @Test fun aFaceIsThereOnceAndByAnId() {
        val state = FacesState(listOf(WatchFace("a", "first"), WatchFace("", "nameless"), WatchFace("a", "second"), WatchFace("x".repeat(FaceLimits.TEXT + 1), "long")))
        assertEquals(listOf(WatchFace("a", "first")), state.checked().faces)
    }

    @Test fun textsAndPicturesAreHeldToTheirForm() {
        val state = FacesState(listOf(WatchFace("a", "n".repeat(500), pictureHash = "not a hash"), WatchFace("b", "B", pictureHash = hash)), current = "b")
        val checked = state.checked()
        assertEquals(FaceLimits.TEXT, checked.faces[0].name.length)
        assertEquals(null, checked.faces[0].pictureHash)
        assertEquals(hash, checked.faces[1].pictureHash)
        assertEquals("b", checked.current)
    }

    @Test fun theCurrentFaceIsOneOfTheFacesOrNone() {
        val faces = listOf(WatchFace("a"), WatchFace("b"))
        // A face that is gone while it was the current one, an id that is none, an id cut from a longer one
        assertEquals("", FacesState(faces, current = "gone", phase = FacePhase.FAILED.code).checked().current)
        assertEquals("", FacesState(faces, current = "c".repeat(500)).checked().current)
        assertEquals("", FacesState(listOf(WatchFace("x".repeat(FaceLimits.TEXT + 1))), current = "x".repeat(FaceLimits.TEXT + 1)).checked().current)
        assertEquals(FacePhase.FAILED, FacesState(faces, current = "gone", phase = FacePhase.FAILED.code).checked().facePhase)
    }

    @Test fun aChoiceEndsWithTheWatchsWord() {
        val faces = listOf(WatchFace("a"), WatchFace("b"))
        fun heard(current: String, phase: FacePhase, answered: Int, fresh: Boolean = true) = WatchFaces(FacesState(faces, current, phase.code, answered), fresh)
        // The second choice of the session: not answered yet, whatever the watch says meanwhile for a reason of its own
        assertEquals(FaceChoice.WAITING, heard("a", FacePhase.RUNNING, answered = 1).choice("b", request = 2))
        assertEquals(FaceChoice.WAITING, heard("b", FacePhase.RUNNING, answered = 1).choice("b", request = 2))
        // The answer names the face as it starts, then the watch says how it ended
        assertEquals(FaceChoice.WAITING, heard("b", FacePhase.STARTING, answered = 2).choice("b", request = 2))
        assertEquals(FaceChoice.DONE, heard("b", FacePhase.RUNNING, answered = 2).choice("b", request = 2))
        assertEquals(FaceChoice.FAILED, heard("b", FacePhase.FAILED, answered = 2).choice("b", request = 2))
        // The answer names the face the watch had: the choice wasn't taken (the face is gone); a later choice answered counts too
        assertEquals(FaceChoice.NOT_TAKEN, heard("a", FacePhase.RUNNING, answered = 2).choice("b", request = 2))
        assertEquals(FaceChoice.DONE, heard("b", FacePhase.RUNNING, answered = 3).choice("b", request = 2))
        // What was last known before the session ended answers nothing
        assertEquals(FaceChoice.WAITING, heard("b", FacePhase.RUNNING, answered = 2, fresh = false).choice("b", request = 2))
    }

    @Test fun theCountOfAnswersIsNeverBelowNone() {
        assertEquals(0, FacesState(answered = -5).checked().answered)
        assertEquals(7, FacesState(answered = 7).checked().answered)
    }
}
