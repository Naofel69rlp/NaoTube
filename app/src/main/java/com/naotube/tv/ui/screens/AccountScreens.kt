/*
 * NaoTube — client YouTube pour Android TV
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.naotube.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naotube.tv.NaoTubeApp
import com.naotube.tv.R
import com.naotube.tv.core.Fmt
import com.naotube.tv.data.AccountSync
import com.naotube.tv.data.PlaylistItem
import com.naotube.tv.data.SignInCode
import com.naotube.tv.data.SignInResult
import com.naotube.tv.data.TvPage
import com.naotube.tv.data.TvShelf
import com.naotube.tv.data.VideoItem
import com.naotube.tv.ui.InitialFocus
import com.naotube.tv.ui.Load
import com.naotube.tv.ui.LocalNav
import com.naotube.tv.ui.Navigator
import com.naotube.tv.ui.Screen
import com.naotube.tv.ui.components.Avatar
import com.naotube.tv.ui.components.CardWidth
import com.naotube.tv.ui.components.ChannelRow
import com.naotube.tv.ui.components.DurationBadge
import com.naotube.tv.ui.components.FocusSurface
import com.naotube.tv.ui.components.MessagePanel
import com.naotube.tv.ui.components.NaoText
import com.naotube.tv.ui.components.NetImage
import com.naotube.tv.ui.components.PillButton
import com.naotube.tv.ui.components.RowItem
import com.naotube.tv.ui.components.ShimmerRow
import com.naotube.tv.ui.components.StatusCorner
import com.naotube.tv.ui.components.VideoGrid
import com.naotube.tv.ui.components.VideoRow
import com.naotube.tv.ui.components.fullWidth
import com.naotube.tv.ui.rememberLoader
import com.naotube.tv.ui.remembered
import com.naotube.tv.ui.theme.LocalAccent
import com.naotube.tv.ui.theme.NaoColors
import com.naotube.tv.ui.theme.NaoType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ============================================================ sign-in

@Composable
fun AccountScreen() {
    val app = NaoTubeApp.instance
    val nav = LocalNav.current
    val accent = LocalAccent.current
    val signedIn by app.account.signedIn.collectAsState()
    val profile by app.account.profile.collectAsState()
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    InitialFocus(first)

    var code by remember { mutableStateOf<SignInCode?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }

    fun start() {
        working = true
        status = null
        scope.launch {
            runCatching { app.account.startSignIn() }
                .onSuccess { code = it }
                .onFailure { status = Fmt.error(it) }
            working = false
        }
    }

    // Waits for the user to enter the code on the phone.
    LaunchedEffect(code) {
        val c = code ?: return@LaunchedEffect
        while (true) {
            delay(c.intervalSec * 1000L)
            val r = runCatching { app.account.checkSignIn(c) }.getOrElse {
                status = Fmt.error(it)
                code = null
                return@LaunchedEffect
            }
            when (r) {
                SignInResult.Waiting -> Unit
                SignInResult.Done -> {
                    code = null
                    AccountSync.importSubscriptions(app)
                    Loaderless.refreshAll()
                    return@LaunchedEffect
                }
                SignInResult.Denied -> {
                    status = "Connexion refusée sur le téléphone."
                    code = null
                    return@LaunchedEffect
                }
                SignInResult.Expired -> {
                    status = "Le code a expiré. Demande un nouveau code."
                    code = null
                    return@LaunchedEffect
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        StatusCorner(Modifier.align(Alignment.TopEnd).padding(top = 22.dp, end = 32.dp))
        Column(
            Modifier.padding(start = 86.dp, top = 32.dp, end = 120.dp).focusGroup(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            NaoText("COMPTE YOUTUBE", NaoType.Overline, color = accent.text)
            val c = code
            when {
                signedIn -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Avatar(profile?.avatar, profile?.name ?: "?", 64.dp)
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            NaoText(profile?.name ?: "Compte connecté", NaoType.Title)
                            profile?.handle?.let { NaoText(it, NaoType.Meta) }
                        }
                    }
                    NaoText(
                        "Ton accueil, tes abonnements, ton historique et tes playlists YouTube sont dans NaoTube. " +
                            "Les vidéos que tu regardes ici s'ajoutent à ton historique YouTube.",
                        NaoType.Body, Modifier.width(560.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        PillButton(
                            "Mon YouTube", { nav.push(Screen.TvBrowse("FEmy_youtube", "Mon YouTube")) },
                            icon = R.drawable.ic_library, primary = true, focusRequester = first,
                        )
                        PillButton(
                            "Synchroniser les abonnements", { AccountSync.importSubscriptions(app) },
                            icon = R.drawable.ic_refresh,
                        )
                        PillButton("Se déconnecter", {
                            app.account.signOut()
                            Loaderless.refreshAll()
                        }, icon = R.drawable.ic_back)
                    }
                }
                c != null -> {
                    NaoText("Connecte-toi avec ton téléphone", NaoType.Title)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.width(380.dp)) {
                            Step("1", "Sur ton téléphone ou ton ordinateur, ouvre")
                            NaoText(c.verificationUrl.removePrefix("https://").removePrefix("www."), NaoType.Title.copy(color = accent.text))
                            Step("2", "Connecte-toi à ton compte Google si besoin, puis tape ce code :")
                        }
                        Box(
                            Modifier
                                .border(2.dp, accent.main, RoundedCornerShape(16.dp))
                                .background(Color(0x14FFFFFF), RoundedCornerShape(16.dp))
                                .padding(horizontal = 28.dp, vertical = 18.dp),
                        ) {
                            NaoText(c.userCode, NaoType.Hero.copy(fontSize = 40.sp, letterSpacing = 4.sp))
                        }
                    }
                    NaoText("NaoTube attend que tu valides… Ton mot de passe ne passe jamais par la TV.", NaoType.Meta)
                    PillButton("Annuler", { code = null }, icon = R.drawable.ic_back, focusRequester = first)
                }
                else -> {
                    NaoText("Retrouve ton YouTube sur NaoTube", NaoType.Title)
                    NaoText(
                        "Connecte ton compte Google pour avoir ton accueil personnalisé, tes abonnements, ton historique " +
                            "et tes playlists, toujours sans pub et avec SponsorBlock. " +
                            "La connexion se fait sur ton téléphone avec un code, comme l'appli YouTube des TV.",
                        NaoType.Body, Modifier.width(600.dp),
                    )
                    NaoText(
                        "NaoTube n'est pas une appli officielle de YouTube : utilise-la en connaissance de cause. " +
                            "Tu peux retirer l'accès à tout moment depuis ton compte Google.",
                        NaoType.Meta, Modifier.width(600.dp),
                    )
                    PillButton(
                        if (working) "Préparation…" else "Se connecter", { if (!working) start() },
                        icon = R.drawable.ic_person, primary = true, focusRequester = first,
                    )
                }
            }
            status?.let { NaoText(it, NaoType.Body.copy(color = accent.text)) }
        }
    }
}

@Composable
private fun Step(n: String, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Box(
            Modifier.width(22.dp).height(22.dp).background(Color(0x22FFFFFF), RoundedCornerShape(11.dp)),
            contentAlignment = Alignment.Center,
        ) { NaoText(n, NaoType.BodyStrong.copy(fontSize = 11.sp), align = TextAlign.Center) }
        NaoText(text, NaoType.Body)
    }
}

/** Lets the sign-in screen ask the other screens to load again (account changed). */
object Loaderless {
    var version by mutableStateOf(0)
        private set

    fun refreshAll() {
        version++
    }
}

// ============================================================ any page of the TV interface

/** A page of the signed-in YouTube (history, a playlist, "Mon YouTube"…). */
@Composable
fun TvBrowseScreen(browseId: String, title: String) {
    val app = NaoTubeApp.instance
    val nav = LocalNav.current
    val accent = LocalAccent.current
    val loader = rememberLoader("tv:$browseId:${Loaderless.version}") { app.tv.browse(browseId) }
    val first = remember { FocusRequester() }
    InitialFocus(first, ready = loader.state !is Load.Loading)
    val scope = rememberCoroutineScope()

    Box(Modifier.fillMaxSize()) {
        StatusCorner(Modifier.align(Alignment.TopEnd).padding(top = 22.dp, end = 32.dp))
        when (val s = loader.state) {
            Load.Loading -> Column(Modifier.padding(top = 70.dp)) { repeat(3) { ShimmerRow() } }
            is Load.Failed -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                MessagePanel("Impossible de charger « $title »", Fmt.error(s.error),
                    actionLabel = "Réessayer", onAction = { loader.reload() }, focusRequester = first)
            }
            is Load.Ok -> {
                val page = s.value
                val single = page.shelves.singleOrNull()
                if (single != null && single.channels.isEmpty() && single.playlists.isEmpty()) {
                    // One long list (history, a playlist): a grid that loads more at the end.
                    val videos = remember(page) { mutableStateListOf<VideoItem>().apply { addAll(single.videos) } }
                    var next by remember(page) { mutableStateOf(single.continuation ?: page.continuation) }
                    var loading by remember(page) { mutableStateOf(false) }
                    VideoGrid(
                        gridKey = "tvgrid:$browseId",
                        videos = videos,
                        onOpen = { openVideo(nav, it) },
                        modifier = Modifier.fillMaxSize().remembered("tvgrid", first),
                        topPadding = 32.dp,
                        onEndReached = {
                            val token = next
                            if (token != null && !loading) {
                                loading = true
                                scope.launch {
                                    runCatching { app.tv.more(token) }.onSuccess { more ->
                                        val known = videos.map { it.id }.toSet()
                                        videos.addAll(more.shelves.flatMap { it.videos }.filter { it.id !in known })
                                        next = more.shelves.firstNotNullOfOrNull { it.continuation } ?: more.continuation
                                    }.onFailure { next = null }
                                    loading = false
                                }
                            }
                        },
                        header = {
                            fullWidth("t") { NaoText(title.uppercase(), NaoType.Overline, color = accent.text) }
                            if (videos.isEmpty()) fullWidth("e") { NaoText("Rien ici pour l'instant.", NaoType.Body) }
                        },
                    )
                } else {
                    TvShelvesColumn(
                        page = page,
                        header = { item("t") { NaoText(title.uppercase(), NaoType.Overline, color = accent.text, modifier = Modifier.padding(start = 86.dp)) } },
                        firstFocus = first,
                        modifier = Modifier.fillMaxSize().padding(top = 32.dp),
                    )
                }
            }
        }
    }
}

/** The rows of a TV page, one under the other. */
@Composable
fun TvShelvesColumn(
    page: TvPage,
    modifier: Modifier = Modifier,
    firstFocus: FocusRequester? = null,
    onFocused: ((VideoItem) -> Unit)? = null,
    header: (LazyListScope.() -> Unit)? = null,
) {
    val app = NaoTubeApp.instance
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val shelves = remember(page) { mutableStateListOf<TvShelf>().apply { addAll(page.shelves) } }
    var next by remember(page) { mutableStateOf(page.continuation) }
    var loading by remember(page) { mutableStateOf(false) }
    val state = rememberLazyListState()

    LaunchedEffect(state, shelves.size) {
        snapshotFlow { (state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= state.layoutInfo.totalItemsCount - 2 }
            .collect { atEnd ->
                val token = next
                if (atEnd && token != null && !loading) {
                    loading = true
                    runCatching { app.tv.more(token) }.onSuccess { more ->
                        shelves.addAll(more.shelves)
                        next = more.continuation
                    }.onFailure { next = null }
                    loading = false
                }
            }
    }

    LazyColumn(
        state = state,
        modifier = modifier.focusGroup(),
        contentPadding = PaddingValues(bottom = 60.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        header?.invoke(this)
        itemsIndexed(shelves, key = { i, sh -> "$i-${sh.title}" }) { i, shelf ->
            Box(if (i == 0 && firstFocus != null) Modifier.remembered("tv-first", firstFocus) else Modifier) {
                TvShelfRow("tv$i", shelf, nav, onFocused, onMore = { token ->
                    scope.launch {
                        runCatching { app.tv.more(token) }.onSuccess { more ->
                            val extra = more.shelves.flatMap { it.videos }
                            val idx = shelves.indexOf(shelf)
                            if (idx >= 0 && extra.isNotEmpty()) {
                                val known = shelf.videos.map { it.id }.toSet()
                                shelves[idx] = shelf.copy(
                                    videos = shelf.videos + extra.filter { it.id !in known },
                                    continuation = more.shelves.firstNotNullOfOrNull { it.continuation },
                                )
                            }
                        }
                    }
                })
            }
        }
    }
}

@Composable
private fun TvShelfRow(
    key: String,
    shelf: TvShelf,
    nav: Navigator,
    onFocused: ((VideoItem) -> Unit)?,
    onMore: (String) -> Unit,
) {
    val title = shelf.title.ifBlank { "Pour toi" }
    when {
        shelf.videos.isNotEmpty() -> VideoRow(
            rowKey = key,
            title = title,
            videos = shelf.videos,
            onOpen = { openVideo(nav, it) },
            onFocused = onFocused,
            onEndReached = shelf.continuation?.let { token -> { onMore(token) } },
        )
        shelf.channels.isNotEmpty() -> ChannelRow(key, title, shelf.channels, onOpen = { nav.push(Screen.Channel(it)) })
        shelf.playlists.isNotEmpty() -> PlaylistRow(key, title, shelf.playlists) {
            nav.push(Screen.TvBrowse(it.browseId, it.title))
        }
    }
}

@Composable
private fun PlaylistRow(key: String, title: String, playlists: List<PlaylistItem>, onOpen: (PlaylistItem) -> Unit) {
    Column(Modifier.focusGroup(), verticalArrangement = Arrangement.spacedBy(11.dp)) {
        NaoText(title, NaoType.Row, Modifier.padding(start = 86.dp))
        LazyRow(
            modifier = Modifier.fillMaxWidth().focusRestorer(),
            contentPadding = PaddingValues(start = 86.dp, end = 48.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(15.dp),
        ) {
            itemsIndexed(playlists, key = { i, p -> "$i-${p.browseId}" }) { i, p ->
                RowItem(i == playlists.lastIndex) {
                    Column(Modifier.width(CardWidth), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        FocusSurface(
                            onClick = { onOpen(p) },
                            modifier = Modifier.width(CardWidth).height(CardWidth * (9f / 16f)).remembered("$key/$i"),
                            shape = RoundedCornerShape(9.dp),
                            focusedScale = 1.07f,
                        ) {
                            NetImage(p.thumbnail, Modifier.matchParentSize())
                            p.countText?.let {
                                DurationBadge(it, Modifier.align(Alignment.BottomEnd).padding(6.dp))
                            }
                        }
                        NaoText(p.title, NaoType.CardTitle, maxLines = 2)
                        p.channelName?.let { NaoText(it, NaoType.CardMeta, maxLines = 1) }
                    }
                }
            }
        }
    }
}

/** Spacer kept for layouts that need the rows to start lower. */
@Composable
fun TvTopSpace() = Spacer(Modifier.height(8.dp))
