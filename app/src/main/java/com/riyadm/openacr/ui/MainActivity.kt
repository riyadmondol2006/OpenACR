package com.riyadm.openacr.ui

import com.riyadm.openacr.R
import android.view.ViewGroup
import android.os.Build
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.TextAutoSize
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.riyadm.openacr.Graph
import com.riyadm.openacr.Keeper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

private const val DICTATE = "com.riyadm.openacr.ui.Dictate"

/** Where work and messages of a screen live on after the screen was left. */
val LocalMainScope = staticCompositionLocalOf<CoroutineScope> { error("no scope") }

class MainActivity : FragmentActivity() {
    private val route = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) take(intent)
        setContent {
            OpenAcrTheme {
                // The icons of the system follow the theme of the app, which can differ from the phone's.
                val dark = voices.dark
                LaunchedEffect(dark) {
                    val scrim = SystemBarStyle.auto(android.graphics.Color.argb(0xe6, 0xFF, 0xFF, 0xFF), android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)) { dark }
                    enableEdgeToEdge(SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark }, scrim)
                }
                val pin by Graph.prefs.pin.state()
                LaunchedEffect(pin) { if (pin.isEmpty()) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                val onboarded by Graph.prefs.onboarded.state()
                val open by Lock.open.collectAsStateWithLifecycle()
                // Unlocking brings back the screen that was open before.
                val keep = rememberSaveableStateHolder()
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    if (!onboarded) Onboarding { Graph.prefs.onboarded.value = true; Graph.keeper.check(); Graph.keeper.schedule(); Graph.prefs.auditedUntil.value = System.currentTimeMillis() }
                    else if (pin.isNotEmpty() && !open) LockScreen()
                    else keep.SaveableStateProvider("main") {
                        val r by route.collectAsStateWithLifecycle()
                        Main(r) { route.value = null }
                    }
                }
            }
        }
        // Before Android 9 the first field on a screen gets the focus, and the keyboard would open every time.
        if (Build.VERSION.SDK_INT < 28) findViewById<ViewGroup>(android.R.id.content).run { isFocusableInTouchMode = true; descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS; requestFocus() }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); take(intent) }

    private fun take(i: Intent?) {
        // Android delivers the old intent again when the app is reopened from the list of recent apps.
        if (i == null || i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (i.component?.className == DICTATE) { route.value = "dictate"; return }
        if (i.action == "android.service.quicksettings.action.QS_TILE_PREFERENCES") { route.value = "settings"; return }
        // The activity is exported, so another app could send a route. Only known ones are followed, and none of them changes anything.
        val r = runCatching { i.getStringExtra("route") }.getOrNull() ?: return
        if (r in setOf("health", "about", "playing", "settings", "s/backup") || r.matches(Regex("recording/\\d{1,18}"))) route.value = r
    }

    /** Every way of opening another app from here passes through this, also file pickers and the browser for signing in. */
    @Deprecated("Deprecated in Java")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) { Lock.leaving(); @Suppress("DEPRECATION") super.startActivityForResult(intent, requestCode, options) }

    override fun onStart() { super.onStart(); Lock.onStart(); if (Graph.prefs.onboarded.value) Graph.keeper.check() }
    override fun onStop() { super.onStop(); if (!isChangingConfigurations) { Lock.onStop(); Graph.player.left() } }
}

/** Whether the app is unlocked at the moment. */
object Lock {
    val open = MutableStateFlow(false)
    private var leftAt = 0L
    private var ownWay = 0L

    /** The app itself is opening a picker or a browser. Coming back from there within three minutes needs no PIN. */
    fun leaving() { ownWay = SystemClock.elapsedRealtime() }
    fun onStart() {
        val away = SystemClock.elapsedRealtime() - leftAt
        val allowed = maxOf(Graph.prefs.lockAfter.value * 1000L, if (ownWay > 0) 180_000L else 0L)
        if (open.value && leftAt > 0 && away > allowed) open.value = false
        ownWay = 0
        leftAt = 0
    }
    fun onStop() { leftAt = SystemClock.elapsedRealtime(); if (leftAt - ownWay > 5000) ownWay = 0 }
}

private enum class Tab(val route: String) { LIBRARY("library"), PEOPLE("people"), HEALTH("health"), SETTINGS("settings") }

@Composable
private fun Tab.label() = when (this) { Tab.LIBRARY -> stringResource(R.string.t_recordings); Tab.PEOPLE -> stringResource(R.string.t_people); Tab.HEALTH -> stringResource(R.string.t_health); Tab.SETTINGS -> stringResource(R.string.t_settings) }
private val Tab.icon get() = when (this) { Tab.LIBRARY -> Icons.AutoMirrored.Rounded.List; Tab.PEOPLE -> Icons.Rounded.Group; Tab.HEALTH -> Icons.Rounded.MonitorHeart; Tab.SETTINGS -> Icons.Rounded.Settings }

@Composable
private fun TabLabel(t: Tab) = Text(t.label(), maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(8.sp, MaterialTheme.typography.labelMedium.fontSize, 0.5.sp))

@Composable
private fun TabIcon(t: Tab) {
    val checks by Graph.keeper.checks.collectAsStateWithLifecycle()
    val bad = t == Tab.HEALTH && checks.any { it.level == Keeper.Level.PROBLEM }
    BadgedBox({ if (bad) Badge() }) { Icon(t.icon, t.label()) }
}

@Composable
private fun Main(route: String?, taken: () -> Unit) {
    val nav = rememberNavController()
    val snack = remember { SnackbarHostState() }
    val conf = LocalConfiguration.current
    // Also on phones lying on their side, where a bar at the bottom would take too much height.
    val flat = conf.screenHeightDp < 480 && conf.screenWidthDp > conf.screenHeightDp
    val wide = conf.screenWidthDp >= 600 || flat
    val twoPane = conf.screenWidthDp >= 840
    var picked by rememberSaveable { mutableLongStateOf(0L) }
    val at by nav.currentBackStackEntryAsState()
    val here = at?.destination?.route
    val tab = Tab.entries.firstOrNull { it.route == here }
    fun openRecording(id: Long) { if (twoPane && here == Tab.LIBRARY.route) picked = id else nav.navigate("recording/$id") { launchSingleTop = true } }

    LaunchedEffect(route) {
        if (route == null) return@LaunchedEffect
        fun recording(id: Long) { if (twoPane) picked = id else nav.navigate("recording/$id") { launchSingleTop = true } }
        // Whatever was open before must not hide behind a tab.
        nav.popBackStack(Tab.LIBRARY.route, false)
        when (route) {
            "dictate" -> Graph.director.dictate()
            "playing" -> Graph.player.state.value.id.takeIf { it > 0 }?.let(::recording)
            "health" -> nav.top(Tab.HEALTH)
            "settings" -> nav.top(Tab.SETTINGS)
            else -> if (route.startsWith("recording/")) recording(route.substringAfter('/').toLong()) else { nav.top(Tab.SETTINGS); nav.navigate(route) { launchSingleTop = true } }
        }
        taken()
    }

    CompositionLocalProvider(LocalSnack provides snack, LocalMainScope provides rememberCoroutineScope()) {
        Row(Modifier.fillMaxSize()) {
            val rail = wide && (tab != null || twoPane)
            if (wide) AnimatedVisibility(rail) {
                NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                    for (t in Tab.entries) NavigationRailItem(tab == t, { nav.top(t) }, { TabIcon(t) }, label = if (flat) null else ({ TabLabel(t) }))
                }
            }
            Column(Modifier.weight(1f)) {
                val bar = !wide && tab != null
                // The bars at the edges have their own padding. What lies next to them must not add it again.
                Box(Modifier.weight(1f).let { if (bar) it.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) else if (rail) it.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else it }) { Screens(nav, twoPane, picked, ::openRecording) { picked = 0 } }
                if (!wide) AnimatedVisibility(tab != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                        for (t in Tab.entries) NavigationBarItem(tab == t, { nav.top(t) }, { TabIcon(t) }, label = { TabLabel(t) })
                    }
                }
            }
        }
    }
}

private fun NavHostController.top(t: Tab) = navigate(t.route) { popUpTo(Tab.LIBRARY.route) { saveState = true }; launchSingleTop = true; restoreState = true }

@Composable
private fun Screens(nav: NavHostController, twoPane: Boolean, picked: Long, open: (Long) -> Unit, unpick: () -> Unit) {
    val go: (String) -> Unit = { nav.navigate(it) { launchSingleTop = true } }
    val back: () -> Unit = { nav.popBackStack() }
    val tabs = Tab.entries.map { it.route }.toSet()
    NavHost(
        nav, Tab.LIBRARY.route,
        enterTransition = { if (targetState.destination.route in tabs) fadeIn(tween(140)) else slideInHorizontally(tween(260)) { it / 8 } + fadeIn(tween(200)) },
        exitTransition = { fadeOut(tween(110)) }, popEnterTransition = { fadeIn(tween(160)) },
        popExitTransition = { if (initialState.destination.route in tabs) fadeOut(tween(110)) else slideOutHorizontally(tween(220)) { it / 8 } + fadeOut(tween(160)) },
    ) {
        composable(Tab.LIBRARY.route) {
            if (twoPane) Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(400.dp).fillMaxHeight()) { LibraryScreen(open, go, picked) }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(Modifier.weight(1f)) { if (picked > 0) DetailScreen(picked, null, go, unpick) else Empty(Icons.AutoMirrored.Rounded.List, stringResource(R.string.t_nothing_selected), stringResource(R.string.t_choose_a_recording_to_listen_to), Modifier.fillMaxWidth().padding(top = 120.dp)) }
            } else LibraryScreen(open, go, 0)
        }
        composable(Tab.PEOPLE.route) { PeopleScreen(go) }
        composable(Tab.HEALTH.route) { HealthScreen(go) }
        composable(Tab.SETTINGS.route) { SettingsScreen(go) }
        composable("recording/{id}", listOf(navArgument("id") { type = NavType.LongType })) { DetailScreen(it.arguments!!.getLong("id"), back, go, back) }
        composable("person?key={key}&name={name}", listOf(navArgument("key") { nullable = true }, navArgument("name") { nullable = true })) { PersonScreen(it.arguments?.getString("key"), it.arguments?.getString("name"), back, open, go) }
        composable("trash") { TrashScreen(back, open) }
        composable("map") { MapScreen(back, open) }
        composable("rules") { RulesScreen(back) }
        composable("s/recording") { RecordingSettings(back, go) }
        composable("s/sound") { SoundSettings(back) }
        composable("s/apps") { AppsSettings(back) }
        composable("s/controls") { ControlSettings(back) }
        composable("s/storage") { StorageSettings(back, go) }
        composable("s/backup") { BackupScreen(back) }
        composable("s/speech") { SpeechSettings(back) }
        composable("s/look") { LookSettings(back) }
        composable("s/privacy") { PrivacySettings(back) }
        composable("engine") { EngineScreen(back) }
        composable("about") { AboutScreen(back, go) }
        composable("licences") { LicencesScreen(back) }
    }
}
