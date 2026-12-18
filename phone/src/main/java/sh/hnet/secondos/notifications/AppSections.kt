package sh.hnet.secondos.notifications

import java.text.Collator

/** An installed app whose notifications can go to the watch (SPEC §4.9): its package and its name as the launcher shows it. */
data class NotifyingApp(val packageName: String, val label: String) {
    /** The name as search compares it. */
    val folded: String = Fold.fold(label)
}

/** An app's row on the page (SPEC §4.9); [lastPosted] is set for an app of "Ostatnie", the time of its last notification. */
data class AppRow(val app: NotifyingApp, val lastPosted: Long? = null)

/**
 * The page's two groups (SPEC §4.9): [recent] – the apps that posted a notification in the last 7 days, newest first;
 * [all] – the rest, A–Z in the locale's order. Each app appears once.
 */
data class AppSections(val recent: List<AppRow>, val all: List<AppRow>) {
    val isEmpty get() = recent.isEmpty() && all.isEmpty()

    /**
     * The rows a typed [query] finds (SPEC §4.9): the name contains it anywhere, whatever the case and the diacritics;
     * the recent ones first, both in their groups' order.
     */
    fun search(query: String): List<AppRow> {
        val folded = Fold.query(query)
        return (recent + all).filter { folded in it.app.folded }
    }

    companion object {
        /**
         * Splits [apps] by [recent] (package → the time of its last notification, [Choices.recent]) as of [now];
         * an entry older than [AppChoices.RECENT_MS] no longer counts.
         */
        fun of(apps: Collection<NotifyingApp>, recent: Map<String, Long>, now: Long, collator: Collator): AppSections {
            val (posted, rest) = apps.distinctBy { it.packageName }
                .map { app -> AppRow(app, recent[app.packageName]?.takeIf { now - it < AppChoices.RECENT_MS }) }
                .partition { it.lastPosted != null }
            val byName = Comparator<AppRow> { a, b -> collator.compare(a.app.label, b.app.label) }.thenBy { it.app.packageName }
            return AppSections(
                recent = posted.sortedWith(compareByDescending<AppRow> { it.lastPosted }.then(byName)),
                all = rest.sortedWith(byName),
            )
        }
    }
}
