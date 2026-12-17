package sh.hnet.secondos

/**
 * The SecondOS releases this build of the app was made with, for the version messages (SPEC §4.6): the protocol says
 * whether two sides agree; these say which release to update to. Set at every release.
 */
object Compatibility {
    /** The oldest SecondOS this app connects to. */
    const val MIN_SECONDOS = "0.2"

    /** The newest SecondOS known when this app was released. */
    const val MAX_SECONDOS = "0.2"
}
