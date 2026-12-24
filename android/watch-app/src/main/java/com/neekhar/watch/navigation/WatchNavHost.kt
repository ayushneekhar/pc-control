package com.neekhar.watch.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.TabularNumStyle
import com.neekhar.pccontrol.core.ui.AdaptiveLayoutMetrics
import com.neekhar.pccontrol.core.ui.LocalPcReducedMotion
import com.neekhar.pccontrol.core.ui.LocalPcWindowInfo
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.animatePcHoverColor
import com.neekhar.pccontrol.core.ui.isSystemReducedMotion
import com.neekhar.pccontrol.core.ui.pcPointerHand
import com.neekhar.pccontrol.core.ui.pcPressScale
import com.neekhar.pccontrol.core.ui.rememberPcWindowInfo
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import com.neekhar.pccontrol.feature.auth.AuthCheckingScreen
import com.neekhar.pccontrol.feature.auth.AuthScreen
import com.neekhar.pccontrol.feature.auth.AuthStatus
import com.neekhar.pccontrol.feature.seerr.SeerrDetailScreen
import com.neekhar.pccontrol.feature.seerr.SeerrDetailViewModel
import com.neekhar.pccontrol.feature.seerr.SeerrItem
import com.neekhar.pccontrol.feature.seerr.SeerrPersonScreen
import com.neekhar.pccontrol.feature.seerr.SeerrPersonViewModel
import com.neekhar.pccontrol.feature.seerr.SeerrScreen
import com.neekhar.pccontrol.feature.seerr.SeerrViewModel
import com.neekhar.pccontrol.feature.tvremote.TvMediaControlController
import com.neekhar.pccontrol.feature.tvremote.TvRemoteScreen
import com.neekhar.pccontrol.feature.tvremote.TvRemoteViewModel
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerScreen
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerViewModel
import com.neekhar.pccontrol.feature.watch.quickconnect.QuickConnectSheet
import com.neekhar.pccontrol.feature.watch.voice.PersistentVoiceCallBar
import com.neekhar.pccontrol.feature.watch.voice.RoomChatManager
import com.neekhar.watch.BuildConfig
import com.neekhar.watch.WatchContainer
import com.neekhar.watch.ui.WatchAccountScreen
import com.neekhar.watch.ui.WatchAccountViewModel
import com.neekhar.watch.ui.WatchConnectionScreen
import com.neekhar.watch.ui.WatchDownloadsScreen
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.reflect.KClass

/**
 * 4 focused bottom-bar / DeX navigation-rail tabs for standalone Watch.
 */
enum class WatchBottomTab(
    val label: String,
    val unselectedIcon: ImageVector,
    val selectedIcon: ImageVector,
    val route: WatchRoute,
    val routeClass: KClass<out WatchRoute>,
) {
    Watch("Watch", Icons.Rounded.Movie, Icons.Rounded.Movie, WatchRoute.Watch, WatchRoute.Watch::class),
    Downloads("Downloads", Icons.Rounded.Download, Icons.Rounded.Download, WatchRoute.Downloads, WatchRoute.Downloads::class),
    Remote("Remote", Icons.Rounded.Tv, Icons.Rounded.Tv, WatchRoute.Remote, WatchRoute.Remote::class),
    Account("Account", Icons.Outlined.AccountCircle, Icons.Rounded.AccountCircle, WatchRoute.Account, WatchRoute.Account::class),
    ;

    companion object {
        val ALL: List<WatchBottomTab> = entries.toList()
    }
}

class WatchScreenRegistry(
    val watch: @Composable (NavHostController) -> Unit,
    val downloads: @Composable (NavHostController) -> Unit,
    val remote: @Composable (NavHostController) -> Unit,
    val account: @Composable (NavHostController) -> Unit,
    val seerrDetail: @Composable (NavHostController, WatchRoute.SeerrDetail) -> Unit,
    val seerrPerson: @Composable (NavHostController, WatchRoute.SeerrPerson) -> Unit,
    val watchPlayer: @Composable (NavHostController, WatchRoute.WatchPlayer) -> Unit,
    val connectionSettings: @Composable (NavHostController) -> Unit,
)

private inline fun <reified VM : ViewModel> watchViewModelFactory(
    crossinline creator: () -> VM,
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = creator() as T
}

/**
 * Top-level shell for the standalone Watch app:
 * - Auth gate using `:core`'s [AuthScreen] + one-tap Tailscale `/pc/api/public-config` sync
 * - 4-tab bottom bar on phones & adaptive left navigation rail on Samsung DeX / tablets
 * - Persistent SyncPlay voice call bar
 * - Full nested routes for Seerr detail, person, collections, and [WatchPlayerScreen]
 */
@Composable
fun WatchAppShell(
    container: WatchContainer,
    activityProvider: () -> FragmentActivity?,
    pendingDeepLink: WatchDeepLinkTarget?,
    onDeepLinkConsumed: () -> Unit,
    isInPictureInPictureMode: Boolean = false,
    onOpenExternalUrl: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    navController: NavHostController = rememberNavController(),
) {
    val colors = PcTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    val seerrViewModel: SeerrViewModel = viewModel(
        key = "watch_seerr_vm",
        factory = watchViewModelFactory {
            SeerrViewModel(
                repository = container.seerrRepository,
                autoLoad = false,
                downloadManager = container.watchDownloadManager,
                transportManager = container.transportManager,
                prefs = container.prefs,
                watchPlayerRepository = container.watchPlayerRepository,
            )
        },
    )
    val tvRemoteViewModel: TvRemoteViewModel = viewModel(
        key = "watch_tv_remote_vm",
        factory = watchViewModelFactory {
            TvRemoteViewModel(
                repository = container.tvRemoteRepository,
                prefs = container.prefs,
                watchPlayerRepository = container.watchPlayerRepository,
                appContext = context.applicationContext,
            )
        },
    )
    val accountViewModel: WatchAccountViewModel = viewModel(
        key = "watch_account_vm",
        factory = watchViewModelFactory {
            WatchAccountViewModel(
                container = container,
                appContext = context.applicationContext,
            )
        },
    )

    val authSession by container.authSessionManager.session.collectAsStateWithLifecycle()
    val voiceState by container.voiceChatManager.state.collectAsStateWithLifecycle()
    val offlineItems by container.watchDownloadManager.items.collectAsStateWithLifecycle()
    val activeDownloadCount = remember(offlineItems) {
        offlineItems.count { it.isActive }
    }

    LaunchedEffect(tvRemoteViewModel, container) {
        var hadTvRoom = false
        tvRemoteViewModel.uiState
            .map { state ->
                val g = state.activeSyncPlayGroup
                if (g == null) {
                    null
                } else {
                    g.groupId to (g.nowPlayingTitle?.takeIf { it.isNotBlank() } ?: g.groupName)
                }
            }
            .distinctUntilChanged()
            .collect { active ->
                if (active != null) {
                    hadTvRoom = true
                    container.roomChatManager.setRoomSource(
                        sourceKey = RoomChatManager.SOURCE_TV_REMOTE,
                        roomId = active.first,
                        roomName = active.second,
                    )
                } else if (hadTvRoom) {
                    hadTvRoom = false
                    container.roomChatManager.setRoomSource(
                        sourceKey = RoomChatManager.SOURCE_TV_REMOTE,
                        roomId = null,
                    )
                }
            }
    }

    var pendingInviteInput by remember { mutableStateOf<String?>(null) }
    var showAuthOverlay by remember { mutableStateOf(false) }
    var showPreAuthConnection by remember { mutableStateOf(false) }
    var showQuickConnect by remember { mutableStateOf(false) }
    var reducedMotion by remember(context) { mutableStateOf(context.isSystemReducedMotion()) }

    LifecycleStartEffect(context, container.authSessionManager) {
        reducedMotion = context.isSystemReducedMotion()
        scope.launch { container.authSessionManager.refreshSession() }
        onStopOrDispose { }
    }

    // Handle invite deep links before auth gating so 1-tap onboarding works immediately
    LaunchedEffect(pendingDeepLink) {
        val target = pendingDeepLink
        if (target is WatchDeepLinkTarget.Invite) {
            pendingInviteInput = target.rawInput
            showAuthOverlay = true
            showPreAuthConnection = false
            onDeepLinkConsumed()
        }
    }

    val seerrItemSeeds = remember { createBoundedSeedMap<String, SeerrItem>(maxEntries = 64) }
    val seerrPersonSeeds = remember { createBoundedSeedMap<Int, Pair<String, String?>>(maxEntries = 64) }
    val latestInPip = rememberUpdatedState(isInPictureInPictureMode)

    val screens = remember(
        container,
        seerrViewModel,
        tvRemoteViewModel,
        accountViewModel,
        authSession,
        onOpenExternalUrl,
    ) {
        WatchScreenRegistry(
            watch = { nav ->
                SeerrScreen(
                    viewModel = seerrViewModel,
                    onBack = null,
                    onOpenDetail = { mediaType, id, seed ->
                        if (seed != null) seerrItemSeeds["$mediaType:$id"] = seed
                        nav.navigate(WatchRoute.SeerrDetail(mediaType = mediaType, id = id))
                    },
                    onPlayOnPhone = { jfId, tmdbId, mediaType, season, episode, preferOffline ->
                        nav.navigate(
                            WatchRoute.WatchPlayer(
                                jellyfinItemId = jfId,
                                tmdbId = tmdbId,
                                mediaType = mediaType,
                                season = season,
                                episode = episode,
                                preferOffline = preferOffline,
                            ),
                        )
                    },
                    onJoinSyncPlayOnPhone = { groupId, jfId, mediaType ->
                        nav.navigate(
                            WatchRoute.WatchPlayer(
                                jellyfinItemId = jfId,
                                mediaType = mediaType,
                                syncPlayGroupId = groupId,
                            ),
                        )
                    },
                    tvRemoteViewModel = tvRemoteViewModel,
                    onOpenTvRemote = { nav.navigateToTopTab(WatchRoute.Remote) },
                    onOpenQuickConnect = { showQuickConnect = true },
                    voiceChatManager = container.voiceChatManager,
                    mediaDetailPane = { mediaType, id, seed, onClosePane, onSelectMedia, onSelectPerson ->
                        if (seed != null) seerrItemSeeds["$mediaType:$id"] = seed
                        val resolvedSeed = seed ?: seerrItemSeeds["$mediaType:$id"]
                        val paneStoreOwner = rememberScopedViewModelStoreOwner("watch_pane_detail_${mediaType}_$id")
                        CompositionLocalProvider(LocalViewModelStoreOwner provides paneStoreOwner) {
                            val detailVm: SeerrDetailViewModel = viewModel(
                                viewModelStoreOwner = paneStoreOwner,
                                key = "watch_pane_detail_${mediaType}_$id",
                                factory = watchViewModelFactory {
                                    SeerrDetailViewModel(
                                        repository = container.seerrRepository,
                                        mediaType = mediaType,
                                        tmdbId = id,
                                        seed = resolvedSeed,
                                        downloadManager = container.watchDownloadManager,
                                        transportManager = container.transportManager,
                                        watchPlayerRepository = container.watchPlayerRepository,
                                        prefs = container.prefs,
                                    )
                                },
                            )
                            SeerrDetailScreen(
                                viewModel = detailVm,
                                onBack = onClosePane,
                                onOpenDetail = { nextType, nextId, nextSeed ->
                                    if (nextSeed != null) seerrItemSeeds["$nextType:$nextId"] = nextSeed
                                    onSelectMedia(nextType, nextId, nextSeed)
                                },
                                onOpenPerson = { personId, name, profilePath ->
                                    seerrPersonSeeds[personId] = name to profilePath
                                    onSelectPerson(personId, name, profilePath)
                                },
                                onPlayOnPhone = { jfId, tmdbId, mType, season, episode, preferOffline ->
                                    nav.navigate(
                                        WatchRoute.WatchPlayer(
                                            jellyfinItemId = jfId,
                                            tmdbId = tmdbId,
                                            mediaType = mType,
                                            season = season,
                                            episode = episode,
                                            preferOffline = preferOffline,
                                        ),
                                    )
                                },
                                onJoinSyncPlay = { groupId, jfId, tmdbId, mType, preferOffline ->
                                    nav.navigate(
                                        WatchRoute.WatchPlayer(
                                            jellyfinItemId = jfId,
                                            tmdbId = tmdbId,
                                            mediaType = mType,
                                            preferOffline = preferOffline,
                                            syncPlayGroupId = groupId,
                                        ),
                                    )
                                },
                                tvRemoteViewModel = tvRemoteViewModel,
                                onOpenTvRemote = { nav.navigateToTopTab(WatchRoute.Remote) },
                                embeddedInPane = true,
                                onExpandFullScreen = {
                                    nav.navigate(WatchRoute.SeerrDetail(mediaType = mediaType, id = id))
                                },
                                onPlayOnPhoneVersion = { jfId, tmdbId, mType, season, episode, preferOffline, mediaSourceId ->
                                    nav.navigate(
                                        WatchRoute.WatchPlayer(
                                            jellyfinItemId = jfId,
                                            tmdbId = tmdbId,
                                            mediaType = mType,
                                            season = season,
                                            episode = episode,
                                            preferOffline = preferOffline,
                                            mediaSourceId = mediaSourceId,
                                        ),
                                    )
                                },
                            )
                        }
                    },
                    personDetailPane = { personId, seedName, seedProfile, onClosePane, onSelectMedia ->
                        if (seedName != null) seerrPersonSeeds[personId] = seedName to seedProfile
                        val resolvedSeed = seerrPersonSeeds[personId]
                        val paneStoreOwner = rememberScopedViewModelStoreOwner("watch_pane_person_$personId")
                        CompositionLocalProvider(LocalViewModelStoreOwner provides paneStoreOwner) {
                            val personVm: SeerrPersonViewModel = viewModel(
                                viewModelStoreOwner = paneStoreOwner,
                                key = "watch_pane_person_$personId",
                                factory = watchViewModelFactory {
                                    SeerrPersonViewModel(
                                        repository = container.seerrRepository,
                                        personId = personId,
                                        seedName = seedName ?: resolvedSeed?.first,
                                        seedProfilePath = seedProfile ?: resolvedSeed?.second,
                                    )
                                },
                            )
                            SeerrPersonScreen(
                                viewModel = personVm,
                                onBack = onClosePane,
                                onOpenDetail = { nextType, nextId, nextSeed ->
                                    if (nextSeed != null) seerrItemSeeds["$nextType:$nextId"] = nextSeed
                                    onSelectMedia(nextType, nextId, nextSeed)
                                },
                                embeddedInPane = true,
                                onExpandFullScreen = {
                                    nav.navigate(WatchRoute.SeerrPerson(id = personId))
                                },
                            )
                        }
                    },
                )
            },
            downloads = { nav ->
                WatchDownloadsScreen(
                    downloadManager = container.watchDownloadManager,
                    prefs = container.prefs,
                    onPlayOffline = { item ->
                        nav.navigate(
                            WatchRoute.WatchPlayer(
                                jellyfinItemId = item.jellyfinItemId,
                                tmdbId = item.tmdbId.takeIf { it > 0 },
                                mediaType = item.mediaType,
                                season = item.seasonNumber,
                                episode = item.episodeNumber,
                                preferOffline = true,
                            ),
                        )
                    },
                    onBrowseWatch = { nav.navigateToTopTab(WatchRoute.Watch) },
                )
            },
            remote = { nav ->
                TvRemoteScreen(
                    viewModel = tvRemoteViewModel,
                    onBack = { nav.navigateToTopTab(WatchRoute.Watch) },
                    onOpenSeerr = { nav.navigateToTopTab(WatchRoute.Watch) },
                    httpClient = container.apiClient.mediaStreamingClient(),
                    onOpenDetail = { mediaType, id, seed ->
                        if (seed != null) seerrItemSeeds["$mediaType:$id"] = seed
                        nav.navigate(WatchRoute.SeerrDetail(mediaType = mediaType, id = id))
                    },
                    voiceChatManager = container.voiceChatManager,
                    roomChatManager = container.roomChatManager,
                )
            },
            account = { nav ->
                WatchAccountScreen(
                    viewModel = accountViewModel,
                    authSession = authSession,
                    onOpenConnectionSettings = {
                        nav.navigate(WatchRoute.ConnectionSettings) { launchSingleTop = true }
                    },
                    onOpenSignIn = {
                        pendingInviteInput = null
                        showAuthOverlay = true
                    },
                    onOpenQuickConnect = { showQuickConnect = true },
                )
            },
            seerrDetail = { nav, route ->
                val seed = seerrItemSeeds["${route.mediaType}:${route.id}"]
                val detailVm: SeerrDetailViewModel = viewModel(
                    key = "watch_detail_${route.mediaType}_${route.id}",
                    factory = watchViewModelFactory {
                        SeerrDetailViewModel(
                            repository = container.seerrRepository,
                            mediaType = route.mediaType,
                            tmdbId = route.id,
                            seed = seed,
                            downloadManager = container.watchDownloadManager,
                            transportManager = container.transportManager,
                            watchPlayerRepository = container.watchPlayerRepository,
                            prefs = container.prefs,
                        )
                    },
                )
                SeerrDetailScreen(
                    viewModel = detailVm,
                    onBack = { nav.popBackStack() },
                    onOpenDetail = { mediaType, id, nextSeed ->
                        if (nextSeed != null) seerrItemSeeds["$mediaType:$id"] = nextSeed
                        nav.navigate(WatchRoute.SeerrDetail(mediaType = mediaType, id = id))
                    },
                    onOpenPerson = { id, name, profilePath ->
                        seerrPersonSeeds[id] = name to profilePath
                        nav.navigate(WatchRoute.SeerrPerson(id = id))
                    },
                    onPlayOnPhone = { jfId, tmdbId, mediaType, season, episode, preferOffline ->
                        nav.navigate(
                            WatchRoute.WatchPlayer(
                                jellyfinItemId = jfId,
                                tmdbId = tmdbId,
                                mediaType = mediaType,
                                season = season,
                                episode = episode,
                                preferOffline = preferOffline,
                            ),
                        )
                    },
                    onJoinSyncPlay = { groupId, jfId, tmdbId, mediaType, preferOffline ->
                        nav.navigate(
                            WatchRoute.WatchPlayer(
                                jellyfinItemId = jfId,
                                tmdbId = tmdbId,
                                mediaType = mediaType,
                                preferOffline = preferOffline,
                                syncPlayGroupId = groupId,
                            ),
                        )
                    },
                    tvRemoteViewModel = tvRemoteViewModel,
                    onOpenTvRemote = { nav.navigateToTopTab(WatchRoute.Remote) },
                    onPlayOnPhoneVersion = { jfId, tmdbId, mediaType, season, episode, preferOffline, mediaSourceId ->
                        nav.navigate(
                            WatchRoute.WatchPlayer(
                                jellyfinItemId = jfId,
                                tmdbId = tmdbId,
                                mediaType = mediaType,
                                season = season,
                                episode = episode,
                                preferOffline = preferOffline,
                                mediaSourceId = mediaSourceId,
                            ),
                        )
                    },
                )
            },
            seerrPerson = { nav, route ->
                val seed = seerrPersonSeeds[route.id]
                val personVm: SeerrPersonViewModel = viewModel(
                    key = "watch_person_${route.id}",
                    factory = watchViewModelFactory {
                        SeerrPersonViewModel(
                            repository = container.seerrRepository,
                            personId = route.id,
                            seedName = seed?.first,
                            seedProfilePath = seed?.second,
                        )
                    },
                )
                SeerrPersonScreen(
                    viewModel = personVm,
                    onBack = { nav.popBackStack() },
                    onOpenDetail = { mediaType, id, nextSeed ->
                        if (nextSeed != null) seerrItemSeeds["$mediaType:$id"] = nextSeed
                        nav.navigate(WatchRoute.SeerrDetail(mediaType = mediaType, id = id))
                    },
                )
            },
            watchPlayer = { nav, route ->
                val playerKey = "watch_player_${route.jellyfinItemId.orEmpty()}_${route.tmdbId ?: 0}_${route.season ?: -1}_${route.episode ?: -1}_${route.preferOffline}_${route.syncPlayGroupId.orEmpty()}_${route.mediaSourceId.orEmpty()}"
                val playerVm: WatchPlayerViewModel = viewModel(
                    key = playerKey,
                    factory = watchViewModelFactory {
                        WatchPlayerViewModel(
                            playerRepo = container.watchPlayerRepository,
                            downloadManager = container.watchDownloadManager,
                            transportManager = container.transportManager,
                            initialJellyfinItemId = route.jellyfinItemId,
                            initialTmdbId = route.tmdbId,
                            initialMediaType = route.mediaType,
                            initialSeason = route.season,
                            initialEpisode = route.episode,
                            preferOffline = route.preferOffline,
                            prefs = container.prefs,
                            initialSyncPlayGroupId = route.syncPlayGroupId,
                            initialMediaSourceId = route.mediaSourceId,
                            appVersion = BuildConfig.VERSION_NAME,
                        )
                    },
                )
                WatchPlayerScreen(
                    viewModel = playerVm,
                    activityProvider = activityProvider,
                    isInPictureInPictureMode = latestInPip.value,
                    mediaStreamingClient = container.apiClient.mediaStreamingClient(),
                    tvRemoteViewModel = tvRemoteViewModel,
                    roomChatManager = container.roomChatManager,
                    onBack = { nav.popBackStack() },
                    onHandedOffToTv = {
                        TvMediaControlController.setLocalWatchActive(context.applicationContext, false)
                        tvRemoteViewModel.notifyPlaybackStarted()
                        nav.popBackStack()
                        nav.navigateToTopTab(WatchRoute.Remote)
                    },
                )
            },
            connectionSettings = { nav ->
                WatchConnectionScreen(
                    viewModel = accountViewModel,
                    onBack = { nav.popBackStack() },
                )
            },
        )
    }

    val windowInfo = rememberPcWindowInfo()
    val visibleTabs = WatchBottomTab.ALL
    var lastSelectedTab by remember { mutableStateOf(WatchBottomTab.Watch) }
    val activeTab = visibleTabs.firstOrNull { tab ->
        currentDestination?.hierarchy?.any { it.hasRoute(tab.routeClass) } == true
    }
    if (activeTab != null) {
        lastSelectedTab = activeTab
    }

    val isOnWatchPlayer = currentDestination?.hierarchy?.any { it.hasRoute(WatchRoute.WatchPlayer::class) } == true
    val useRail = windowInfo.useNavigationRail
    val showNavRail = useRail && !isInPictureInPictureMode && !isOnWatchPlayer
    val showBottomBar = !useRail && !isInPictureInPictureMode && activeTab != null

    LaunchedEffect(pendingDeepLink, authSession.isAuthenticated) {
        if (!authSession.isAuthenticated) return@LaunchedEffect
        val target = pendingDeepLink ?: return@LaunchedEffect
        if (target is WatchDeepLinkTarget.Route) {
            navController.navigateToDeepLink(target.route, visibleTabs)
            onDeepLinkConsumed()
        }
    }

    CompositionLocalProvider(
        LocalPcWindowInfo provides windowInfo,
        LocalPcReducedMotion provides reducedMotion,
    ) {
        when {
            !showAuthOverlay && authSession.status == AuthStatus.CHECKING -> {
                AuthCheckingScreen(modifier = modifier)
            }
            showAuthOverlay || authSession.status == AuthStatus.UNAUTHENTICATED -> {
                if (showPreAuthConnection) {
                    WatchConnectionScreen(
                        viewModel = accountViewModel,
                        onBack = { showPreAuthConnection = false },
                        onAuthenticated = {
                            showPreAuthConnection = false
                            showAuthOverlay = false
                            pendingInviteInput = null
                            container.authSessionManager.clearNotice()
                            container.startBackgroundTasks()
                            seerrViewModel.refreshHomeQuietly()
                        },
                        modifier = modifier,
                    )
                } else {
                    AuthScreen(
                        authSessionManager = container.authSessionManager,
                        initialInviteInput = pendingInviteInput,
                        notice = authSession.notice,
                        onAuthenticated = {
                            showAuthOverlay = false
                            showPreAuthConnection = false
                            pendingInviteInput = null
                            container.authSessionManager.clearNotice()
                            container.startBackgroundTasks()
                            seerrViewModel.refreshHomeQuietly()
                            if (navController.currentDestination != null) {
                                runCatching {
                                    navController.navigate(WatchRoute.Watch) {
                                        popUpTo(navController.graph.findStartDestination().id) { inclusive = false }
                                        launchSingleTop = true
                                    }
                                }
                            }
                        },
                        onOpenConnectionSettings = { showPreAuthConnection = true },
                        onCancel = if (showAuthOverlay && authSession.isAuthenticated) {
                            {
                                showAuthOverlay = false
                                pendingInviteInput = null
                            }
                        } else {
                            null
                        },
                        modifier = modifier,
                    )
                }
            }
            else -> {
                Row(
                    modifier = modifier
                        .fillMaxSize()
                        .background(colors.bg)
                        .then(
                            if (!windowInfo.isCompact && !isOnWatchPlayer) {
                                Modifier.onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when {
                                        event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed -> {
                                            val tabIndex = when (event.key) {
                                                Key.One -> 0
                                                Key.Two -> 1
                                                Key.Three -> 2
                                                Key.Four -> 3
                                                else -> null
                                            }
                                            val tab = tabIndex?.let { visibleTabs.getOrNull(it) }
                                            if (tab != null) {
                                                navController.navigateToTopTab(tab.route)
                                                true
                                            } else {
                                                false
                                            }
                                        }
                                        event.isAltPressed && !event.isCtrlPressed && event.key == Key.DirectionLeft -> {
                                            if (currentDestination.isDrillInDestination(visibleTabs)) {
                                                navController.popBackStack()
                                            } else {
                                                false
                                            }
                                        }
                                        else -> false
                                    }
                                }
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    if (showNavRail) {
                        WatchNavigationRail(
                            tabs = visibleTabs,
                            isSelected = { tab -> tab == (activeTab ?: lastSelectedTab) },
                            badgeFor = { tab ->
                                if (tab == WatchBottomTab.Downloads && activeDownloadCount > 0) activeDownloadCount else null
                            },
                            onSelect = { tab ->
                                navController.navigateToTopTab(tab.route)
                            },
                        )
                    }

                    Scaffold(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(colors.bg),
                        containerColor = colors.bg,
                        contentColor = colors.text,
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        topBar = {
                            AnimatedVisibility(
                                visible = voiceState.isActive && !isInPictureInPictureMode && !isOnWatchPlayer,
                                enter = expandVertically(
                                    expandFrom = Alignment.Top,
                                    animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                                ) + fadeIn(
                                    animationSpec = tween(durationMillis = 160, easing = LinearOutSlowInEasing),
                                ),
                                exit = shrinkVertically(
                                    shrinkTowards = Alignment.Top,
                                    animationSpec = tween(durationMillis = 160, easing = FastOutLinearInEasing),
                                ) + fadeOut(
                                    animationSpec = tween(durationMillis = 120, easing = FastOutLinearInEasing),
                                ),
                            ) {
                                PersistentVoiceCallBar(
                                    state = voiceState,
                                    onToggleMute = container.voiceChatManager::toggleMute,
                                    onCycleRoute = container.voiceChatManager::cycleAudioRoute,
                                    onLeave = container.voiceChatManager::leaveRoom,
                                    onOpenWatch = {
                                        val tvGroupId = tvRemoteViewModel.uiState.value.activeSyncPlayGroup?.groupId
                                        if (!voiceState.roomId.isNullOrBlank() && tvGroupId == voiceState.roomId) {
                                            navController.navigateToTopTab(WatchRoute.Remote)
                                        } else {
                                            navController.navigateToTopTab(WatchRoute.Watch)
                                        }
                                    },
                                )
                            }
                        },
                        bottomBar = {
                            AnimatedVisibility(
                                visible = showBottomBar,
                                enter = expandVertically(
                                    expandFrom = Alignment.Top,
                                    animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                                ) + fadeIn(
                                    animationSpec = tween(durationMillis = 160, easing = LinearOutSlowInEasing),
                                ),
                                exit = shrinkVertically(
                                    shrinkTowards = Alignment.Top,
                                    animationSpec = tween(durationMillis = 160, easing = FastOutLinearInEasing),
                                ) + fadeOut(
                                    animationSpec = tween(durationMillis = 120, easing = FastOutLinearInEasing),
                                ),
                            ) {
                                WatchBottomNavBar(
                                    tabs = visibleTabs,
                                    isSelected = { tab -> tab == (activeTab ?: lastSelectedTab) },
                                    badgeFor = { tab ->
                                        if (tab == WatchBottomTab.Downloads && activeDownloadCount > 0) activeDownloadCount else null
                                    },
                                    onSelect = { tab ->
                                        navController.navigateToTopTab(tab.route)
                                    },
                                )
                            }
                        },
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .consumeWindowInsets(innerPadding),
                        ) {
                            WatchNavHost(
                                navController = navController,
                                screens = screens,
                                visibleTabs = visibleTabs,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }

        if (showQuickConnect && authSession.isAuthenticated && !showAuthOverlay) {
            QuickConnectSheet(
                repository = container.quickConnectRepository,
                onDismiss = { showQuickConnect = false },
            )
        }
    }
}

private fun NavHostController.navigateToTopTab(route: WatchRoute) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

private fun NavHostController.navigateToDeepLink(
    route: WatchRoute,
    visibleTabs: List<WatchBottomTab> = WatchBottomTab.ALL,
) {
    val isTopTab = visibleTabs.any { it.routeClass == route::class }
    if (isTopTab) {
        navigateToTopTab(route)
    } else {
        navigate(route) {
            launchSingleTop = true
        }
    }
}

private fun NavDestination?.isTopTabDestination(
    visibleTabs: List<WatchBottomTab> = WatchBottomTab.ALL,
): Boolean = this != null && visibleTabs.any { tab ->
    hierarchy.any { it.hasRoute(tab.routeClass) }
}

private fun NavDestination?.isDrillInDestination(
    visibleTabs: List<WatchBottomTab> = WatchBottomTab.ALL,
): Boolean = this != null && !isTopTabDestination(visibleTabs)

@Composable
private fun rememberScopedViewModelStoreOwner(key: Any): ViewModelStoreOwner {
    val owner = remember(key) {
        object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = ViewModelStore()
        }
    }
    DisposableEffect(owner) {
        onDispose { owner.viewModelStore.clear() }
    }
    return owner
}

private fun <K, V> createBoundedSeedMap(maxEntries: Int): MutableMap<K, V> =
    object : LinkedHashMap<K, V>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
            size > maxEntries
    }

@Composable
fun WatchNavHost(
    navController: NavHostController,
    screens: WatchScreenRegistry,
    modifier: Modifier = Modifier,
    visibleTabs: List<WatchBottomTab> = WatchBottomTab.ALL,
) {
    NavHost(
        navController = navController,
        startDestination = WatchRoute.Watch,
        modifier = modifier,
        enterTransition = {
            if (targetState.destination.isDrillInDestination(visibleTabs)) {
                slideInHorizontally(
                    initialOffsetX = { (it * 0.22f).toInt() },
                    animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                ) + fadeIn(
                    animationSpec = tween(durationMillis = 210, delayMillis = 35, easing = LinearOutSlowInEasing),
                )
            } else {
                fadeIn(
                    animationSpec = tween(durationMillis = 190, delayMillis = 35, easing = LinearOutSlowInEasing),
                ) + scaleIn(
                    initialScale = 0.97f,
                    animationSpec = tween(durationMillis = 190, delayMillis = 35, easing = FastOutSlowInEasing),
                )
            }
        },
        exitTransition = {
            if (targetState.destination.isDrillInDestination(visibleTabs)) {
                slideOutHorizontally(
                    targetOffsetX = { -(it * 0.14f).toInt() },
                    animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
                ) + fadeOut(
                    animationSpec = tween(durationMillis = 110, easing = FastOutLinearInEasing),
                )
            } else {
                fadeOut(
                    animationSpec = tween(durationMillis = 90, easing = FastOutLinearInEasing),
                )
            }
        },
        popEnterTransition = {
            if (initialState.destination.isDrillInDestination(visibleTabs)) {
                slideInHorizontally(
                    initialOffsetX = { -(it * 0.14f).toInt() },
                    animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
                ) + fadeIn(
                    animationSpec = tween(durationMillis = 200, delayMillis = 30, easing = LinearOutSlowInEasing),
                )
            } else {
                fadeIn(
                    animationSpec = tween(durationMillis = 190, delayMillis = 35, easing = LinearOutSlowInEasing),
                ) + scaleIn(
                    initialScale = 0.97f,
                    animationSpec = tween(durationMillis = 190, delayMillis = 35, easing = FastOutSlowInEasing),
                )
            }
        },
        popExitTransition = {
            if (initialState.destination.isDrillInDestination(visibleTabs)) {
                slideOutHorizontally(
                    targetOffsetX = { (it * 0.22f).toInt() },
                    animationSpec = tween(durationMillis = 250, easing = FastOutSlowInEasing),
                ) + fadeOut(
                    animationSpec = tween(durationMillis = 110, easing = FastOutLinearInEasing),
                )
            } else {
                fadeOut(
                    animationSpec = tween(durationMillis = 90, easing = FastOutLinearInEasing),
                )
            }
        },
    ) {
        composable<WatchRoute.Watch> { screens.watch(navController) }
        composable<WatchRoute.Downloads> { screens.downloads(navController) }
        composable<WatchRoute.Remote> { screens.remote(navController) }
        composable<WatchRoute.Account> { screens.account(navController) }
        composable<WatchRoute.SeerrDetail> { entry -> screens.seerrDetail(navController, entry.toRoute()) }
        composable<WatchRoute.SeerrPerson> { entry -> screens.seerrPerson(navController, entry.toRoute()) }
        composable<WatchRoute.WatchPlayer> { entry -> screens.watchPlayer(navController, entry.toRoute()) }
        composable<WatchRoute.ConnectionSettings> { screens.connectionSettings(navController) }
    }
}

/**
 * Compact 4-tab bottom bar matching docs/DESIGN.md:
 * - True black bg (`colors.bg`) with subtle top hairline divider (`colors.hairline`)
 * - Active tab: smoothly sliding 64x30dp mint-soft pill (`accentSoft`) with mint icon (`accent`)
 *   and crisp text label
 * - Inactive tab: faint icon + label (`textFaint`)
 */
@Composable
fun WatchBottomNavBar(
    tabs: List<WatchBottomTab>,
    isSelected: (WatchBottomTab) -> Boolean,
    badgeFor: (WatchBottomTab) -> Int?,
    onSelect: (WatchBottomTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val reducedMotion = rememberReducedMotion()
    val count = tabs.size
    if (count == 0) return
    val selectedIndex = tabs.indexOfFirst { isSelected(it) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.bg)
            .navigationBarsPadding(),
    ) {
        HorizontalDivider(
            thickness = 0.5.dp,
            color = colors.hairline,
        )
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 6.dp),
        ) {
            val tabWidth = maxWidth / count
            val pillWidth = 64.dp.coerceAtMost((tabWidth - 8.dp).coerceAtLeast(36.dp))
            val pillHeight = 30.dp
            val targetPillOffset = if (selectedIndex >= 0) {
                tabWidth * selectedIndex + (tabWidth - pillWidth) / 2f
            } else {
                0.dp
            }
            val animatedPillOffset by animateDpAsState(
                targetValue = targetPillOffset,
                animationSpec = PcMotion.gentleSpec(reducedMotion),
                label = "watchBottomNavPillOffset",
            )
            val pillScaleX = remember { Animatable(1f) }
            var previousSelectedIndex by remember { mutableIntStateOf(selectedIndex) }
            LaunchedEffect(selectedIndex, reducedMotion) {
                if (!reducedMotion && selectedIndex >= 0 && previousSelectedIndex >= 0 && selectedIndex != previousSelectedIndex) {
                    pillScaleX.snapTo(0.88f)
                    pillScaleX.animateTo(
                        targetValue = 1f,
                        animationSpec = PcMotion.SpringSnappy,
                    )
                } else {
                    pillScaleX.snapTo(1f)
                }
                previousSelectedIndex = selectedIndex
            }

            if (selectedIndex >= 0) {
                Box(
                    modifier = Modifier
                        .offset { IntOffset(animatedPillOffset.roundToPx(), 0) }
                        .width(pillWidth)
                        .height(pillHeight)
                        .graphicsLayer { scaleX = pillScaleX.value }
                        .clip(CircleShape)
                        .background(colors.accentSoft),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEach { tab ->
                    val selected = isSelected(tab)
                    val badge = badgeFor(tab)
                    val interactionSource = remember { MutableInteractionSource() }
                    val hovered by interactionSource.collectIsHoveredAsState()
                    val hoverPillBg = animatePcHoverColor(
                        base = Color.Transparent,
                        hovered = !selected && hovered,
                        isDark = colors.isDark,
                        label = "watchBottomNavHoverBg",
                    )
                    val iconTint by animateColorAsState(
                        targetValue = if (selected) colors.accent else colors.textFaint,
                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                        label = "watchBottomNavIconTint",
                    )
                    val labelColor by animateColorAsState(
                        targetValue = if (selected) colors.text else colors.textFaint,
                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                        label = "watchBottomNavLabelColor",
                    )

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 52.dp)
                            .pcPressScale(interactionSource = interactionSource, pressedScale = 0.96f)
                            .semantics { this.selected = selected }
                            .hoverable(interactionSource = interactionSource)
                            .pcPointerHand()
                            .clickable(
                                role = Role.Tab,
                                interactionSource = interactionSource,
                                indication = null,
                                onClick = { onSelect(tab) },
                            ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Top,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Box(
                                modifier = Modifier
                                    .width(pillWidth)
                                    .height(pillHeight)
                                    .clip(CircleShape)
                                    .background(hoverPillBg)
                                    .indication(
                                        interactionSource = interactionSource,
                                        indication = ripple(),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Crossfade(
                                    targetState = selected,
                                    animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                    label = "watchBottomNavIconCrossfade",
                                ) { isTabSelected ->
                                    Icon(
                                        imageVector = if (isTabSelected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = tab.label,
                                        tint = iconTint,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                            }
                            if (badge != null && badge > 0) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = (-6).dp, y = (-2).dp)
                                        .clip(CircleShape)
                                        .background(colors.accent)
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (badge > 99) "99+" else badge.toString(),
                                        color = colors.onAccent,
                                        style = TabularNumStyle.copy(
                                            fontSize = 10.5.sp,
                                            lineHeight = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = tab.label,
                            color = labelColor,
                            style = type.micro.copy(
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Left-side NavigationRail for Samsung DeX / tablets / wide windows.
 */
@Composable
fun WatchNavigationRail(
    tabs: List<WatchBottomTab>,
    isSelected: (WatchBottomTab) -> Boolean,
    badgeFor: (WatchBottomTab) -> Int?,
    onSelect: (WatchBottomTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PcTheme.colors
    val type = PcTheme.type
    val reducedMotion = rememberReducedMotion()
    if (tabs.isEmpty()) return

    val selectedIndex = tabs.indexOfFirst { isSelected(it) }
    val itemHeight = 62.dp
    val itemGap = 8.dp
    val pillWidth = 56.dp
    val pillHeight = 32.dp
    val targetPillOffsetY = if (selectedIndex >= 0) {
        (itemHeight + itemGap) * selectedIndex
    } else {
        0.dp
    }
    val animatedPillOffsetY by animateDpAsState(
        targetValue = targetPillOffsetY,
        animationSpec = PcMotion.gentleSpec(reducedMotion),
        label = "watchNavRailPillOffsetY",
    )

    Row(
        modifier = modifier
            .fillMaxHeight()
            .background(colors.bg),
    ) {
        Column(
            modifier = Modifier
                .width(AdaptiveLayoutMetrics.NAV_RAIL_WIDTH_DP.dp)
                .fillMaxHeight()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                if (selectedIndex >= 0) {
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(0, animatedPillOffsetY.roundToPx()) }
                            .width(pillWidth)
                            .height(pillHeight)
                            .clip(CircleShape)
                            .background(colors.accentSoft),
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(itemGap),
                ) {
                    tabs.forEach { tab ->
                        val selected = isSelected(tab)
                        val badge = badgeFor(tab)
                        val interactionSource = remember { MutableInteractionSource() }
                        val hovered by interactionSource.collectIsHoveredAsState()
                        val hoverPillBg = animatePcHoverColor(
                            base = Color.Transparent,
                            hovered = !selected && hovered,
                            isDark = colors.isDark,
                            label = "watchNavRailHoverBg",
                        )
                        val iconTint by animateColorAsState(
                            targetValue = if (selected) colors.accent else colors.textFaint,
                            animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                            label = "watchNavRailIconTint",
                        )
                        val labelColor by animateColorAsState(
                            targetValue = if (selected) colors.text else colors.textFaint,
                            animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                            label = "watchNavRailLabelColor",
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(itemHeight)
                                .pcPressScale(interactionSource = interactionSource, pressedScale = 0.96f)
                                .semantics { this.selected = selected }
                                .hoverable(interactionSource = interactionSource)
                                .pcPointerHand()
                                .clickable(
                                    role = Role.Tab,
                                    interactionSource = interactionSource,
                                    indication = null,
                                    onClick = { onSelect(tab) },
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Top,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Box(
                                    modifier = Modifier
                                        .width(pillWidth)
                                        .height(pillHeight)
                                        .clip(CircleShape)
                                        .background(hoverPillBg)
                                        .indication(
                                            interactionSource = interactionSource,
                                            indication = ripple(),
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Crossfade(
                                        targetState = selected,
                                        animationSpec = PcMotion.fadeSpec(PcMotion.FadeFast, reducedMotion),
                                        label = "watchNavRailIconCrossfade",
                                    ) { isTabSelected ->
                                        Icon(
                                            imageVector = if (isTabSelected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label,
                                            tint = iconTint,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                }
                                if (badge != null && badge > 0) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .offset(x = (-2).dp, y = (-2).dp)
                                            .clip(CircleShape)
                                            .background(colors.accent)
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = if (badge > 99) "99+" else badge.toString(),
                                            color = colors.onAccent,
                                            style = TabularNumStyle.copy(
                                                fontSize = 10.5.sp,
                                                lineHeight = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = tab.label,
                                color = labelColor,
                                style = type.micro.copy(
                                    fontSize = 11.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        VerticalDivider(
            modifier = Modifier.fillMaxHeight(),
            thickness = 0.5.dp,
            color = colors.hairline,
        )
    }
}
