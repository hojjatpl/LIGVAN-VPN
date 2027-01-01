package ir.hojjat.aethervpn.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.togetherWith
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selectableGroup
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.hojjat.aethervpn.Ui
import ir.hojjat.aethervpn.ui.components.SmoothSparkline
import ir.hojjat.aethervpn.ui.icons.LigvanIcon
import ir.hojjat.aethervpn.ui.icons.LigvanIcons
import ir.hojjat.aethervpn.ui.theme.LigvanMotion
import ir.hojjat.aethervpn.ui.theme.LigvanTheme
import ir.hojjat.aethervpn.ui.theme.LigvanTokens
import ir.hojjat.aethervpn.ui.theme.LigvanType
import ir.hojjat.aethervpn.ui.theme.motionTween
import ir.hojjat.aethervpn.ui.theme.reducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/**
 * Immutable snapshot pushed from MainActivity (Java owns all logic).
 * Dotted globe + orbit rings + solid route arc, drawn and
 * animated in code (GlobeCanvas,
 * no background photo), real UI overlaid.
 * Every number is real: exit IP from verified trace, session from
 * connected/connecting timestamps, ping = last measured location
 * test for this provider/country ("—" when never measured), speeds
 * from UID throughput converted to Mbps.
 */
data class HomeUiState(
    val dark: Boolean = false,
    val english: Boolean = false,
    /** 0 disconnected, 1 connecting, 2 connected, 3 error */
    val status: Int = 0,
    val statusText: String = "",
    val helperText: String = "",
    val helperIsError: Boolean = false,
    val tagline: String = "",
    val powerDesc: String = "",
    val powerStateDesc: String = "",
    val helperDesc: String = "",
    val locationDesc: String = "",
    val showLocation: Boolean = true,
    val canPick: Boolean = true,
    /** ISO country code for the flag image; "" = auto/globe. */
    val flag: String = "",
    /**
     * Country the globe centres on: selected while connecting,
     * verified exit only once connected; "" = unknown/no hotspot.
     */
    val globeFlag: String = "",
    val locationTitle: String = "",
    val locationSub: String = "",
    val badge: String = "",
    val autoBadge: String? = null,
    val averageLabel: String = "",
    val volumeLabel: String = "",
    val averageValue: String = "—",
    val volumeValue: String = "—",
    val averageDesc: String = "",
    val volumeDesc: String = "",
    val navSettings: String = "Settings",
    // v2.03 reference fields (real data only, "—" when unknown).
    val providerText: String = "",
    val exitIp: String = "",
    val ipLabel: String = "",
    val pingLabel: String = "",
    val pingText: String = "—",
    val sessionLabel: String = "",
    val sessionText: String = "—",
    val secureTagline: String = "",
    val averageDisplay: String = "—",
    val volumeDisplay: String = "—",
    /** Instant combined throughput (bytes/sec) feeding the
     *  subtle average-speed chart trend; the number itself is
     *  the real session average from MainActivity. */
    val averageBps: Float = 0f,
    /** Increments on every real speed sample (500ms ticker), so
     *  the chart advances even when the rounded label repeats. */
    val speedSeq: Long = 0L,
)

/**
 * One concrete server inside a country (v2.21 tree). [id] is the
 * full selection-callback id "provider:CC|serverKey" — the same
 * id MainActivity.selectRow parses and persists. Ping is measured
 * only (location_pings_<provider> key "CC|serverKey"); untested
 * and tested-no-answer both render —, never an invented number.
 */
data class LocationServerUi(
    val id: String,
    val name: String,
    val sub: String = "",
    val selected: Boolean = false,
    val pingMs: Long? = null,
    val pingText: String = "",
    /** 0 untested, 1 testing, 2 measured, 3 no answer. */
    val pingState: Int = 0,
    val badge: String = "",
    val searchText: String = "",
)

data class LocationRowUi(
    val id: String,
    val flag: String,
    val name: String,
    val sub: String,
    val selected: Boolean,
    /** Measured ping only; null when untested/no answer/auto. */
    val pingMs: Long? = null,
    val pingText: String = "",
    /** 0 untested, 1 testing, 2 measured, 3 no answer, 4 auto. */
    val pingState: Int = 0,
    val badge: String = "",
    val searchText: String = "",
    val auto: Boolean = false,
    /** Servers under this country, best measured ping first;
     *  empty = no expand arrow (auto row, or no server list
     *  cached yet for this provider/country). */
    val servers: List<LocationServerUi> = emptyList(),
)

data class LocationSheetUi(
    val title: String,
    val warpTitle: String,
    val warpSub: String,
    val warpSelected: Boolean,
    val showSegmented: Boolean,
    val segmentIndex: Int,
    val segmentLabels: List<String>,
    val rows: List<LocationRowUi>,
    val emptyHint: String?,
    val subtitle: String = "",
    val closeDesc: String = "",
    val providerLabel: String = "",
    val emptyActionLabel: String = "",
    val segmentIds: List<String> = emptyList(),
    val currentSegmentIndex: Int = -1,
    val searchHint: String = "",
    val clearSearchDesc: String = "",
    val testLabel: String = "",
    val testingLabel: String = "",
    val testDesc: String = "",
    val testing: Boolean = false,
    val canTest: Boolean = true,
    val testMessage: String = "",
    val pingHint: String = "",
    val warpPingMs: Long? = null,
    val warpPingText: String = "",
    val warpPingState: Int = 0,
    val warpActionLabel: String = "",
    val currentLabel: String = "",
    val fastestLabel: String = "",
    val noAnswerDesc: String = "",
    val untestedDesc: String = "",
    val testingDesc: String = "",
    val selectedDesc: String = "",
    val emptySearchTitle: String = "",
    val emptySearchHint: String = "",
    /** Expand/collapse arrow descriptions (country -> servers). */
    val expandDesc: String = "",
    val collapseDesc: String = "",
)

interface HomeCallbacks {
    fun onPower()
    fun onLocationCard()
    fun onSelectWarp()
    fun onSelectRow(id: String)
    fun onSegment(index: Int)
    fun onTestLocations()
    fun onDismissSheet()
    fun onOpenSettings()
}

/** Holds Compose state; MainActivity pushes snapshots into it. */
class HomeHost {
    val state = mutableStateOf(HomeUiState())
    val sheet = mutableStateOf<LocationSheetUi?>(null)
    val averageSamples = androidx.compose.runtime.mutableStateListOf<Float>()
    // Last ticker sample committed to the lists above. Lives in
    // the host (not SpeedCard remember) so leaving/returning to
    // Home neither re-adds the same sample nor resets the
    // sparkline scroll sequence.
    val committedSpeedSeq = mutableStateOf(0L)
    val scrollTopRequest = mutableStateOf(0)
}

@Composable
fun HomeContent(
    host: HomeHost,
    cb: HomeCallbacks,
) {
    // Read here, not in the shell: a 500ms ticker push then
    // recomposes only Home, and the primitive-parameter
    // sections below skip unless their own inputs changed.
    val s = host.state.value
    val sheet = host.sheet.value
    val onPower = remember(cb) { { cb.onPower() } }
    val onSettings = remember(cb) { { cb.onOpenSettings() } }
    val onLocation = remember(cb) { { cb.onLocationCard() } }

    Box(
        Modifier.fillMaxSize()
            .semantics { isTraversalGroup = true }
    ) {
        FlatBackground(s.dark)
        // v2.05: Home never scrolls. The globe takes whatever
        // height is left between the header/status and the cards
        // (above the floating dock), and chrome/cards compact on
        // short screens or large fonts, so everything fits one
        // screen at every size.
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val fontScale = LocalDensity.current.fontScale
            val landscape = maxWidth > maxHeight && maxWidth >= 640.dp
            val compact = maxHeight < 880.dp || fontScale > 1.05f
            val veryCompact = maxHeight < 720.dp || fontScale > 1.25f
            // v2.17: no bottom navigation; only a small
            // breathing margin under the cards.
            val dockReserve = 12.dp
            if (landscape) {
                Row(
                    Modifier.fillMaxSize()
                        .navigationBarsPadding()
                        .padding(bottom = dockReserve),
                ) {
                    Column(
                        Modifier.weight(0.44f).fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        TopBar(s.dark, s.navSettings,
                            onSettings,
                            Modifier.fillMaxWidth(), compact = true)
                        StatusPill(s.status, s.statusText, s.dark,
                            compact = true)
                        GlobePower(
                            s.status, s.dark, s.globeFlag,
                            s.powerDesc, s.powerStateDesc, onPower,
                            Modifier.fillMaxWidth().weight(1f),
                            // v2.23: the sheet covers 94% of
                            // Home; pause the globe loop behind
                            // it instead of rendering at vsync.
                            paused = sheet != null,
                        )
                    }
                    Column(
                        Modifier.weight(0.56f).fillMaxHeight()
                            .statusBarsPadding()
                            .padding(
                                start = 8.dp, end = 20.dp,
                                top = 10.dp, bottom = 4.dp,
                            ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        LocationSessionBlock(
                            s.status, s.dark, s.english, s.locationTitle,
                            s.secureTagline, s.helperText, s.helperIsError,
                            s.helperDesc, s.sessionText, s.sessionLabel,
                            compact = 2)
                        Spacer(Modifier.height(10.dp))
                        HomeCards(
                            s, onLocation, host, compact = true,
                        )
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxSize()
                        .navigationBarsPadding()
                        .padding(bottom = dockReserve),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(
                        Modifier.widthIn(max = LigvanTokens.contentMaxWidth)
                            .fillMaxWidth().fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        TopBar(s.dark, s.navSettings,
                            onSettings,
                            Modifier.fillMaxWidth(), compact = compact)
                        Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
                        StatusPill(s.status, s.statusText, s.dark,
                            compact = compact)
                        GlobePower(
                            s.status, s.dark, s.globeFlag,
                            s.powerDesc, s.powerStateDesc, onPower,
                            Modifier.fillMaxWidth().weight(1f),
                            // v2.23: the sheet covers 94% of
                            // Home; pause the globe loop behind
                            // it instead of rendering at vsync.
                            paused = sheet != null,
                        )
                        LocationSessionBlock(
                            s.status, s.dark, s.english, s.locationTitle,
                            s.secureTagline, s.helperText, s.helperIsError,
                            s.helperDesc, s.sessionText, s.sessionLabel,
                            Modifier.padding(horizontal = 20.dp),
                            compact = when {
                                veryCompact -> 2
                                compact -> 1
                                else -> 0
                            },
                        )
                        Spacer(Modifier.height(if (compact) 6.dp else 8.dp))
                        Column(Modifier.padding(horizontal = 18.dp)) {
                            HomeCards(
                                s, onLocation, host, compact = compact,
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                    }
                }
            }
        }
    }
    if (sheet != null) ChooseLocationSheet(sheet, cb)
}

@Composable
private fun HomeCards(
    s: HomeUiState,
    onLocation: () -> Unit,
    host: HomeHost,
    compact: Boolean = false,
) {
    AnimatedVisibility(
        visible = s.showLocation,
        enter = fadeIn(motionTween(LigvanMotion.standardMillis)) +
            expandVertically(motionTween(LigvanMotion.standardMillis)),
        exit = fadeOut(motionTween(LigvanMotion.fastMillis)) +
            shrinkVertically(motionTween(LigvanMotion.fastMillis)),
    ) {
        Column {
            LocationCard(
                s.dark, s.english, s.canPick, s.flag, s.locationTitle,
                s.providerText, s.badge, s.ipLabel, s.exitIp,
                s.pingLabel, s.pingText, s.locationDesc, onLocation,
                Modifier.semantics { traversalIndex = 4f },
                compact = compact,
            )
            Spacer(Modifier.height(if (compact) 6.dp else 9.dp))
        }
    }
    SpeedCard(
        s, host,
        Modifier.semantics { traversalIndex = 5f },
        compact = compact,
    )
}

/** v2.48 Night Pass canvas: flat paper/ink + static route
 *  contours (drawn once in drawWithCache, zero per-frame cost).
 *  No blur, no shader, no colour ramp. */
@Composable
private fun FlatBackground(dark: Boolean) {
    val colors = LigvanTheme.colors
    Box(
        Modifier.fillMaxSize().clearAndSetSemantics { }
            .background(colors.canvas)
            .drawWithCache {
                val contour = if (dark) Color(0xFF2A3A36)
                    else Color(0xFFD7E8E3)
                val node = if (dark) Color(0xFF2A3A36)
                    else Color(0xFFC9DDD9)
                onDrawBehind {
                    // Concentric route contours rising from the
                    // bottom-start corner, like a valley map.
                    val cx = size.width * 0.08f
                    val cy = size.height * 1.02f
                    var r = size.width * 0.35f
                    while (r < size.width * 1.5f) {
                        drawCircle(contour, radius = r,
                            center = Offset(cx, cy),
                            style = Stroke(width = 1.2f))
                        r += size.width * 0.22f
                    }
                    // Sparse survey nodes on the contours.
                    var seed = 987654L
                    fun rnd(): Float {
                        seed = (seed * 1103515245L + 12345L) and 0x7fffffffL
                        return seed / 2147483648f
                    }
                    repeat(26) {
                        drawCircle(node, radius = 2.2f,
                            center = Offset(rnd() * size.width,
                                rnd() * size.height * 0.7f))
                    }
                }
            }
    )
}

private val bitmapCache =
    android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(24)

/**
 * Cached, downsampled asset bitmap. v2.23: the decode itself
 * runs on Dispatchers.IO — even downsampled, decoding flags
 * (640x480, shown at ~40dp, decoded at 1/4) and the logo in
 * composition put asset I/O + decode on the main thread for
 * every newly composed row. A cache hit is returned
 * synchronously (no flash on revisit); a miss shows the
 * caller's placeholder until the bitmap lands, then it is
 * cached by path for every later composition.
 */
@Composable
private fun AssetBitmap(path: String): androidx.compose.ui.graphics.ImageBitmap? {
    val context = LocalContext.current
    val cached = remember(path) { bitmapCache.get(path) }
    // v2.49 (Hojjat's phone, 2027-01-01): keyed by path. An
    // unkeyed produceState keeps the PREVIOUS bitmap when the
    // path changes and the producer only filled a null value,
    // so selecting Netherlands renamed the Home card while
    // the US flag stayed until connection. A new path now
    // starts from its own cache entry (or the placeholder),
    // never from another country's flag.
    val state = key(path) {
        produceState(cached, path) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                bitmapCache.get(path) ?: try {
                    val opts =
                        android.graphics.BitmapFactory.Options().apply {
                            inSampleSize = 4
                        }
                    context.assets.open(path).use {
                        android.graphics.BitmapFactory
                            .decodeStream(it, null, opts)
                            ?.asImageBitmap()
                    }?.also { bitmapCache.put(path, it) }
                } catch (e: Exception) {
                    null
                }
            }
        }
        }
    }
    return state.value
}

/** Flat solid glass surface + border, palette tokens. */
private fun glassSurface(dark: Boolean): Color =
    if (dark) Color(0xF20D0D0D) else Color(0xF2FFFFFF)

private fun glassBorder(dark: Boolean): Color =
    if (dark) Color(0xFF1A2422) else Color(0xFFC9DDD9)

@Composable
private fun TopBar(dark: Boolean, settingsDesc: String, onSettings: () -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    val colors = LigvanTheme.colors
    Row(
        modifier.fillMaxWidth().statusBarsPadding()
            .padding(start = 20.dp, end = 20.dp,
                top = if (compact) 6.dp else 8.dp,
                bottom = if (compact) 2.dp else 4.dp)
            .semantics { traversalIndex = 0f },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(1f)
                .clearAndSetSemantics { }
        ) {
            // Wordmark stays LTR Latin in both languages (reference).
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Ltr
            ) {
                Column {
                    Text(
                        "LIGVAN",
                        color = colors.textPrimary,
                        fontSize = 17.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = 4.sp, maxLines = 1,
                    )
                    Text(
                        "VPN \u25CF",
                        color = colors.accentText,
                        fontSize = 10.5.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = 6.sp, maxLines = 1,
                    )
                }
            }
        }
        GlassCircleButton(
            desc = settingsDesc, stateDesc = "",
            onClick = onSettings, dot = false,
        ) {
            LigvanIcon(
                LigvanIcons.SettingsRegular, contentDescription = null,
                tint = colors.textPrimary,
                modifier = Modifier.size(20.dp),
            )
        }
        // v2.49: no light/dark toggle on Home (Hojjat); the
        // theme lives in Settings, this corner is Settings only.
    }
}
@Composable
private fun GlassCircleButton(
    desc: String,
    stateDesc: String,
    onClick: () -> Unit,
    dot: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = LigvanTheme.colors
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        modifier.size(44.dp).clip(RoundedCornerShape(15.dp))
            .clickable(
                interactionSource = interaction,
                indication = androidx.compose.foundation.LocalIndication.current,
            ) { onClick() }
            .semantics {
                contentDescription = desc
                if (stateDesc.isNotEmpty()) stateDescription = stateDesc
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(42.dp).clip(RoundedCornerShape(15.dp))
                .background(glassSurface(sDark()))
                .border(
                    if (focused) 2.dp else 1.dp,
                    if (focused) colors.accentIcon else glassBorder(sDark()),
                    RoundedCornerShape(15.dp),
                ),
            contentAlignment = Alignment.Center,
        ) { content() }
        if (dot) {
            Box(
                Modifier.align(Alignment.TopEnd)
                    .offset(x = (-5).dp, y = 4.dp)
                    .size(8.dp).clip(CircleShape)
                    .background(colors.accent)
                    .clearAndSetSemantics { }
            )
        }
    }
}

@Composable
private fun sDark(): Boolean = LigvanTheme.colors.isDark

/** v2.48: status is the editorial headline of Home — one big
 *  word, a state bar + node on the route line. Live region and
 *  honest state colours preserved; connecting is amber, only
 *  verified-connected earns brat/success. */
@Composable
private fun StatusPill(statusIn: Int, statusText: String, dark: Boolean, compact: Boolean = false) {
    val colors = LigvanTheme.colors
    val reduced = reducedMotion
    val pulse = remember { Animatable(1f) }
    LaunchedEffect(statusIn, reduced) {
        if (statusIn == 1 && !reduced) {
            pulse.snapTo(0.35f)
            pulse.animateTo(1f, infiniteRepeatable(
                tween(LigvanMotion.pulseMillis), RepeatMode.Reverse))
        } else pulse.animateTo(1f, tween(LigvanMotion.fastMillis))
    }
    val stateColor = when (statusIn) {
        2 -> colors.successIcon
        1 -> colors.connecting
        3 -> colors.errorText
        else -> colors.statusDisconnected
    }
    Crossfade(
        targetState = statusIn to statusText,
        animationSpec = motionTween(LigvanMotion.standardMillis),
        label = "statusHeadline",
    ) { (status, text) ->
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 20.dp,
                    vertical = if (compact) 2.dp else 4.dp)
                .semantics {
                    traversalIndex = 1f
                    liveRegion = LiveRegionMode.Polite
                    contentDescription = text
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.width(5.dp)
                    .height(if (compact) 34.dp else 42.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(stateColor)
                    .clearAndSetSemantics { }
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).clearAndSetSemantics { }) {
                Text(
                    text, color = colors.textPrimary,
                    fontSize = if (compact) 24.sp else 29.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = if (compact) 30.sp else 36.sp,
                    maxLines = 2,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(8.dp)
                            .graphicsLayer {
                                alpha = if (status == 1) pulse.value else 1f
                            }
                            .clip(CircleShape)
                            .background(stateColor)
                    )
                    Spacer(Modifier.width(7.dp))
                    Box(
                        Modifier.weight(1f).height(1.5.dp)
                            .background(colors.cardBorder)
                    )
                    Spacer(Modifier.width(7.dp))
                    Box(
                        Modifier.size(5.dp).clip(CircleShape)
                            .background(colors.cardBorder)
                    )
                }
            }
        }
    }
}

/**
 * Code-drawn animated dotted globe (GlobeCanvas, no photo) with
 * the flat power button just below its centre, as in the
 * approved light/dark references.
 */
@Composable
private fun GlobePower(status: Int, dark: Boolean, globeFlag: String, powerDesc: String, powerStateDesc: String, onPower: () -> Unit, modifier: Modifier = Modifier, paused: Boolean = false) {
    BoxWithConstraints(modifier) {
        // Fit the globe into whatever height the one-screen
        // layout left for it; width caps at the reference size.
        val w = minOf(maxWidth, 520.dp, maxHeight * 0.99f)
        val imgH = w * (800f / 795f)
        val canvasTop = ((maxHeight - imgH) / 2).coerceAtLeast(0.dp)
        val powerSize = minOf(118.dp, maxOf(60.dp, w * 0.30f), maxHeight * 0.95f)
        val globeAlpha = animateFloatAsState(
            targetValue = when (status) {
                2 -> 1f
                1 -> 1f
                3 -> 0.92f
                else -> 0.98f
            },
            animationSpec = motionTween(LigvanMotion.heroMillis),
            label = "globeAlpha",
        )
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            GlobeCanvas(
                dark = dark, status = status, flagCode = globeFlag,
                alpha = globeAlpha, paused = paused,
                modifier = Modifier.offset(y = canvasTop)
                    .size(width = w, height = imgH),
            )
            // Power centre at 52.5% of the globe height, just
            // below its centre (51.5%), matching the references.
            // The centred country's hotspot sits above it.
            PowerButton(
                status, dark, powerDesc, powerStateDesc, onPower,
                powerSize = powerSize,
                modifier = Modifier.align(Alignment.TopCenter)
                    .offset(y = canvasTop + imgH * 0.525f - powerSize / 2)
                    .semantics { traversalIndex = 2f },
            )
        }
    }
}

@Composable
private fun PowerButton(
    status: Int,
    dark: Boolean,
    powerDesc: String,
    powerStateDesc: String,
    onPower: () -> Unit,
    powerSize: androidx.compose.ui.unit.Dp = 124.dp,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    val reduced = reducedMotion
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val haptics = LocalHapticFeedback.current
    val scaleState = animateFloatAsState(
        targetValue = if (pressed) LigvanTokens.pressScalePower else 1f,
        animationSpec = if (reduced) tween(LigvanMotion.reducedMillis)
            else LigvanMotion.pressSpring(),
        label = "powerPress",
    )
    // Connecting arc (HA-61/HA-11 preserved): spins while connecting,
    // sweeps closed on verified connect, static under Reduced Motion.
    val arcAngle = remember { Animatable(-90f) }
    val arcAlpha = remember { Animatable(0f) }
    val arcSweep = remember { Animatable(100f) }
    var previousStatus by remember { mutableStateOf(status) }
    LaunchedEffect(status, reduced) {
        val was = previousStatus
        previousStatus = status
        when {
            status == 1 -> {
                arcSweep.snapTo(100f)
                arcAlpha.animateTo(
                    1f,
                    tween(
                        if (reduced) LigvanMotion.reducedMillis
                        else LigvanMotion.standardMillis
                    ),
                )
            }
            was == 1 && status == 2 && !reduced -> {
                arcSweep.animateTo(360f, tween(LigvanMotion.standardMillis + 120))
                arcAlpha.animateTo(0f, tween(LigvanMotion.standardMillis))
            }
            else -> arcAlpha.animateTo(
                0f,
                tween(
                    if (reduced) LigvanMotion.reducedMillis
                    else LigvanMotion.fastMillis
                ),
            )
        }
    }
    LaunchedEffect(status, reduced) {
        if (status == 1 && !reduced) {
            arcAngle.snapTo(-90f)
            arcAngle.animateTo(
                270f,
                infiniteRepeatable(
                    tween(LigvanMotion.arcMillis, easing = LigvanMotion.linearEasing),
                    RepeatMode.Restart,
                ),
            )
        } else arcAngle.snapTo(-90f)
    }
    val colorSpec = motionTween<Color>(LigvanMotion.standardMillis)
    val haloState = animateColorAsState(
        targetValue = when (status) {
            1, 2 -> colors.powerHaloActive
            3 -> colors.powerHaloError
            else -> colors.powerHaloNeutral
        },
        animationSpec = colorSpec, label = "powerHalo",
    )
    // v2.28: power rings follow the state like the globe —
    // neutral while disconnected, green connecting/connected,
    // red on error.
    val ringColorState = animateColorAsState(
        targetValue = when (status) {
            2 -> colors.accentIcon
            1 -> colors.connecting
            3 -> colors.errorText
            else -> colors.textMuted
        },
        animationSpec = colorSpec, label = "powerRing",
    )
    val iconTintState = animateColorAsState(
        targetValue = when (status) {
            // Brat fill is earned only by verified traffic:
            // connected = ink/white glyph on neutral centre,
            // emerald rings carry the state; connecting apricot.
            2 -> colors.textPrimary
            1 -> colors.connecting
            3 -> colors.errorText
            else -> colors.textSecondary
        },
        animationSpec = colorSpec, label = "powerIcon",
    )
    Box(
        modifier.size(powerSize)
            .graphicsLayer {
                scaleX = scaleState.value
                scaleY = scaleState.value
            }
            .shadow(
                elevation = 6.dp, shape = CircleShape, clip = false,
                ambientColor = haloState.value, spotColor = haloState.value,
            )
            .clip(CircleShape)
            .background(colors.powerSurface)
            .border(
                if (focused) 2.5.dp else 2.dp,
                if (focused) colors.accentIcon
                else ringColorState.value.copy(alpha = 0.65f),
                CircleShape,
            )
            .clickable(interactionSource = interaction, indication = null) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onPower()
            }
            .semantics {
                contentDescription = powerDesc
                stateDescription = powerStateDesc
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        // Minimal double ring (approved mockup): one inner
        // hairline ring, neutral centre, no tick dial.
        Box(
            Modifier.fillMaxSize().padding(powerSize * 0.11f)
                .clip(CircleShape)
                .background(colors.card)
                .border(
                    1.5.dp,
                    ringColorState.value.copy(alpha = 0.55f),
                    CircleShape,
                )
                .clearAndSetSemantics { }
        )
        Canvas(Modifier.fillMaxSize()) {
            if (arcAlpha.value > 0.01f) {
                val stroke = 3.dp.toPx()
                val inset = stroke / 2f + 4.dp.toPx()
                val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
                drawArc(
                    color = colors.connecting.copy(alpha = 0.18f * arcAlpha.value),
                    startAngle = 0f, sweepAngle = 360f, useCenter = false,
                    topLeft = Offset(inset, inset), size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawArc(
                    color = colors.connecting.copy(alpha = arcAlpha.value),
                    startAngle = arcAngle.value, sweepAngle = arcSweep.value,
                    useCenter = false,
                    topLeft = Offset(inset, inset), size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
        LigvanIcon(
            LigvanIcons.Power, contentDescription = null,
            tint = iconTintState.value,
            modifier = Modifier.size(powerSize * 0.34f),
        )
    }
}

/** Location line + ENCRYPTED tagline / helper + session time. */
@Composable
private fun LocationSessionBlock(status: Int, dark: Boolean, english: Boolean, locationTitle: String, secureTagline: String, helperText: String, helperIsError: Boolean, helperDesc: String, sessionText: String, sessionLabel: String, modifier: Modifier = Modifier, compact: Int = 0) {
    val colors = LigvanTheme.colors
    Column(
        modifier.fillMaxWidth()
            .semantics {
                traversalIndex = 3f
                if (helperDesc.isNotEmpty()) {
                    contentDescription = helperDesc
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(if (compact > 0) 2.dp else 4.dp))
        if (status == 2) {
            Text(
                secureTagline,
                color = colors.accentText,
                fontSize = 10.sp, fontWeight = FontWeight.Bold,
                letterSpacing = if (english) 2.sp else 0.4.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics { },
            )
        } else if (status != 2) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.clearAndSetSemantics { },
            ) {
                if (helperIsError) {
                    LigvanIcon(
                        LigvanIcons.Info, contentDescription = null,
                        tint = colors.errorText,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                }
                Text(
                    helperText,
                    color = if (helperIsError) colors.errorText
                        else colors.textSecondary,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    maxLines = if (compact >= 2) 1 else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        Spacer(Modifier.height(if (compact > 0) 4.dp else 8.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.clearAndSetSemantics { },
        ) {
            // Ticket perforation: dashed stub line either side
            // of the session clock (static dots, no animation).
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                repeat(7) {
                    Box(Modifier.size(3.dp).clip(CircleShape)
                        .background(colors.cardBorder))
                }
            }
            Spacer(Modifier.width(14.dp))
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Ltr
            ) {
                Text(
                    sessionText, color = colors.textPrimary,
                    fontSize = 19.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                repeat(7) {
                    Box(Modifier.size(3.dp).clip(CircleShape)
                        .background(colors.cardBorder))
                }
            }
        }
        Text(
            sessionLabel,
            color = colors.textSecondary,
            fontSize = 9.5.sp, fontWeight = FontWeight.Bold,
            letterSpacing = if (english) 2.2.sp else 0.4.sp,
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

@Composable
private fun GlassCard(
    dark: Boolean,
    modifier: Modifier = Modifier,
    ink: Boolean = false,
    onClick: (() -> Unit)? = null,
    contentDescription: String? = null,
    role: Role? = null,
    content: @Composable () -> Unit,
) {
    val colors = LigvanTheme.colors
    // Ticket corners: generous top, one cut corner bottom-end.
    val shape = RoundedCornerShape(
        topStart = 26.dp, topEnd = 26.dp,
        bottomStart = 26.dp, bottomEnd = 10.dp)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val reduced = reducedMotion
    val scaleState = animateFloatAsState(
        targetValue = if (pressed && onClick != null)
            LigvanTokens.pressScaleCard else 1f,
        animationSpec = if (reduced) tween(LigvanMotion.reducedMillis)
            else LigvanMotion.pressSpring(),
        label = "glassCardPress",
    )
    val haptics = LocalHapticFeedback.current
    Box(
        modifier.fillMaxWidth()
            .graphicsLayer {
                scaleX = scaleState.value
                scaleY = scaleState.value
            }
            .shadow(
                elevation = 3.dp,
                shape = shape, clip = false,
                ambientColor = colors.shadow,
                spotColor = colors.shadow,
            )
            .clip(shape)
            .background(if (ink) colors.inkStrip else glassSurface(dark))
            .border(
                if (focused && onClick != null) 2.dp else 1.dp,
                if (focused && onClick != null) colors.accentIcon
                else if (ink) colors.inkStrip else glassBorder(dark),
                shape,
            )
            .then(
                if (onClick != null) Modifier.clickable(
                    interactionSource = interaction, indication = null,
                ) {
                    haptics.performHapticFeedback(
                        HapticFeedbackType.TextHandleMove)
                    onClick()
                } else Modifier
            )
            .then(
                if (contentDescription != null) Modifier.semantics {
                    this.contentDescription = contentDescription
                    if (role != null) this.role = role
                } else Modifier
            )
    ) { content() }
}

/**
 * Location card (v2.28: noticeably bigger, two rows so nothing
 * truncates): flag + country/provider + chevron on top, real
 * IP and real ping full-width below. The globe (weight) gives
 * up the height, so Home still fits one screen.
 */
@Composable
private fun LocationCard(dark: Boolean, english: Boolean, canPick: Boolean, flag: String, locationTitle: String, providerText: String, badge: String, ipLabel: String, exitIp: String, pingLabel: String, pingText: String, locationDesc: String, onLocation: () -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    val colors = LigvanTheme.colors
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val flagSize = if (compact) 48.dp else 54.dp
    GlassCard(
        dark, modifier = modifier,
        onClick = if (canPick) onLocation else null,
        contentDescription = locationDesc,
        role = if (canPick) Role.Button else null,
    ) {
        Column(
            Modifier.fillMaxWidth()
                .padding(
                    horizontal = 16.dp,
                    vertical = if (compact) 9.dp else 11.dp,
                )
                .clearAndSetSemantics { },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(width = flagSize + 10.dp, height = flagSize)
                        .clip(RoundedCornerShape(15.dp))
                        .border(1.5.dp, glassBorder(dark),
                            RoundedCornerShape(15.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (flag.length == 2) {
                        FlagImage(
                            flag,
                            Modifier.size(width = flagSize + 10.dp,
                                height = flagSize)
                                .clip(RoundedCornerShape(15.dp)),
                            cropCircle = true,
                        )
                    } else {
                        LigvanIcon(
                            LigvanIcons.Globe, contentDescription = null,
                            tint = colors.accentIcon,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
                Column(
                    Modifier.weight(1f)
                        .padding(start = 14.dp, end = 10.dp)
                ) {
                    Text(
                        locationTitle, color = colors.textPrimary,
                        fontSize = if (compact) 16.5.sp else 17.5.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 23.sp, maxLines = 2,
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LigvanIcon(
                            LigvanIcons.Shield, contentDescription = null,
                            tint = colors.accentIcon,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            remember(providerText, badge) {
                                listOf(providerText, badge)
                                    .filter { it.isNotEmpty() }
                                    .joinToString(" \u2022 ")
                            },
                            color = colors.textSecondary,
                            fontSize = 13.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (canPick) {
                    Box(
                        Modifier.size(40.dp).clip(RoundedCornerShape(13.dp))
                            .background(colors.accent)
                            .border(1.dp, colors.accent,
                                RoundedCornerShape(13.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        LigvanIcon(
                            LigvanIcons.Chevron, contentDescription = null,
                            tint = colors.onAccent,
                            mirrorInRtl = false,
                            modifier = Modifier.size(19.dp)
                                .graphicsLayer(scaleX = if (ltr) -1f else 1f),
                        )
                    }
                }
            }
            Spacer(Modifier.height(if (compact) 8.dp else 9.dp))
            // Perforated ticket tear-line between route and stub.
            Row(
                Modifier.fillMaxWidth().clearAndSetSemantics { },
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                repeat(28) {
                    Box(Modifier.size(3.dp).clip(CircleShape)
                        .background(colors.cardBorder))
                }
            }
            Spacer(Modifier.height(if (compact) 8.dp else 9.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        ipLabel, color = colors.textSecondary,
                        fontSize = 10.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = if (english) 1.sp else 0.sp,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(2.dp))
                    CompositionLocalProvider(
                        LocalLayoutDirection provides LayoutDirection.Ltr
                    ) {
                        Text(
                            exitIp.ifEmpty { "\u2014" },
                            color = colors.textPrimary,
                            fontSize = 14.5.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, softWrap = false,
                        )
                    }
                }
                Box(
                    Modifier.width(1.dp).height(32.dp)
                        .background(glassBorder(dark))
                )
                Column(Modifier.padding(start = 16.dp)) {
                    Text(
                        pingLabel, color = colors.textSecondary,
                        fontSize = 10.sp, fontWeight = FontWeight.Bold,
                        letterSpacing = if (english) 1.sp else 0.sp,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(2.dp))
                    CompositionLocalProvider(
                        LocalLayoutDirection provides LayoutDirection.Ltr
                    ) {
                        Text(
                            pingText, color = colors.textPrimary,
                            fontSize = 14.5.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

/** One flat card: session average speed (subtle chart) |
 *  session data volume (no chart, Hojjat 2027-01-01). */
@Composable
private fun SpeedCard(
    s: HomeUiState,
    host: HomeHost,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val colors = LigvanTheme.colors
    val averageSamples = host.averageSamples
    // Real raw samples only, one per ticker sample (speedSeq),
    // committed atomically with committedSpeedSeq so sparklines
    // animate exactly once per tick (even at constant speed).
    LaunchedEffect(s.speedSeq, s.status) {
        if (s.status == 2 && s.speedSeq > 0L) {
            if (host.committedSpeedSeq.value != s.speedSeq) {
                averageSamples.add(s.averageBps.coerceAtLeast(0f))
                while (averageSamples.size > 17) averageSamples.removeAt(0)
                host.committedSpeedSeq.value = s.speedSeq
            }
        } else if (s.status != 2) {
            if (averageSamples.isNotEmpty()) averageSamples.clear()
            host.committedSpeedSeq.value = 0L
        }
    }
    val committedSeq = host.committedSpeedSeq.value
    val averageList = remember(committedSeq) { averageSamples.toList() }
    GlassCard(s.dark, modifier = modifier, ink = true) {
        // Fixed height, never heightIn(min): a fillMaxHeight child
        // inside a min-height Row claims the whole column height,
        // starving the weighted globe to zero (v2.06 screenshot).
        // Heights stay 64/80 (not the prompt's 68/84): Home is
        // no-scroll and the globe takes the remainder.
        Row(
            Modifier.fillMaxWidth().height(if (compact) 64.dp else 80.dp)
                .clearAndSetSemantics { },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SpeedHalf(
                label = s.averageLabel, display = s.averageDisplay,
                icon = LigvanIcons.Lightning,
                accent = if (s.dark) colors.downloadLine else colors.accent,
                samples = averageList, sampleSeq = committedSeq,
                minScale = 16_384f,
                active = s.status == 2, english = s.english, compact = compact,
                modifier = Modifier.weight(1f).fillMaxHeight()
                    .semantics { contentDescription = s.averageDesc },
            )
            Box(
                Modifier.width(1.dp)
                    .height(if (compact) 36.dp else 52.dp)
                    .background(colors.onInkStripMuted.copy(alpha = 0.35f))
            )
            SpeedHalf(
                label = s.volumeLabel, display = s.volumeDisplay,
                icon = LigvanIcons.Layers,
                accent = colors.connecting.let { if (s.dark) it else Color(0xFFC46A4A) },
                samples = emptyList(), sampleSeq = committedSeq,
                minScale = 8_192f, showChart = false,
                active = s.status == 2, english = s.english, compact = compact,
                modifier = Modifier.weight(1f).fillMaxHeight()
                    .semantics { contentDescription = s.volumeDesc },
            )
        }
    }
}

@Composable
private fun SpeedHalf(
    label: String,
    display: String,
    icon: Int,
    accent: Color,
    samples: List<Float>,
    sampleSeq: Long,
    minScale: Float,
    active: Boolean,
    english: Boolean,
    showChart: Boolean = true,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    val alphaState = animateFloatAsState(
        targetValue = if (active) 1f else 0.72f,
        animationSpec = motionTween(LigvanMotion.standardMillis),
        label = "speedHalfAlpha",
    )
    val (number, unit) = remember(display) {
        val clean = display.replace("\u2066", "").replace("\u2069", "")
        val parts = clean.trim().split(Regex("\\s+"), limit = 2)
        parts.firstOrNull().orEmpty().ifEmpty { "—" } to
            parts.getOrNull(1).orEmpty()
    }
    Box(modifier.graphicsLayer { this.alpha = alphaState.value }) {
        // Average-speed chart only (volume has none): anchored
        // to the card floor, short and low-opacity so it never
        // crosses or fights the number above it.
        if (showChart) {
            SmoothSparkline(
                samples = samples, lineColor = accent,
                sampleSeq = sampleSeq, minScale = minScale,
                opacity = 0.30f,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth().height(if (compact) 16.dp else 24.dp)
                    .clearAndSetSemantics { },
            )
        }
        Row(
            Modifier.align(if (showChart) Alignment.TopStart else Alignment.CenterStart).fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp,
                    top = if (compact) 7.dp else 10.dp)
                .clearAndSetSemantics { },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(if (compact) 34.dp else 36.dp).clip(CircleShape)
                    .border(1.5.dp, accent.copy(alpha = 0.65f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                LigvanIcon(
                    icon, contentDescription = null, tint = accent,
                    modifier = Modifier.size(if (compact) 17.dp else 18.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    if (english) label.uppercase() else label,
                    color = colors.onInkStripMuted,
                    fontSize = 10.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = if (english) 1.4.sp else 0.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Ltr
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            number, color = colors.onInkStrip,
                            style = LigvanType.speedNumber(
                                if (number.length >= 6) 17f else 20f
                            ),
                            maxLines = 1, softWrap = false,
                        )
                        if (unit.isNotEmpty() && number != "—") {
                            Text(
                                unit, color = colors.onInkStripMuted,
                                fontSize = 11.5.sp, maxLines = 1,
                                modifier = Modifier.padding(
                                    start = 3.dp, bottom = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * One flag image from the embedded flag-icons set
 * (assets/flags/<iso>.webp, all 640x480, same style).
 * Empty/unknown code falls back to the Phosphor globe icon.
 */
@Composable
internal fun FlagImage(
    code: String,
    modifier: Modifier = Modifier,
    cropCircle: Boolean = false,
) {
    val bitmap = if (code.length == 2) {
        AssetBitmap("flags/" + code.lowercase() + ".webp")
    } else null
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = if (cropCircle) ContentScale.Crop else ContentScale.FillBounds,
            modifier = modifier,
        )
    } else {
        Box(modifier, contentAlignment = Alignment.Center) {
            LigvanIcon(
                LigvanIcons.Globe, contentDescription = null,
                tint = LigvanTheme.colors.accentIcon,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

/** Mutable builder so Java can push snapshots without long constructors. */
class HomeStateBuilder {
    var dark = false
    var english = false
    var status = 0
    var statusText = ""
    var helperText = ""
    var helperIsError = false
    var tagline = ""
    var powerDesc = ""
    var powerStateDesc = ""
    var helperDesc = ""
    var locationDesc = ""
    var showLocation = true
    var canPick = true
    var flag = ""
    var globeFlag = ""
    var locationTitle = ""
    var locationSub = ""
    var badge = ""
    var autoBadge: String? = null
    var averageLabel = ""
    var volumeLabel = ""
    var averageValue = "—"
    var volumeValue = "—"
    var averageDesc = ""
    var volumeDesc = ""
    var navSettings = "Settings"
    var providerText = ""
    var exitIp = ""
    var ipLabel = ""
    var pingLabel = ""
    var pingText = "—"
    var sessionLabel = ""
    var sessionText = "—"
    var secureTagline = ""
    var averageDisplay = "—"
    var volumeDisplay = "—"
    var averageBps = 0f
    var speedSeq = 0L

    fun build() = HomeUiState(
        dark, english, status, statusText, helperText, helperIsError,
        tagline, powerDesc, powerStateDesc,
        helperDesc, locationDesc, showLocation, canPick,
        flag, globeFlag, locationTitle, locationSub, badge, autoBadge,
        averageLabel, volumeLabel, averageValue, volumeValue,
        averageDesc, volumeDesc,
        navSettings,
        providerText, exitIp, ipLabel, pingLabel, pingText,
        sessionLabel, sessionText, secureTagline,
        averageDisplay, volumeDisplay,
        averageBps, speedSeq,
    )
}
