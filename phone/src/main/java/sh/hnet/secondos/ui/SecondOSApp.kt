package sh.hnet.secondos.ui

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import kotlinx.coroutines.flow.first
import sh.hnet.secondos.R
import sh.hnet.secondos.SecondOSApplication
import sh.hnet.secondos.about.WhatsNew
import sh.hnet.secondos.link.LinkState
import sh.hnet.secondos.ui.add.CodeScreen
import sh.hnet.secondos.ui.add.PairingRequirements
import sh.hnet.secondos.ui.add.ConnectScreen
import sh.hnet.secondos.ui.add.ScannerScreen
import sh.hnet.secondos.ui.add.WelcomeScreen
import sh.hnet.secondos.ui.add.canScan
import sh.hnet.secondos.ui.components.launchSnackbar
import sh.hnet.secondos.ui.faces.FaceEditScreen
import sh.hnet.secondos.ui.faces.FacesScreen
import sh.hnet.secondos.ui.health.HealthPrivacyScreen
import sh.hnet.secondos.ui.health.HealthScreen
import sh.hnet.secondos.ui.notifications.NotificationAppsScreen
import sh.hnet.secondos.ui.notifications.NotificationsScreen
import sh.hnet.secondos.ui.replies.QuickRepliesScreen
import sh.hnet.secondos.ui.settings.AboutScreen
import sh.hnet.secondos.ui.settings.AppLicenseScreen
import sh.hnet.secondos.ui.settings.BackupScreen
import sh.hnet.secondos.ui.settings.LanguageScreen
import sh.hnet.secondos.ui.settings.ResetScreen
import sh.hnet.secondos.ui.settings.LicensesScreen
import sh.hnet.secondos.ui.settings.SettingsScreen
import sh.hnet.secondos.ui.settings.WhatsNewScreen
import sh.hnet.secondos.ui.watch.WatchChoiceScreen
import sh.hnet.secondos.ui.watch.WatchSettingsPageScreen
import sh.hnet.secondos.ui.watch.WatchScreen
import sh.hnet.secondos.ui.watch.WatchSettingsScreen
import sh.hnet.secondos.ui.watch.WatchTilesScreen

/**
 * One back stack (SPEC §3): without a watch the first run, with one the watch's page as home. Shared axis X
 * between pages, one snackbar host over everything.
 */
@Composable
fun SecondOSApp(startWithWatch: Boolean) {
    val app = LocalContext.current.applicationContext as SecondOSApplication
    val stack = rememberNavBackStack(if (startWithWatch) Screen.Watch else Screen.Welcome)
    val snackbars = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val linkState by app.link.state.collectAsState()

    val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    val open: (Screen) -> Unit = { stack.add(it) }

    /** Replaces the whole stack with one page. */
    fun reset(to: Screen) {
        stack.clear()
        stack.add(to)
    }

    // After an update, once: "Updated to x.y.z" with What's new (as the family's)
    val updatedTo = stringResource(R.string.whats_new_updated_snackbar)
    val whatsNew = stringResource(R.string.whats_new_title)
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(Unit) {
        val version = WhatsNew.takeUpdateNotice(appContext) ?: return@LaunchedEffect
        if (snackbars.showSnackbar(updatedTo.format(version), actionLabel = whatsNew, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
            while (stack.size > 1) stack.removeAt(stack.lastIndex)
            stack.add(Screen.Settings)
            stack.add(Screen.About)
            stack.add(Screen.WhatsNew)
        }
    }

    // The watch forgotten from outside the app (the system's settings): back to the first run
    LaunchedEffect(linkState) {
        if (linkState == LinkState.NoWatch && stack.lastOrNull() !in ADDING) {
            if (app.store.watch.first() == null) reset(Screen.Welcome)
        }
    }

    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val fastEffects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val shift = { width: Int -> width / 10 }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Box(Modifier.fillMaxSize()) {
            NavDisplay(
                backStack = stack,
                onBack = back,
                transitionSpec = {
                    (slideInHorizontally(spatial) { shift(it) } + fadeIn(effects)) togetherWith (slideOutHorizontally(spatial) { -shift(it) } + fadeOut(fastEffects))
                },
                popTransitionSpec = {
                    (slideInHorizontally(spatial) { -shift(it) } + fadeIn(effects)) togetherWith (slideOutHorizontally(spatial) { shift(it) } + fadeOut(fastEffects))
                },
                predictivePopTransitionSpec = {
                    (slideInHorizontally(spatial) { -shift(it) } + fadeIn(effects)) togetherWith (slideOutHorizontally(spatial) { shift(it) } + fadeOut(fastEffects))
                },
                entryProvider = entryProvider<NavKey> {
                    entry<Screen.Welcome> { WelcomeScreen(onAdd = { open(Screen.Scan) }, onAddByCode = { open(Screen.Code) }) }
                    entry<Screen.Scan> {
                        // Bluetooth and location before a code is scanned (owner, 17 Dec 2026)
                        PairingRequirements(onBack = back) {
                            ScannerScreen(
                                onBack = back,
                                onTypeCode = { open(Screen.Code) },
                                onScanned = { open(Screen.Connect) },
                                snackbars = snackbars,
                            )
                        }
                    }
                    entry<Screen.Code> { PairingRequirements(onBack = back) { CodeScreen(onBack = back, onSubmitted = { open(Screen.Connect) }) } }
                    entry<Screen.Connect> {
                        ConnectScreen(
                            onClose = {
                                app.pairing.cancel()
                                // Back to where the code came from, the scanner or the code's page
                                back()
                            },
                            onDone = { reset(Screen.Watch) },
                            onRetypeCode = back,
                            onScanAgain = {
                                app.pairing.cancel()
                                stack.removeAll { it == Screen.Connect || it == Screen.Code }
                                if (stack.lastOrNull() != Screen.Scan) stack.add(Screen.Scan)
                            },
                            onLeave = {
                                app.pairing.cancel()
                                stack.removeAll { it in ADDING }
                                if (stack.isEmpty()) stack.add(Screen.Welcome)
                            },
                        )
                    }
                    entry<Screen.Watch> {
                        WatchScreen(
                            onOpenSettings = { open(Screen.Settings) },
                            onOpenNotifications = { open(Screen.Notifications) },
                            onOpenReplies = { open(Screen.Replies) },
                            onOpenFaces = { open(Screen.Faces) },
                            onOpenHealth = { open(Screen.Health) },
                            onOpenWatchSettings = { open(Screen.WatchSettings) },
                            onForgotten = { message -> reset(Screen.Welcome); scope.launchSnackbar(snackbars, message) },
                            onAddAgain = { reset(Screen.Welcome); open(if (canScan(app)) Screen.Scan else Screen.Code) },
                        )
                    }
                    entry<Screen.Settings> {
                        SettingsScreen(
                            onBack = back,
                            onOpenLanguage = { open(Screen.Language) },
                            onOpenBackup = { open(Screen.Backup) },
                            onOpenReset = { open(Screen.Reset) },
                            onOpenAbout = { open(Screen.About) },
                        )
                    }
                    entry<Screen.Notifications> { NotificationsScreen(onBack = back, onOpenApps = { open(Screen.NotificationApps) }) }
                    entry<Screen.NotificationApps> { NotificationAppsScreen(onBack = back) }
                    entry<Screen.Replies> { QuickRepliesScreen(onBack = back, snackbars = snackbars, messageScope = scope) }
                    entry<Screen.Health> { HealthScreen(onBack = back, onOpenPrivacy = { open(Screen.HealthPrivacy) }, snackbars = snackbars, messageScope = scope) }
                    entry<Screen.HealthPrivacy> { HealthPrivacyScreen(onBack = back) }
                    // Once: a second tap as the editor opens must not open another over it
                    entry<Screen.Faces> { FacesScreen(onBack = back, onEdit = { if (stack.lastOrNull() == Screen.Faces) open(Screen.FaceEdit(it)) }, snackbars = snackbars, messageScope = scope) }
                    // Back only from this page: it also leaves by itself, when its face is gone or no longer the one on the watch
                    entry<Screen.FaceEdit> { key -> FaceEditScreen(key.id, onBack = { if (stack.lastOrNull() == key) back() }, snackbars = snackbars, messageScope = scope) }
                    entry<Screen.WatchSettings> { WatchSettingsScreen(onBack = back, onOpen = { open(Screen.WatchSettingsPage(it)) }) }
                    entry<Screen.WatchSettingsPage> { key -> WatchSettingsPageScreen(key.page, onBack = back, onOpenChoice = { open(Screen.WatchChoice(it)) }, onOpenTiles = { open(Screen.WatchTiles) }, snackbars = snackbars, messageScope = scope) }
                    // Back only from this page: a second tap while it leaves must not take the page under it away too (review)
                    entry<Screen.WatchChoice> { key -> WatchChoiceScreen(key.key, onBack = { if (stack.lastOrNull() == key) back() }) }
                    entry<Screen.WatchTiles> { WatchTilesScreen(onBack = back) }
                    entry<Screen.Language> { LanguageScreen(onBack = back) }
                    entry<Screen.Backup> { BackupScreen(onBack = back, snackbars = snackbars, messageScope = scope) }
                    entry<Screen.Reset> { ResetScreen(onBack = back) }
                    entry<Screen.About> {
                        AboutScreen(onBack = back, onOpenWhatsNew = { open(Screen.WhatsNew) }, onOpenLicense = { open(Screen.AppLicense) }, onOpenLicenses = { open(Screen.Licenses) })
                    }
                    entry<Screen.WhatsNew> { WhatsNewScreen(onBack = back) }
                    entry<Screen.AppLicense> { AppLicenseScreen(onBack = back) }
                    entry<Screen.Licenses> { LicensesScreen(onBack = back) }
                },
            )
            // One host for every page, above the system's navigation area; over the adding pages' pinned button (88 dp,
            // as the family's over FormPage), elsewhere at the bottom as News's
            // and over the quick replies' main action, as News's over its lists'
            val pinned = stack.lastOrNull().let { it in ADDING || it == Screen.Replies }
            SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = if (pinned) 88.dp else 0.dp)) { data ->
                Snackbar(data, shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.padding(horizontal = 12.dp))
            }
        }
    }
}

/** The pages of adding a watch. */
private val ADDING = setOf(Screen.Welcome, Screen.Scan, Screen.Code, Screen.Connect)
