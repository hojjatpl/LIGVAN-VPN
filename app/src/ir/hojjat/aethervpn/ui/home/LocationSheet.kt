package ir.hojjat.aethervpn.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selectableGroup
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.hojjat.aethervpn.R
import ir.hojjat.aethervpn.ui.icons.LigvanIcon
import ir.hojjat.aethervpn.ui.icons.LigvanIcons
import ir.hojjat.aethervpn.ui.theme.LigvanMotion
import ir.hojjat.aethervpn.ui.theme.LigvanTheme
import ir.hojjat.aethervpn.ui.theme.LigvanTokens
import ir.hojjat.aethervpn.ui.theme.VazirmatnFamily
import ir.hojjat.aethervpn.ui.theme.motionTween
import ir.hojjat.aethervpn.ui.theme.reducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Consumes every leftover scroll and fling from the sheet
 * content so the ModalBottomSheet nested-scroll connection
 * behind it never receives list overscroll (v2.29: scrolling
 * back to the top of the country list closed the sheet).
 * Direct drags on the handle/header do not travel through
 * nested scroll, so drag-to-dismiss still works from there.
 */
private val ListOwnsScrollConnection = object : NestedScrollConnection {
    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset = available

    override suspend fun onPostFling(
        consumed: Velocity,
        available: Velocity,
    ): Velocity = available
}

/**
 * Choose Location, rebuilt from zero for v2.12; country ->
 * servers tree in v2.21.
 *
 * One provider rail (Proton / Windscribe / Mozilla / WARP — WARP is
 * no longer a separate oversized card), search + a real ping test
 * for the provider being browsed, and one compact row per country:
 * real flag image, country name once, useful meta (city / region /
 * server count — never the country repeated), a measured ping
 * pill, and an expand arrow when the provider's cached server
 * list has servers for that country. Expanded servers are
 * smaller indented rows, best measured ping first, each with its
 * own measured ping or — (untested/no-answer never invents a
 * number). Tapping a country selects country-best; tapping a
 * server pins that one server; the arrow only expands.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChooseLocationSheet(sheet: LocationSheetUi, cb: HomeCallbacks) {
    val colors = LigvanTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val reduced = reducedMotion
    var pendingId by remember { mutableStateOf<String?>(null) }
    var query by remember(sheet.segmentIndex) { mutableStateOf("") }

    fun commit(id: String?, action: () -> Unit) {
        if (pendingId != null) return
        pendingId = id ?: "__dismiss__"
        scope.launch {
            if (id != null && !reduced) delay(260)
            try { sheetState.hide() } catch (t: Throwable) { }
            action()
        }
    }

    val providerId = sheet.segmentIds.getOrNull(sheet.segmentIndex) ?: ""
    val isWarp = providerId == "warp"
    val filteredRows = remember(query, sheet.rows) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) sheet.rows
        else sheet.rows.filter { row ->
            row.searchText.contains(q) ||
                row.name.lowercase().contains(q) ||
                row.flag.lowercase() == q ||
                row.servers.any { it.searchText.contains(q) }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { cb.onDismissSheet() },
        sheetState = sheetState,
        shape = RoundedCornerShape(
            topStart = LigvanTokens.sheetTopRadius,
            topEnd = LigvanTokens.sheetTopRadius,
        ),
        containerColor = colors.sheet,
        scrimColor = colors.scrim,
        // v2.29: generous empty grab area around the handle —
        // drag-to-dismiss is grabbed from the top handle and
        // the empty header zone around it.
        dragHandle = {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(30.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 44.dp, height = 5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.cardBorder),
                )
            }
        },
    ) {
        Column(
            Modifier
                // v2.29 root cause: ModalBottomSheet's nested-
                // scroll connection received the list's leftover
                // overscroll, so swiping down to return to the
                // top of the list dragged the sheet closed.
                // This connection sits between the list and the
                // sheet and consumes ALL leftover scroll/fling,
                // so list gestures can never move the sheet.
                // Dragging the sheet itself still works from
                // the handle/header (direct drag, not nested
                // scroll), plus X and scrim as before.
                .nestedScroll(ListOwnsScrollConnection)
                .align(Alignment.CenterHorizontally)
                .widthIn(max = LigvanTokens.contentMaxWidth)
                .fillMaxWidth()
                .fillMaxHeight(0.94f)
                .background(colors.sheet)
                .navigationBarsPadding()
                .padding(horizontal = 18.dp)
                .padding(bottom = 14.dp),
        ) {
            SheetHeader(sheet) { commit(null) { cb.onDismissSheet() } }
            Spacer(Modifier.height(16.dp))
            ProviderRail(sheet, onSelect = { cb.onSegment(it) })
            Spacer(Modifier.height(14.dp))

            if (!isWarp) {
                SearchAndTestRow(
                    sheet = sheet,
                    query = query,
                    onQuery = { query = it },
                    onTest = { cb.onTestLocations() },
                )
                if (sheet.testMessage.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    TestMessage(sheet.testMessage)
                }
                Spacer(Modifier.height(12.dp))
            }

            val enterSpec = motionTween<Float>(LigvanMotion.fastMillis)
            val exitSpec = motionTween<Float>(LigvanMotion.exitMillis)
            AnimatedContent(
                targetState = sheet.segmentIndex,
                transitionSpec = {
                    fadeIn(enterSpec) togetherWith fadeOut(exitSpec)
                },
                label = "locationProvider",
                modifier = Modifier.weight(1f),
            ) { segment ->
                when {
                    isWarp -> WarpPanel(
                        sheet = sheet,
                        pending = pendingId == "__warp__",
                        onTest = { cb.onTestLocations() },
                        onSelect = { commit("__warp__") { cb.onSelectWarp() } },
                    )
                    sheet.emptyHint != null -> EmptyPanel(
                        title = sheet.emptyHint,
                        actionLabel = sheet.emptyActionLabel,
                        onAction = { commit(null) { cb.onOpenSettings() } },
                    )
                    filteredRows.isEmpty() -> EmptyPanel(
                        title = sheet.emptySearchTitle,
                        hint = sheet.emptySearchHint,
                        actionLabel = "",
                        onAction = {},
                    )
                    else -> LocationList(
                        sheet = sheet,
                        rows = filteredRows,
                        segment = segment,
                        query = query.trim().lowercase(),
                        pendingId = pendingId,
                        onSelectId = { id ->
                            commit(id) { cb.onSelectRow(id) }
                        },
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxWidth(),
            ) {
                LigvanIcon(
                    LigvanIcons.Lightning,
                    contentDescription = null,
                    tint = colors.textMuted,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    sheet.pingHint,
                    color = colors.textSecondary,
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SheetHeader(sheet: LocationSheetUi, onClose: () -> Unit) {
    val colors = LigvanTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        // v2.48 departure board: big title over a route line
        // with its node; no corner logo, no subtitle.
        Column(Modifier.weight(1f)) {
            Text(
                sheet.title,
                color = colors.textPrimary,
                fontSize = 25.sp, fontWeight = FontWeight.Bold,
                lineHeight = 32.sp, maxLines = 2,
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clearAndSetSemantics { }) {
                Box(Modifier.size(8.dp).clip(CircleShape)
                    .background(colors.connecting))
                Spacer(Modifier.width(6.dp))
                Box(Modifier.width(64.dp).height(2.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.connecting))
                Spacer(Modifier.width(6.dp))
                Box(Modifier.size(8.dp).clip(CircleShape)
                    .background(colors.accent)
                    .border(1.dp, colors.cardBorder, CircleShape))
            }
        }
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable { onClose() }
                .semantics {
                    role = Role.Button
                    contentDescription = sheet.closeDesc
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(colors.chevronBg),
                contentAlignment = Alignment.Center,
            ) {
                LigvanIcon(
                    LigvanIcons.X,
                    contentDescription = null,
                    tint = colors.textSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ProviderRail(sheet: LocationSheetUi, onSelect: (Int) -> Unit) {
    val colors = LigvanTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.segmentTrack)
            .padding(5.dp)
            .semantics { selectableGroup() },
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        sheet.segmentLabels.forEachIndexed { index, label ->
            val id = sheet.segmentIds.getOrNull(index) ?: ""
            val browsing = index == sheet.segmentIndex
            val current = index == sheet.currentSegmentIndex
            val interaction = remember(index) { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            val focused by interaction.collectIsFocusedAsState()
            val scale = if (pressed && !reducedMotion) 0.97f else 1f
            Column(
                Modifier
                    .weight(1f)
                    .heightIn(min = 66.dp)
                    .graphicsLayer(scaleX = scale, scaleY = scale)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        if (browsing) colors.inkStrip
                        else Color.Transparent
                    )
                    .then(
                        if (browsing) Modifier.border(
                            1.dp, colors.inkStrip,
                            RoundedCornerShape(16.dp),
                        ) else Modifier
                    )
                    .then(
                        if (focused) Modifier.border(
                            1.5.dp, colors.accentIcon,
                            RoundedCornerShape(18.dp),
                        ) else Modifier
                    )
                    .clickable(
                        interactionSource = interaction,
                        indication = androidx.compose.foundation
                            .LocalIndication.current,
                    ) { onSelect(index) }
                    .semantics {
                        role = Role.Tab
                        selected = browsing
                        contentDescription = label
                        if (current) stateDescription = sheet.currentLabel
                    }
                    .padding(horizontal = 4.dp, vertical = 9.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(contentAlignment = Alignment.TopEnd) {
                    // Official provider logos keep their own
                    // brand colours in both states (no tint).
                    LigvanIcon(
                        providerIcon(id),
                        contentDescription = null,
                        tint = androidx.compose.ui.graphics.Color.Unspecified,
                        modifier = Modifier.size(23.dp),
                    )
                    if (current) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(colors.accent)
                                .border(1.dp, colors.sheet, CircleShape),
                        )
                    }
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    label,
                    color = if (browsing) colors.onInkStrip
                        else colors.textSecondary,
                    style = TextStyle(
                        fontFamily = VazirmatnFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
        }
    }
}

private fun providerIcon(id: String): Int = when (id) {
    "proton" -> LigvanIcons.LogoProton
    "windscribe" -> LigvanIcons.LogoWindscribe
    "mozilla" -> LigvanIcons.LogoFirefox
    else -> LigvanIcons.LogoCloudflare
}

@Composable
private fun SearchAndTestRow(
    sheet: LocationSheetUi,
    query: String,
    onQuery: (String) -> Unit,
    onTest: () -> Unit,
) {
    val colors = LigvanTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier
                .weight(1f)
                .heightIn(min = 52.dp)
                .clip(RoundedCornerShape(16.dp)).background(colors.card).border(1.dp, colors.cardBorder, RoundedCornerShape(16.dp))
                .padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LigvanIcon(
                LigvanIcons.Search,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(19.dp),
            )
            Spacer(Modifier.width(9.dp))
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        sheet.searchHint,
                        color = colors.textMuted,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQuery,
                    singleLine = true,
                    textStyle = TextStyle(
                        fontFamily = VazirmatnFamily,
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        color = colors.textPrimary,
                    ),
                    cursorBrush = SolidColor(colors.accentIcon),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = sheet.searchHint },
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable { onQuery("") }
                        .semantics {
                            role = Role.Button
                            contentDescription = sheet.clearSearchDesc
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    LigvanIcon(
                        LigvanIcons.X,
                        contentDescription = null,
                        tint = colors.textSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        TestButton(sheet, onTest)
    }
}

@Composable
private fun TestButton(sheet: LocationSheetUi, onTest: () -> Unit) {
    val colors = LigvanTheme.colors
    val enabled = sheet.canTest && !sheet.testing
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (pressed && enabled && !reducedMotion) 0.96f else 1f
    Row(
        Modifier
            .heightIn(min = 52.dp)
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .clip(RoundedCornerShape(16.dp)).background(if (enabled || sheet.testing) colors.connectingSoft else colors.card).border(1.dp, colors.cardBorder, RoundedCornerShape(16.dp))
            .then(
                if (focused) Modifier.border(
                    2.dp, colors.accentIcon,
                    RoundedCornerShape(17.dp),
                ) else Modifier
            )
            .clickable(
                interactionSource = interaction,
                indication = androidx.compose.foundation
                    .LocalIndication.current,
                enabled = enabled,
            ) { onTest() }
            .semantics {
                role = Role.Button
                contentDescription = sheet.testDesc
                if (sheet.testing) stateDescription = sheet.testingLabel
            }
            .padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (sheet.testing && !reducedMotion) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = colors.accentIcon,
                strokeWidth = 2.dp,
            )
        } else {
            LigvanIcon(
                if (sheet.testing) LigvanIcons.Refresh
                else LigvanIcons.Lightning,
                contentDescription = null,
                tint = if (enabled || sheet.testing) colors.connecting
                    else colors.textMuted,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(7.dp))
        Text(
            if (sheet.testing) sheet.testingLabel else sheet.testLabel,
            color = if (enabled || sheet.testing) colors.connecting
                else colors.textMuted,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

@Composable
private fun TestMessage(message: String) {
    val colors = LigvanTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.accentSoft.copy(alpha = 0.55f))
            .padding(horizontal = 12.dp, vertical = 9.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LigvanIcon(
            LigvanIcons.Info,
            contentDescription = null,
            tint = colors.accentIcon,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            message,
            color = colors.textPrimary,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LocationList(
    sheet: LocationSheetUi,
    rows: List<LocationRowUi>,
    segment: Int,
    query: String,
    pendingId: String?,
    onSelectId: (String) -> Unit,
) {
    // Expanded countries, per provider tab. v2.49 (Hojjat):
    // nothing auto-expands — not the selected country, not
    // on open. Servers show only when the user taps that
    // country's expand arrow (a search that only matches
    // servers still force-opens their country, filtered to
    // the matches, without touching this state). Keyed on
    // the segment only, so ping rebuilds and async row
    // swaps never reset a manual expand/collapse.
    var expanded by remember(segment) {
        mutableStateOf(emptySet<String>())
    }
    val selectedIndex = rows.indexOfFirst { it.selected }
        .coerceAtLeast(0)
    val listState = remember(segment, rows.map { it.id }) {
        LazyListState(firstVisibleItemIndex = selectedIndex)
    }
    // Flattened tree for the LazyColumn: country items plus
    // their visible server items, so a country with 100+
    // servers still only composes what is on screen.
    val items = remember(rows, expanded, query) {
        val out = mutableListOf<LocationItem>()
        for (row in rows) {
            val countryMatches = query.isEmpty() ||
                row.searchText.contains(query) ||
                row.name.lowercase().contains(query) ||
                row.flag.lowercase() == query
            val visibleServers = when {
                row.servers.isEmpty() -> emptyList()
                query.isEmpty() || countryMatches -> row.servers
                else -> row.servers.filter {
                    it.searchText.contains(query)
                }
            }
            val open = row.servers.isNotEmpty() &&
                (row.id in expanded ||
                    (query.isNotEmpty() && !countryMatches &&
                        visibleServers.isNotEmpty()))
            out += LocationItem.Country(row, open)
            if (open) {
                for (server in visibleServers) {
                    out += LocationItem.Server(row, server)
                }
            }
        }
        out
    }
    LazyColumn(
        state = listState,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxSize()
            .semantics {
                selectableGroup()
                collectionInfo = androidx.compose.ui.semantics
                    .CollectionInfo(
                        rowCount = items.size, columnCount = 1)
            },
    ) {
        // v2.23: no Modifier.animateItem() on rows — animating
        // every country/server placement made expand, search
        // and the async rows swap jank on a list this size.
        itemsIndexed(
            items,
            key = { _, item -> item.key },
        ) { index, item ->
            when (item) {
                is LocationItem.Country -> {
                    val row = item.row
                    val selected = pendingId == row.id ||
                        (pendingId == null && row.selected)
                    LocationRow(
                        sheet = sheet,
                        row = row,
                        selected = selected,
                        expanded = item.open,
                        index = index,
                        onClick = { onSelectId(row.id) },
                        onToggleExpand = {
                            expanded = if (row.id in expanded) {
                                expanded - row.id
                            } else {
                                expanded + row.id
                            }
                        },
                    )
                }
                is LocationItem.Server -> {
                    val server = item.server
                    val selected = pendingId == server.id ||
                        (pendingId == null && server.selected)
                    ServerRow(
                        sheet = sheet,
                        server = server,
                        selected = selected,
                        index = index,
                        onClick = { onSelectId(server.id) },
                    )
                }
            }
        }
    }
}

private sealed class LocationItem(val key: String) {
    class Country(val row: LocationRowUi, val open: Boolean) :
        LocationItem(row.id)
    class Server(
        val row: LocationRowUi,
        val server: LocationServerUi,
    ) : LocationItem(server.id)
}

@Composable
private fun LocationRow(
    sheet: LocationSheetUi,
    row: LocationRowUi,
    selected: Boolean,
    expanded: Boolean,
    index: Int,
    onClick: () -> Unit,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember(row.id) { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (pressed && !reducedMotion) 0.985f else 1f
    val shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp,
        bottomStart = 18.dp, bottomEnd = 7.dp)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .then(
                Modifier.clip(shape)
                        .background(
                            if (selected) colors.accentSoft
                            else colors.card
                        )
                        .border(
                            if (selected) 1.5.dp else 1.dp,
                            if (selected) colors.accentIcon
                            else colors.cardBorder,
                            shape,
                        )
            )
            .then(
                if (focused) Modifier.border(
                    2.dp, colors.accentIcon, shape,
                ) else Modifier
            )
            .clickable(
                interactionSource = interaction,
                indication = androidx.compose.foundation
                    .LocalIndication.current,
            ) {
                haptics.performHapticFeedback(
                    HapticFeedbackType.TextHandleMove
                )
                onClick()
            }
            .semantics {
                role = Role.RadioButton
                this.selected = selected
                contentDescription = rowDescription(sheet, row, selected)
                if (row.servers.isNotEmpty()) {
                    stateDescription = if (expanded) {
                        sheet.collapseDesc
                    } else {
                        sheet.expandDesc
                    }
                }
                collectionItemInfo = androidx.compose.ui.semantics
                    .CollectionItemInfo(
                        rowIndex = index,
                        rowSpan = 1,
                        columnIndex = 0,
                        columnSpan = 1,
                    )
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Route bar: lime when this is the chosen exit.
        Box(
            Modifier.width(5.dp).height(38.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(if (selected) colors.accent
                    else colors.cardBorder)
                .clearAndSetSemantics { }
        )
        Spacer(Modifier.width(9.dp))
        FlagBadge(row, selected)
        Spacer(Modifier.width(10.dp))
        Column(
            Modifier
                .weight(1f)
                .clearAndSetSemantics { },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    row.name,
                    color = colors.textPrimary,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (row.badge.isNotEmpty()) {
                    Spacer(Modifier.width(7.dp))
                    Badge(row.badge)
                }
            }
            if (row.sub.isNotEmpty()) {
                Spacer(Modifier.height(1.dp))
                Text(
                    row.sub,
                    color = colors.textSecondary,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 2,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        if (!row.auto) {
            PingPill(
                state = row.pingState,
                text = row.pingText,
                ms = row.pingMs,
                compact = true,
            )
            Spacer(Modifier.width(6.dp))
        }
        if (row.servers.isNotEmpty()) {
            ExpandArrow(
                sheet = sheet,
                expanded = expanded,
                onToggle = onToggleExpand,
            )
            Spacer(Modifier.width(4.dp))
        }
        SelectionRadio(selected, 23.dp)
    }
}

/** Phosphor caret-down: down = expanded, rotated to the
 *  reading-forward side when collapsed (left in RTL). Its own
 *  40dp tap target — expanding never selects the country. */
@Composable
private fun ExpandArrow(
    sheet: LocationSheetUi,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LigvanTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val target = when {
        expanded -> 0f
        rtl -> 90f
        else -> -90f
    }
    val rotation by animateFloatAsState(
        targetValue = target,
        animationSpec = motionTween(LigvanMotion.fastMillis),
        label = "expandArrow",
    )
    Box(
        Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(colors.chevronBg)
            .clickable { onToggle() }
            .semantics {
                role = Role.Button
                contentDescription = if (expanded) {
                    sheet.collapseDesc
                } else {
                    sheet.expandDesc
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        LigvanIcon(
            R.drawable.ic_expand,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier
                .size(19.dp)
                .graphicsLayer(rotationZ = rotation),
        )
    }
}

@Composable
private fun SelectionRadio(
    selected: Boolean,
    size: androidx.compose.ui.unit.Dp,
) {
    val colors = LigvanTheme.colors
    Crossfade(
        targetState = selected,
        animationSpec = motionTween(LigvanMotion.fastMillis),
        label = "locationCheck",
    ) { sel ->
        if (sel) {
            Box(
                Modifier
                    .size(size)
                    .clip(CircleShape)
                    .background(colors.accent),
                contentAlignment = Alignment.Center,
            ) {
                LigvanIcon(
                    LigvanIcons.Check,
                    contentDescription = null,
                    tint = colors.onAccent,
                    modifier = Modifier.size(size * 0.58f),
                )
            }
        } else {
            Box(
                Modifier
                    .size(size)
                    .clip(CircleShape)
                    .border(1.5.dp, colors.cardBorder, CircleShape),
            )
        }
    }
}

/** One server under its country: smaller, indented past the
 *  flag, own measured ping or —. */
@Composable
private fun ServerRow(
    sheet: LocationSheetUi,
    server: LocationServerUi,
    selected: Boolean,
    index: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember(server.id) {
        MutableInteractionSource()
    }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (pressed && !reducedMotion) 0.985f else 1f
    val shape = RoundedCornerShape(topStart = 15.dp, topEnd = 15.dp,
        bottomStart = 15.dp, bottomEnd = 6.dp)
    Row(
        modifier
            .fillMaxWidth()
            .padding(start = 52.dp)
            .heightIn(min = 46.dp)
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .then(
                Modifier.clip(shape)
                        .background(
                            if (selected) colors.accentSoft
                            else colors.card
                        )
                        .border(
                            if (selected) 1.5.dp else 1.dp,
                            if (selected) colors.accentIcon
                            else colors.cardBorder,
                            shape,
                        )
            )
            .then(
                if (focused) Modifier.border(
                    2.dp, colors.accentIcon, shape,
                ) else Modifier
            )
            .clickable(
                interactionSource = interaction,
                indication = androidx.compose.foundation
                    .LocalIndication.current,
            ) {
                haptics.performHapticFeedback(
                    HapticFeedbackType.TextHandleMove
                )
                onClick()
            }
            .semantics {
                role = Role.RadioButton
                this.selected = selected
                contentDescription =
                    serverDescription(sheet, server, selected)
                collectionItemInfo = androidx.compose.ui.semantics
                    .CollectionItemInfo(
                        rowIndex = index,
                        rowSpan = 1,
                        columnIndex = 0,
                        columnSpan = 1,
                    )
            }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier
                .weight(1f)
                .clearAndSetSemantics { },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    server.name,
                    color = colors.textPrimary,
                    style = TextStyle(
                        fontFamily = VazirmatnFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.5.sp,
                        lineHeight = 18.sp,
                    ),
                    maxLines = 2,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (server.badge.isNotEmpty()) {
                    Spacer(Modifier.width(7.dp))
                    Badge(server.badge)
                }
            }
            if (server.sub.isNotEmpty()) {
                Text(
                    server.sub,
                    color = colors.textSecondary,
                    style = TextStyle(
                        fontFamily = VazirmatnFamily,
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        PingPill(
            state = server.pingState,
            text = server.pingText,
            ms = server.pingMs,
            compact = true,
        )
        Spacer(Modifier.width(6.dp))
        SelectionRadio(selected, 20.dp)
    }
}

@Composable
private fun FlagBadge(row: LocationRowUi, selected: Boolean) {
    val colors = LigvanTheme.colors
    Box(
        Modifier
            .size(width = 44.dp, height = 36.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) colors.rowFlagBgSelected else colors.flagBadgeBg
            )
            .border(1.dp, colors.flagBadgeBorder, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (row.auto) {
            LigvanIcon(
                LigvanIcons.Globe,
                contentDescription = null,
                tint = colors.accentIcon,
                modifier = Modifier.size(21.dp),
            )
        } else {
            FlagImage(
                row.flag,
                Modifier
                    .size(width = 36.dp, height = 27.dp)
                    .clip(RoundedCornerShape(7.dp)),
            )
        }
    }
}

@Composable
private fun Badge(text: String) {
    val colors = LigvanTheme.colors
    Box(
        Modifier
            .clip(CircleShape)
            .background(colors.uploadBadgeBg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text,
            color = colors.successIcon,
            style = TextStyle(
                fontFamily = VazirmatnFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun PingPill(
    state: Int,
    text: String,
    ms: Long?,
    compact: Boolean = false,
) {
    val colors = LigvanTheme.colors
    val tone = when {
        state != 2 || ms == null -> colors.textMuted
        ms < 200 -> colors.successIcon
        ms < 450 -> colors.textSecondary
        else -> colors.errorText
    }
    val label = when (state) {
        1 -> "…"
        2 -> text
        3 -> "—"
        else -> "—"
    }
    Row(
        Modifier
            .widthIn(min = if (compact) 56.dp else 66.dp)
            .heightIn(min = if (compact) 30.dp else 34.dp)
            .clip(CircleShape)
            .background(tone.copy(alpha = if (colors.isDark) 0.16f else 0.10f))
            .padding(
                horizontal = if (compact) 8.dp else 10.dp,
                vertical = if (compact) 4.dp else 6.dp,
            )
            .clearAndSetSemantics { },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (state == 1 && !reducedMotion) {
            CircularProgressIndicator(
                modifier = Modifier.size(13.dp),
                color = colors.accentIcon,
                strokeWidth = 2.dp,
            )
        } else {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(
                        if (state == 2) tone else colors.textMuted
                    ),
            )
        }
        Spacer(Modifier.width(6.dp))
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                label,
                color = if (state == 2) tone else colors.textSecondary,
                style = TextStyle(
                    fontFamily = VazirmatnFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun WarpPanel(
    sheet: LocationSheetUi,
    pending: Boolean,
    onTest: () -> Unit,
    onSelect: () -> Unit,
) {
    val colors = LigvanTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp)).background(colors.card).border(1.dp, colors.cardBorder, RoundedCornerShape(26.dp))
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .size(76.dp)
                    .clip(CircleShape)
                    .background(colors.card)
                    .border(1.dp, colors.cardBorder, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.foundation.Canvas(
                    Modifier.size(38.dp),
                ) {
                    val cx = size.width / 2f
                    drawLine(
                        color = colors.accentIcon.copy(alpha = 0.3f),
                        start = Offset(cx, size.height * 0.12f),
                        end = Offset(cx, size.height * 0.88f),
                        strokeWidth = 7.dp.toPx(),
                        cap = androidx.compose.ui.graphics
                            .StrokeCap.Round,
                    )
                    drawLine(
                        color = colors.textPrimary,
                        start = Offset(cx, size.height * 0.12f),
                        end = Offset(cx, size.height * 0.88f),
                        strokeWidth = 1.8.dp.toPx(),
                        cap = androidx.compose.ui.graphics
                            .StrokeCap.Round,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                sheet.warpTitle,
                color = colors.textPrimary,
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                sheet.warpSub,
                color = colors.textSecondary,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            PingPill(
                state = sheet.warpPingState,
                text = sheet.warpPingText,
                ms = sheet.warpPingMs,
            )
            if (sheet.testMessage.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                TestMessage(sheet.testMessage)
            }
            Spacer(Modifier.height(20.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TestButton(sheet, onTest)
                val selected = pending || sheet.warpSelected
                Row(
                    Modifier
                        .heightIn(min = 52.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .background(colors.accent)
                        .clickable { onSelect() }
                        .semantics {
                            role = Role.RadioButton
                            this.selected = selected
                            contentDescription = sheet.warpActionLabel
                        }
                        .padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (selected) {
                        LigvanIcon(
                            LigvanIcons.Check,
                            contentDescription = null,
                            tint = colors.onAccent,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(7.dp))
                    }
                    Text(
                        sheet.warpActionLabel,
                        color = colors.onAccent,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        modifier = Modifier.clearAndSetSemantics { },
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyPanel(
    title: String,
    hint: String = "",
    actionLabel: String,
    onAction: () -> Unit,
) {
    val colors = LigvanTheme.colors
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier
                .size(58.dp)
                .clip(CircleShape)
                .background(colors.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            LigvanIcon(
                LigvanIcons.Info,
                contentDescription = null,
                tint = colors.accentIcon,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            title,
            color = colors.textPrimary,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        if (hint.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                hint,
                color = colors.textSecondary,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
        if (actionLabel.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .background(colors.accentSoft)
                    .clickable { onAction() }
                    .semantics {
                        role = Role.Button
                        contentDescription = actionLabel
                    }
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    actionLabel,
                    color = colors.accentText,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
        }
    }
}

private fun serverDescription(
    sheet: LocationSheetUi,
    server: LocationServerUi,
    selected: Boolean,
): String {
    val clean = { s: String ->
        s.replace("\u2066", "").replace("\u2069", "")
    }
    val parts = mutableListOf(clean(server.name))
    if (server.sub.isNotBlank()) parts += clean(server.sub)
    if (server.badge.isNotBlank()) parts += clean(server.badge)
    parts += when (server.pingState) {
        1 -> sheet.testingDesc
        2 -> server.pingText
        3 -> sheet.noAnswerDesc
        else -> sheet.untestedDesc
    }
    if (selected) parts += sheet.selectedDesc
    return parts.joinToString("، ")
}

private fun rowDescription(
    sheet: LocationSheetUi,
    row: LocationRowUi,
    selected: Boolean,
): String {
    val clean = { s: String ->
        s.replace("\u2066", "").replace("\u2069", "")
    }
    val parts = mutableListOf(clean(row.name))
    if (row.sub.isNotBlank()) parts += clean(row.sub)
    if (row.badge.isNotBlank()) parts += clean(row.badge)
    if (!row.auto) {
        parts += when (row.pingState) {
            1 -> sheet.testingDesc
            2 -> row.pingText
            3 -> sheet.noAnswerDesc
            else -> sheet.untestedDesc
        }
    }
    if (selected) parts += sheet.selectedDesc
    return parts.joinToString("، ")
}
