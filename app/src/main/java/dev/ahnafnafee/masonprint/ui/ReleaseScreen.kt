@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package dev.ahnafnafee.masonprint.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Backspace
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Help
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.MonochromePhotos
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.CostPreview
import dev.ahnafnafee.masonprint.core.FinishingEdits
import dev.ahnafnafee.masonprint.core.QueueCheck
import dev.ahnafnafee.masonprint.core.ReleaseOutcome
import dev.ahnafnafee.masonprint.core.ReleaseRecord
import dev.ahnafnafee.masonprint.core.Session
import dev.ahnafnafee.masonprint.core.deviceTokenFromQr
import dev.ahnafnafee.masonprint.core.releaseMayHaveLanded
import dev.ahnafnafee.masonprint.data.model.Device
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import dev.ahnafnafee.masonprint.ui.theme.LocalMasonType
import dev.ahnafnafee.masonprint.ui.theme.currentMasonColors
import kotlinx.coroutines.flow.first

/**
 * The release flow, redesigned: §3.7 (which printer), §3.8 (the last look before money moves),
 * §3.9 (what actually happened, per job).
 *
 * Three facts decide most of the code below, and all three are wire facts about GMU's Uniprint
 * 9.1 SP3 rather than design choices:
 *
 *  - **Charging happens at release, at the printer** — so every screen here says the canonical
 *    sentence (Spec §2.0.7) and nothing treats a balance as a gate: with `MinBalanceOverride:
 *    true` the server does not refuse release for insufficient funds (REDESIGN-SPEC §7.1 #2/#11),
 *    so the app must not invent a gate the server itself does not have.
 *  - **A release answers HTTP 200 with a bare array of per-job rows, and a refusal lives inside
 *    that 200** (`docs/PHAROS-API-FINDINGS.md` §2c) — so a *partial* release is a normal outcome,
 *    [ReleaseResult] quotes the server's own sentence per refused job, and success is never a
 *    single green tick stamped over N jobs.
 *  - **A cost centre is a request, not a receipt** — a 200 anywhere does not mean the charge took
 *    (§7.1 #4), so this flow only ever says what the release *asked to charge*
 *    ([ReleaseOutcome.fundingIntent]); the ledger quotes the two balance reads the server gave.
 *
 * The camera is here (CLONE-PLAN §6 S4): the Scan tab is a live CameraX viewfinder with ML Kit's
 * bundled decoder, so a sticker is read on the device and never needs a network round trip to find
 * the code. The typed code and the deep-link route stay, because they are what a student does when
 * the sticker has been printed over by a label or the panel is a touchscreen whose QR is only a link
 * to GMU's web page (docs/FINDINGS.md §8.5). Deviations are one line each in the port report.
 */

/**
 * Navigation scratch for "this printer was picked by a code, not from the list" (§4 scenario 16).
 *
 * The hand-rolled [Router] deliberately takes no route arguments (its own doc says so), and the one
 * shared channel — `AppState` — lives in Session.kt, which this port may not touch. A code pickup
 * sets this; the printer-list pickup clears it; the result screen clears it on leave. It is process
 * state, not saved state: after process death the chip is simply gone, which is honest.
 */
@Stable
internal object ReleaseHandoff {
    var openedFromCode: Boolean = false

    /**
     * The printer-list filter, chosen on [Route.PrinterFilter] and read back by the list. It lives
     * here rather than in the list's own `remember` because the filter is a separate screen: the
     * list leaves composition while it is up, which would throw the choice away. `mutableStateOf`
     * so both screens recompose on a change; process state, like the flag above.
     */
    var building by mutableStateOf<String?>(null)
    var floor by mutableStateOf<String?>(null)

    fun clearFilter() {
        building = null
        floor = null
    }
}

private fun jobWord(n: Int) = if (n == 1) "job" else "jobs"

/** Spec §2.0.4: a key-pad key is 54 dp tall with an 8 dp gap. */
private val KeypadKeyHeight = 54.dp

private fun releaseMoney(state: AppState, amount: Double?): String =
    state.capabilities?.formats?.money(amount) ?: "—"

/** The top bar all three screens share: flat, never a large or collapsing app bar (Spec §2.0). */
@Composable
private fun ReleaseTopBar(title: String, onBack: (() -> Unit)?) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
        },
    )
}

/** The server's failure, quoted rather than paraphrased, with a way to dismiss it. */
@Composable
private fun FailureNote(failure: PharosFailure, onDismiss: () -> Unit) {
    NoteCard(
        title = failure.headline(),
        body = failure.detailLine() ?: "No detail from the server.",
        icon = Icons.Filled.Error,
        tone = MasonTone.Error,
        action = { TextButton(onClick = onDismiss) { Text("Dismiss") } },
    )
}

// ---------------------------------------------------------------------------------------------
// §3.7 — Release: which printer. Reached from the queue's selection bar; three tabs, one pickup.
// ---------------------------------------------------------------------------------------------

@Composable
fun ReleaseScreen(
    state: AppState,
    session: Session,
    router: Router,
) {
    val title = if (state.chosen.isEmpty()) "Printers" else "Choose printer"
    Scaffold(modifier = Modifier.imePadding(), topBar = { ReleaseTopBar(title, onBack = { router.pop() }) }) { bar ->
        var mode by rememberSaveable { mutableStateOf("printers") }
        var query by rememberSaveable { mutableStateOf("") }
        var pasted by rememberSaveable { mutableStateOf("") }
        var code by rememberSaveable { mutableStateOf("") }
        var notFound by rememberSaveable { mutableStateOf<String?>(null) }

        // The saved list paints at once; Session reads it again only when it is old.
        var asked by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            session.loadDevices()
            asked = true
        }
        DisposableEffect(Unit) { onDispose { session.dismissCodeFailure() } }
        val clearMiss: () -> Unit = {
            notFound = null
            session.dismissCodeFailure()
        }
        val listState = rememberLazyListState()

        val cameraTab = state.capabilities?.qrReleaseEnabled ?: false
        val tabs = buildList {
            add("printers" to "Printers")
            if (cameraTab) add("qr" to "Scan code")
            add("keypad" to "Type code")
        }
        val effectiveMode = if (mode == "qr" && !cameraTab) "printers" else mode

        val pick: (Device) -> Unit = { device ->
            session.selectDevice(device)
            // With one document waiting there is nothing to ask. Confirm still names it.
            val only = state.pendingJobs(false).singleOrNull()?.takeIf { state.nextJobsPage == null }
            when {
                state.chosen.any { it.pending } -> router.reviewSelectedPrinter()
                only != null -> {
                    session.setSelection(setOf(only.location))
                    router.reviewSelectedPrinter()
                }
                else -> {
                    router.reset(Route.Queue)
                    session.notify("Printer selected. Select the documents you want to print.")
                }
            }
        }
        // The pickup both code paths share. `Device.matchesToken` accepts a bare Location, a
        // URL ending in it, an asset tag, or a serial — the shapes the sticker and the
        // deep-link payload carry, so a typed payload and a scanned one land on the same row.
        val findToken: (String) -> Device? = { token ->
            val t = token.trim()
            if (t.isEmpty()) null else state.devices.firstOrNull { it.matchesToken(t) }
        }
        // The spellings are tried in order; a miss reports the first.
        val tryCode: (List<String>) -> Unit = { spellings ->
            clearMiss()
            val hit = spellings.firstNotNullOfOrNull(findToken)
            if (hit != null) {
                ReleaseHandoff.openedFromCode = true
                pick(hit)
            } else {
                notFound = spellings.firstOrNull()
            }
        }
        val lookup: @Composable () -> Unit = {
            if (notFound != null || state.codeFailure != null || state.resolvingCode) {
                CodeLookupCard(
                    code = notFound,
                    listLoaded = state.devices.isNotEmpty(),
                    looking = state.resolvingCode,
                    failure = state.codeFailure,
                    onAskServer = { session.resolveDeviceToken(it) },
                    onList = {
                        clearMiss()
                        mode = "printers"
                    },
                )
            }
        }

        /*
         * The printer list is computed here, not inside the lazy scope below (which is not a
         * composable), so the rows can be emitted as recycling `items` instead of a `forEach`. A
         * campus device list runs to hundreds of rows, and composing all of them at once is what
         * made this screen janky.
         */
        // The building/floor choice is made on its own screen, so it is read from ReleaseHandoff.
        val building = ReleaseHandoff.building
        val floor = ReleaseHandoff.floor
        val stations = remember(state.devices, state.host) { state.devices.associateWith { stationOf(it, state.host) } }
        val q = query.trim()
        val shownDevices = remember(state.devices, q, building, floor, stations) {
            state.devices.filter { d ->
                val where = stations[d]
                (building == null || where?.building == building) &&
                    (floor == null || where?.floor == floor) &&
                    where != null && matchesPrinterQuery(d, where, q)
            }
        }
        /*
         * Starred first, then recently used, then everything by building.
         *
         * Two sources, deliberately kept apart. A **favourite** is a preference the student stated,
         * so it is local and it never expires. **Recent** is history, and it comes from two places
         * that answer different questions: the account's own release log, which survives the queue
         * turning over, and the server's `PrinterName` on released jobs still loaded, which covers
         * releases made from the web portal or another device. The log leads because it is ordered
         * by when, where the wire read is only a set.
         *
         * A device appears in exactly one section: starring a printer promotes it out of Recent
         * rather than listing it twice.
         */
        val favourites = remember(shownDevices, state.favouriteDevices) {
            shownDevices.filter { it.location in state.favouriteDevices }.sortedBy { it.label }
        }
        val wireUsedNames = remember(state.jobs) {
            state.jobs.filter { !it.pending }.mapNotNull { it.printerName }.toSet()
        }
        val recent = remember(shownDevices, state.recentDevices, wireUsedNames, favourites) {
            val byLocation = shownDevices.associateBy { it.location }
            val fromLog = state.recentDevices.mapNotNull(byLocation::get)
            val fromWire = shownDevices.filter { d ->
                wireUsedNames.any { n ->
                    n.equals(d.label, ignoreCase = true) ||
                        n.equals(d.name, ignoreCase = true) ||
                        n.equals(d.location, ignoreCase = true)
                }
            }
            (fromLog + fromWire).distinct().filterNot { it in favourites }
        }
        val restDevices = remember(shownDevices, favourites, recent) {
            shownDevices.filterNot { it in favourites || it in recent }
        }

        if (effectiveMode == "printers") {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(bar),
                contentPadding = MasonScreenPadding,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item(key = "header") { PickerHeader(state.chosen.size, tabs, effectiveMode) { mode = it } }
                // A printer link opened from outside can fail while this tab is showing.
                if (state.codeFailure != null || state.resolvingCode) item(key = "lookup") { lookup() }
                printersTab(
                    state = state,
                    loading = state.loadingDevices || !asked,
                    query = query,
                    onQuery = { query = it },
                    building = building,
                    floor = floor,
                    onOpenFilter = { router.push(Route.PrinterFilter) },
                    onClearFilter = { ReleaseHandoff.clearFilter() },
                    stations = stations,
                    favourites = favourites,
                    recent = recent,
                    rest = restDevices,
                    favouriteLocations = state.favouriteDevices,
                    onPick = {
                        ReleaseHandoff.openedFromCode = false
                        pick(it)
                    },
                    onToggleFavourite = session::toggleFavouriteDevice,
                    onReload = { session.loadDevices(force = true) },
                )
                item(key = "spacer") { Spacer(Modifier.height(MasonScrollSpacer)) }
            }
        } else {
            // Not a lazy list: scrolling the camera out of one would shut it down.
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(bar)
                    .verticalScroll(rememberScrollState())
                    .padding(MasonScreenPadding),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                PickerHeader(state.chosen.size, tabs, effectiveMode) { mode = it }
                if (effectiveMode == "qr") {
                    ScanTab(
                        pasted = pasted,
                        onPasted = {
                            pasted = it
                            clearMiss()
                        },
                        onFind = { tryCode(listOf(it.trim())) },
                        // A scanned sticker is matched locally first, exactly like a pasted one: the
                        // sticker carries the device id, the device list is already on the phone, and
                        // going through Confirm rather than straight to release is the one place this
                        // clone deliberately declines to follow the vendor. In the stock app a scan
                        // calls `POST /printjobs/release` for the oldest held job with no look at the
                        // queue first (docs/FINDINGS.md §8.5) — which spends money on a mis-scan.
                        // Asking the server is still one tap away in the card below.
                        onScan = { raw -> tryCode(listOfNotNull(deviceTokenFromQr(raw), raw.trim())) },
                        lookup = lookup,
                    )
                } else {
                    TypeCodeTab(
                        code = code,
                        onCode = {
                            code = it
                            if (it.length == 4) tryCode(listOf(it)) else clearMiss()
                        },
                        onFind = { tryCode(listOf(code)) },
                        onList = {
                            clearMiss()
                            mode = "printers"
                        },
                        lookup = lookup,
                    )
                }
                Spacer(Modifier.height(MasonScrollSpacer))
            }
        }
    }
}

@Composable
private fun PickerHeader(selected: Int, tabs: List<Pair<String, String>>, mode: String, onMode: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (selected > 0) {
            Text(
                "$selected ${jobWord(selected)} selected",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TabRow(selectedTabIndex = tabs.indexOfFirst { it.first == mode }.coerceAtLeast(0)) {
            tabs.forEach { (id, label) ->
                Tab(selected = mode == id, onClick = { onMode(id) }, text = { Text(label) })
            }
        }
    }
}

/**
 * The printer list, emitted into the screen's [LazyColumn] rather than composed all at once: a
 * campus device list runs to hundreds of rows, and a `forEach` inside a scrolling `Column` builds
 * every one of them up front. The filter state and the groupings are computed by the caller,
 * because a `LazyListScope` is not a composable and cannot `remember`.
 */
private fun LazyListScope.printersTab(
    state: AppState,
    loading: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    building: String?,
    floor: String?,
    onOpenFilter: () -> Unit,
    onClearFilter: () -> Unit,
    stations: Map<Device, Station>,
    favourites: List<Device>,
    recent: List<Device>,
    rest: List<Device>,
    favouriteLocations: Set<String>,
    onPick: (Device) -> Unit,
    onToggleFavourite: (Device) -> Unit,
    onReload: () -> Unit,
) {
    item(key = "search") {
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Building, address or room", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
        )
    }

    val selected = state.selectedDevice
    if (selected != null && query.isBlank()) {
        item(key = "selected-label") { SectionLabel("Selected now") }
        item(key = "selected") {
            DeviceRow(
                device = selected,
                station = stations[selected] ?: stationOf(selected, state.host),
                showBuilding = true,
                selected = true,
                last = selected.location == state.recentDevices.firstOrNull(),
                favourite = selected.location in favouriteLocations,
                onClick = { onPick(selected) },
                onToggleFavourite = { onToggleFavourite(selected) },
            )
        }
    }

    val failure = state.devicesFailure
    if (state.devices.isEmpty()) {
        item(key = "devices-empty") {
            if (loading) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 18.dp).announceChanges(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp))
                    Text("Loading printers", style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    EmptyState(
                        icon = Icons.Filled.Print,
                        title = if (failure != null) "Could not load the printers" else "No printers from this server",
                        body = failure?.shortReason()
                            ?: ("The server returned no release stations. Try again, or type the code from " +
                                "the panel screen. Both reach the same printers."),
                        modifier = Modifier.announceChanges(),
                    )
                    OutlinedButton(onClick = onReload, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Try again")
                    }
                }
            }
        }
        return
    }

    if (failure != null && !loading) {
        item(key = "devices-failure") {
            NoteCard(
                title = "Could not update the printer list",
                body = "${failure.shortReason()} You can still pick from the saved list.",
                modifier = Modifier.announceChanges(),
                icon = Icons.Filled.Warning,
                tone = MasonTone.Warn,
                action = { TextButton(onClick = onReload) { Text("Try again") } },
            )
        }
    }
    item(key = "freshness") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    loading -> "Updating the printer list…"
                    state.devicesLoadedAt > 0L ->
                        "Printer list updated ${humanDuration(rememberNow() - state.devicesLoadedAt)} ago"
                    else -> "Saved printer list"
                },
                modifier = Modifier.weight(1f).announceChanges(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = onReload,
                enabled = !loading,
                modifier = Modifier.semantics { if (loading) stateDescription = "Already updating" },
            ) { Text("Refresh list") }
        }
    }

    /*
     * One row, not a chip per building: GMU has dozens of them across hundreds of stations, and a chip wall
     * pushes the actual printers off the screen. The choice is made on its own screen; this only
     * reports it and offers to clear it.
     */
    item(key = "filter") {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(onClick = onOpenFilter, modifier = Modifier.weight(1f)) {
                ButtonGlyph(Icons.Filled.FilterList)
                Text(filterSummary(building, floor), maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            }
            if (building != null || floor != null) {
                TextButton(onClick = onClearFilter) { Text("Clear") }
            }
        }
    }

    if (favourites.isEmpty() && recent.isEmpty() && rest.isEmpty()) {
        item(key = "no-match") {
            EmptyState(
                icon = Icons.Filled.Search,
                title = if (query.isBlank()) "No printer matches this filter" else "No printer matches \"${query.trim()}\"",
                body = "Try a building name, street address, room or printer model.",
            )
        }
        return
    }

    if (favourites.isNotEmpty()) {
        item(key = "favourites") { SectionLabel("Starred") }
        items(favourites, key = { "fav-" + it.location }) { d ->
            DeviceRow(
                device = d,
                station = stations.getValue(d),
                showBuilding = true,
                last = false,
                favourite = true,
                selected = d.location == selected?.location,
                onClick = { onPick(d) },
                onToggleFavourite = { onToggleFavourite(d) },
            )
        }
    }
    if (recent.isNotEmpty()) {
        item(key = "last-used") { SectionLabel("Recently used") }
        items(recent, key = { "recent-" + it.location }) { d ->
            DeviceRow(
                device = d,
                station = stations.getValue(d),
                showBuilding = true,
                last = true,
                selected = d.location == selected?.location,
                favourite = d.location in favouriteLocations,
                onClick = { onPick(d) },
                onToggleFavourite = { onToggleFavourite(d) },
            )
        }
    }
    if (rest.isNotEmpty()) {
        item(key = "all-printers") {
            SectionLabel(if (building == null) "All printers, by building" else "Printers by floor")
        }
        val byBuilding = rest.groupBy { stations[it]?.building ?: "Other" }
        byBuilding.toList()
            .sortedWith(compareBy({ it.first == "Other" }, { buildingLocation(it.first)?.campusName.orEmpty() }, { buildingLabel(it.first) }))
            .forEach { (bldg, inBuilding) ->
                item(key = "building-$bldg") {
                    PrinterBuildingDetails(bldg, Modifier.padding(start = 2.dp, top = 10.dp, bottom = 2.dp))
                }
                val byFloor = inBuilding.groupBy { stations[it]?.floor }
                byFloor.toList()
                    .sortedWith(compareBy({ floorOrder(it.first) }, { it.first }))
                    .forEach { (_, inFloor) ->
                        items(inFloor.sortedBy { it.label }, key = { it.location }) { d ->
                            DeviceRow(
                                device = d,
                                station = stations.getValue(d),
                                showBuilding = false,
                                selected = d.location == selected?.location,
                                last = false,
                                favourite = d.location in favouriteLocations,
                                onClick = { onPick(d) },
                                onToggleFavourite = { onToggleFavourite(d) },
                            )
                        }
                    }
            }
    }
}

/** Full-width location details for standalone rows; room, sticker label and capabilities below. */
@Composable
private fun DeviceRow(
    device: Device,
    station: Station,
    showBuilding: Boolean,
    selected: Boolean,
    last: Boolean,
    favourite: Boolean,
    onClick: () -> Unit,
    onToggleFavourite: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth()
            .clickable(onClickLabel = "Choose this printer", role = Role.Button, onClick = onClick),
        shape = MaterialTheme.shapes.large,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column {
            if (showBuilding) {
                PrinterBuildingDetails(station.building, Modifier.padding(start = 14.dp, end = 14.dp, top = 14.dp))
            }
            Row(
                Modifier.padding(start = 14.dp, end = 4.dp, top = 14.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RowAvatar(Icons.Filled.Print)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(stationRoom(station) ?: device.label, style = MaterialTheme.typography.titleMedium)
                    if (stationRoom(station) != null) MonoDetail(device.label)
                    // Capabilities wrap independently of the sticker label and star control.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (selected) FactChip(Icons.Filled.CheckCircle, "Selected", tone = MasonTone.Money)
                        // Capability facts, not colour-coded status: what this machine can do.
                        if (device.colorSupported) FactChip(Icons.Filled.Palette, "Colour")
                        else FactChip(Icons.Filled.MonochromePhotos, "B&W only")
                        if (device.duplexSupported) FactChip(Icons.Filled.Description, "Two-sided")
                        if (last) FactChip(Icons.Filled.History, "Used before")
                    }
                }
                /*
                 * Its own button, not a swipe or a long-press: starring has to be discoverable from
                 * looking, and the row's tap already means "release here", which is the one gesture
                 * that must never be ambiguous when a student is standing at a machine.
                 */
                IconButton(onClick = onToggleFavourite) {
                    Icon(
                        if (favourite) Icons.Filled.Star else Icons.Filled.StarBorder,
                        contentDescription = if (favourite) {
                            "Remove ${device.label} from starred"
                        } else {
                            "Star ${device.label}"
                        },
                        tint = if (favourite) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ScanTab(
    pasted: String,
    onPasted: (String) -> Unit,
    onFind: (String) -> Unit,
    onScan: (String) -> Unit,
    lookup: @Composable () -> Unit,
) {
    // §3.7: the camera is the primary path here because the code on the panel is the only thing that
    // names the printer a student is standing next to, and GMU switches off the affordance the web
    // portal uses for it (`Display Print Button: No` alongside `EnableCameraScanner: true` —
    // docs/FINDINGS.md §8.5). Decoding is on-device, so this works with no signal; what the scan
    // then does — `GET /devices/{id}` — needs the network like everything else in the app.
    PrinterCodeScanner(onScan = onScan, modifier = Modifier.padding(top = 2.dp))
    // Directly under the camera: below the manual field it sat off-screen, so a scan that matched
    // nothing looked like a scan that did nothing.
    lookup()
    Text(
        "Every printer has a square code on its label. Scanning it picks the printer so you do not " +
            "have to read a model number off the front of it.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // The manual route stays on the same tab as the camera, not behind another tab, because the
    // reason it is needed is a physical one: a sticker printed over, worn off, or a station whose
    // only QR is the touchscreen's link to GMU's web page.
    SectionLabel("If the code will not scan")
    OutlinedTextField(
        value = pasted,
        onValueChange = onPasted,
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Paste or type the code from the printer") },
        supportingText = { Text("The sticker payload, its URL, or the station number all match.") },
        singleLine = true,
    )
    Button(
        onClick = { onFind(pasted) },
        enabled = pasted.isNotBlank(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .semantics { if (pasted.isBlank()) stateDescription = "Enter a code first" },
    ) { Text("Find this printer") }
}

@Composable
private fun TypeCodeTab(
    code: String,
    onCode: (String) -> Unit,
    onFind: () -> Unit,
    onList: () -> Unit,
    lookup: @Composable () -> Unit,
) {
    Text(
        "The station code is on the panel screen, under “Release code”. The fourth digit starts the search.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // The typed code, read back like a panel screen would: big, mono, spaced, spoken in full.
    val spoken = if (code.isEmpty()) "Station code, nothing typed yet"
    else "Station code " + code.toCharArray().joinToString(" ")
    Surface(
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = spoken
            liveRegion = LiveRegionMode.Polite
        },
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Text(
            text = if (code.isEmpty()) "\u2003\u2003\u2003\u2003" else code,
            style = LocalMasonType.current.keypad.copy(
                fontSize = 34.sp,
                fontWeight = FontWeight.W700,
                letterSpacing = 0.32.em,
            ),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
        )
    }

    // Above the key pad: under it, a miss after the fourth digit would be off-screen.
    lookup()

    val keys = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("clear", "0", "back"),
    )
    keys.forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { key ->
                when (key) {
                    "clear" -> OutlinedButton(
                        onClick = { onCode("") },
                        enabled = code.isNotEmpty(),
                        modifier = Modifier.weight(1f).heightIn(min = KeypadKeyHeight),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) { Text("Clear") }

                    "back" -> OutlinedButton(
                        onClick = { onCode(code.dropLast(1)) },
                        enabled = code.isNotEmpty(),
                        modifier = Modifier.weight(1f).heightIn(min = KeypadKeyHeight),
                    ) { Icon(Icons.Filled.Backspace, contentDescription = "Delete last digit") }

                    // Spec §2.0.6: the key pad is a `FilledTonalButton` grid. A TextButton here
                    // reads as three unlabeled gaps, not as keys.
                    else -> FilledTonalButton(
                        onClick = { if (code.length < 4) onCode(code + key) },
                        enabled = code.length < 4,
                        modifier = Modifier.weight(1f).heightIn(min = KeypadKeyHeight),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(
                            key,
                            style = LocalMasonType.current.keypad.copy(fontWeight = FontWeight.W700),
                        )
                    }
                }
            }
        }
    }

    FilledTonalButton(
        onClick = onFind,
        enabled = code.length == 4,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .semantics { if (code.length < 4) stateDescription = "Enter all four digits first" },
    ) { Text("Find this printer", textAlign = TextAlign.Center) }
    TextButton(onClick = onList, modifier = Modifier.fillMaxWidth()) {
        Text("Or pick the printer from the list", textAlign = TextAlign.Center)
    }
}

/**
 * Inline instead of a snackbar: the reason must still be on screen while the user decides. It stays
 * in place through the server lookup and its answer. [code] is null for a link opened from outside.
 */
@Composable
private fun CodeLookupCard(
    code: String?,
    listLoaded: Boolean,
    looking: Boolean,
    failure: PharosFailure?,
    onAskServer: (String) -> Unit,
    onList: () -> Unit,
) {
    // Pharos answers 401 as well as 404 for an id it does not have.
    val unknownCode = failure is PharosFailure.NotFound || failure is PharosFailure.Unauthenticated
    val title = when {
        looking -> "Looking up ${code ?: "the printer code"}…"
        unknownCode -> "The print server did not find ${code ?: "that printer code"}"
        failure != null -> "Could not look up ${code ?: "that printer code"}"
        !listLoaded -> "The printer list has not loaded"
        else -> "No printer here carries the code $code"
    }
    val body = when {
        looking -> "Asking the print server. You will review before release."
        unknownCode -> "Check the code on the label or panel, or choose the printer from the list."
        failure != null -> failure.shortReason()
        !listLoaded -> "Ask the server to find $code. You will review before release."
        else -> "Check the panel code, choose from the list, or ask the server to find it. You will review before release."
    }
    val (background, foreground) = MasonToneSurfaces(MasonTone.Warn)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = background,
        contentColor = foreground,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.announceChanges(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Filled.Help, contentDescription = null, modifier = Modifier.size(24.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(body, style = MaterialTheme.typography.bodyMedium)
                }
            }
            // Actions use the full card width and grow when their labels wrap at larger fonts.
            if (code != null) {
                Button(
                    onClick = { onAskServer(code) },
                    enabled = !looking,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(
                        when {
                            looking -> "Looking up…"
                            failure != null -> "Look up again"
                            else -> "Look up this code"
                        },
                        textAlign = TextAlign.Center,
                    )
                }
            }
            TextButton(onClick = onList, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Pick from the list", textAlign = TextAlign.Center)
            }
        }
    }
}

/** TalkBack reads the content again whenever it changes. */
internal fun Modifier.announceChanges(): Modifier =
    semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }

/** One sentence for a failure shown beside the thing that failed, where advice about addresses is wrong. */
internal fun PharosFailure.shortReason(): String = when (this) {
    is PharosFailure.Offline -> "There is no connection to the print server."
    is PharosFailure.Timeout -> "The print server took too long to answer."
    is PharosFailure.NotFound -> "The print server has no record of it."
    is PharosFailure.Unknown -> (throwable as? java.io.IOException)?.message ?: headline()
    else -> headline()
}.trimEnd().let { if (it.isEmpty() || it.last() in ".!?") it else "$it." }

/** The certificate prompt is raised by a read, so a retry that met one has to start there. */
internal fun Session.askAboutCertificate(failure: PharosFailure?) {
    if (failure is PharosFailure.TlsNotTrusted) refresh()
}

// ---------------------------------------------------------------------------------------------
// §3.8 — Confirm: the server's price, the left-behind jobs, the money sentence, one button.
// ---------------------------------------------------------------------------------------------

@Composable
fun ConfirmRelease(
    state: AppState,
    session: Session,
    router: Router,
    snackbar: SnackbarHostState,
) {
    LaunchedEffect(state.outcome) {
        // The live state: an outcome dismissed a moment ago can still be in this composition's copy.
        if (session.state.value.outcome != null) router.replaceTop(Route.Result)
    }

    val chosen = state.chosen
    val device = state.selectedDevice
    val priceKey = state.priceKey()
    val canReview = priceKey != null
    var printOptions by remember(chosen.map { it.location }) { mutableStateOf(FinishingEdits()) }
    val hasDraftOptions = printOptions != FinishingEdits()
    val canEditOptions = state.capabilities?.finishingUpdateAllowed != false
    val optionsEnabled = !state.mutating
    var answer by remember { mutableStateOf<PricedAnswer?>(null) }
    val preview = answer.priceFor(priceKey)
    var retryPrice by remember { mutableStateOf(0) }
    LaunchedEffect(priceKey, state.updatingFinishing, retryPrice) {
        answer = null
        if (priceKey == null || state.updatingFinishing) return@LaunchedEffect
        // previewCost prices the live printer and funding, so ask only while they are the ones in the key.
        session.state.first { it.priceKey() == priceKey }
        val request = session.previewCost(chosen) { answer = PricedAnswer(priceKey, it) }
        if (request == null) {
            answer = PricedAnswer(priceKey, CostPreview("Not available", state.fundingLabel, failed = true))
        } else {
            try { request.join() } finally { request.cancel() }
        }
    }

    val unconfirmed = state.unconfirmedReleases
    var askAgain by remember(priceKey) { mutableStateOf(false) }
    // Checked against the live state, not the frame that was tapped.
    val release: (Boolean) -> Unit = { confirmedAgain ->
        val live = session.state.value
        when {
            answer.priceFor(live.priceKey())?.releasable != true ->
                session.notify("Something changed after that price. Check the new price, then release.")
            !confirmedAgain && live.unconfirmedReleases.isNotEmpty() -> askAgain = true
            else -> {
                askAgain = false
                session.releaseSelected(live.chosen)
            }
        }
    }
    if (askAgain && unconfirmed.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { askAgain = false },
            icon = { Icon(Icons.Filled.Warning, contentDescription = null) },
            title = { Text("Release again?") },
            text = { Text(unconfirmedSentence(unconfirmed) + " Releasing again can print and charge twice.") },
            confirmButton = {
                TextButton(onClick = { release(true) }, enabled = releaseWaitReason(state, preview) == null) {
                    Text("Release again")
                }
            },
            dismissButton = { TextButton(onClick = { askAgain = false }) { Text("Not now") } },
        )
    }

    Scaffold(
        topBar = { ReleaseTopBar("Review and release", onBack = { router.pop() }) },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (canReview) ReleaseReviewBar(
                state = state,
                preview = preview,
                hasDraftOptions = hasDraftOptions,
                canApplyOptions = canEditOptions && optionsEnabled && printOptions.changesAny(chosen),
                again = unconfirmed.isNotEmpty(),
                onApplyOptions = {
                    session.applyFinishing(chosen, printOptions, onVerified = { printOptions = FinishingEdits() })
                },
                onDiscardOptions = { printOptions = FinishingEdits() },
                onRetryPrice = {
                    session.askAboutCertificate(preview?.failure)
                    retryPrice++
                },
                onRelease = { release(false) },
            )
        },
    ) { bar ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(bar)
                .verticalScroll(rememberScrollState())
                .padding(MasonScreenPadding),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (device == null) {
                EmptyState(
                    icon = Icons.Filled.Print,
                    title = "No printer chosen",
                    body = "Choose a printer to check the price for your selected documents.",
                )
                Button(
                    onClick = { router.replaceTop(Route.Release) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Pick a printer") }
                Spacer(Modifier.height(MasonScrollSpacer))
                return@Column
            }
            if (chosen.isEmpty() && state.outcome == null) {
                EmptyState(
                    icon = Icons.Filled.Inbox,
                    title = "Nothing selected",
                    body = "Go back to the queue and pick the jobs you want at this printer.",
                )
                Button(onClick = { router.reset(Route.Queue) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Back to the queue")
                }
                Spacer(Modifier.height(MasonScrollSpacer))
                return@Column
            }

            if (chosen.any { !it.pending }) {
                NoteCard(title = "Some documents have already been released",
                    body = "Return to the queue and select only documents that are waiting to release.", tone = MasonTone.Warn)
            }

            if (unconfirmed.isNotEmpty()) {
                NoteCard(
                    title = "An earlier release got no answer",
                    body = unconfirmedSentence(unconfirmed) + " Check the printer before releasing again.",
                    modifier = Modifier.announceChanges(),
                    icon = Icons.Filled.Warning,
                    tone = MasonTone.Warn,
                    action = { TextButton(onClick = { router.push(Route.ReleasedJobs) }) { Text("See released jobs") } },
                )
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                val station = stationOf(device, state.host)
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionLabel("Release at this printer")
                    PrinterBuildingDetails(station.building)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RowAvatar(Icons.Filled.Print)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            stationRoom(station)?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                            MonoDetail(device.label)
                            if (ReleaseHandoff.openedFromCode) {
                                // §4 scenario 16: say how the printer was reached; it changes what the
                                // service desk would check first.
                                FactChip(
                                    icon = Icons.Filled.QrCodeScanner,
                                    label = "Opened from a code",
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            } else if (device.location == state.recentDevices.firstOrNull()) {
                                FactChip(
                                    icon = Icons.Filled.History,
                                    label = "Last printer you used",
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                    }
                    val mayChangePrinter = !hasDraftOptions && !state.releasing && !state.updatingFinishing
                    OutlinedButton(
                        onClick = { router.push(Route.Release) },
                        enabled = mayChangePrinter,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("Change printer") }
                    if (hasDraftOptions) {
                        Text(
                            "Apply or discard your print options before changing the printer.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val funding = state.costCenter?.takeIf(String::isNotBlank)?.let { "Charge to $it" } ?: "Pay with your balance"
                    Text(funding, style = MaterialTheme.typography.bodyMedium)
                }
            }

            chosen.singleOrNull()?.let { job ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SectionLabel("Document")
                    Text(job.name ?: "Untitled document", style = MaterialTheme.typography.titleMedium)
                    val details = listOfNotNull(
                        queuePageCount(job),
                        job.finishing?.pagesPerSide?.takeIf { it > 1 }?.let { "$it pages per side" },
                    )
                    if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                }
            }

            if (canReview) {
                SectionLabel("Print options")
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (chosen.size > 1) {
                            Text("Applies to ${chosen.size} selected documents.", style = MaterialTheme.typography.bodyMedium)
                        }
                        PrintOptionControls(chosen, printOptions, canEditOptions, optionsEnabled) { printOptions = it }
                        if (canEditOptions && !optionsEnabled) {
                            Text(
                                "${state.busy}. Print options can change when it finishes.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (chosen.size > 1) {
                SectionLabel("Selected documents")
                chosen.forEach { job ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                job.name ?: "Untitled document",
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 2,
                            )
                            specLine(job).takeIf { it.isNotBlank() }?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

            val balance = state.balanceText
            if (balance != null && balance.contains('-')) {
                NoteCard(
                    title = "Your balance is already $balance",
                    body = "The server decides whether the selected funding source can pay.",
                    icon = Icons.Filled.Payments,
                    tone = MasonTone.Warn,
                )
            }
            // Print options are saved from this screen, and their refusal arrives here.
            state.failure?.let { FailureNote(it, onDismiss = session::dismissFailure) }
        }
    }
}

/** What is known about the newest unanswered release of the selected documents. */
private fun unconfirmedSentence(records: List<ReleaseRecord>): String {
    val latest = records.first()
    val count = records.distinctBy { it.jobLocation }.size
    val what = if (count == 1) "\"${latest.name.ifBlank { "A document" }}\" was" else "$count of these documents were"
    val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(latest.requestedAt))
    return "$what already sent to ${latest.printerName} at $time, and the server never confirmed it. It may already be printing."
}

@Composable
private fun ReleaseReviewBar(
    state: AppState,
    preview: CostPreview?,
    hasDraftOptions: Boolean,
    canApplyOptions: Boolean,
    again: Boolean,
    onApplyOptions: () -> Unit,
    onDiscardOptions: () -> Unit,
    onRetryPrice: () -> Unit,
    onRelease: () -> Unit,
) {
    val count = state.chosen.size
    val waitReason = releaseWaitReason(state, preview)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 6.dp,
    ) {
        Column(
            Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when {
                state.updatingFinishing -> {
                    Text(
                        "Applying print options…",
                        modifier = Modifier.announceChanges(),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    return@Column
                }
                hasDraftOptions -> {
                    if (!canApplyOptions) {
                        Text(
                            if (state.mutating) "${state.busy}. You can apply these options when it finishes."
                            else "These documents cannot take that change.",
                            modifier = Modifier.announceChanges(),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onApplyOptions, enabled = canApplyOptions) { Text("Apply print options") }
                        TextButton(onClick = onDiscardOptions) { Text("Discard changes") }
                    }
                    return@Column
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // One node for every state of the price, so TalkBack hears it change.
                FlowRow(
                    Modifier.weight(1f).announceChanges(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    when {
                        preview == null -> Text("Checking the price…", style = MaterialTheme.typography.bodyMedium)
                        preview.releasable -> {
                            Text("Estimated total", style = MaterialTheme.typography.titleSmall)
                            Text(preview.totalText, style = MaterialTheme.typography.titleMedium)
                        }
                        else -> Column {
                            Text("Price unavailable", style = MaterialTheme.typography.titleSmall)
                            Text(
                                preview.failure?.shortReason() ?: preview.reason
                                    ?: "The server did not price every selected document.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                if (preview != null && !preview.releasable) {
                    TextButton(onClick = onRetryPrice) { Text("Check again") }
                }
            }
            if (state.mutating && !state.releasing && waitReason != null) {
                Text(waitReason, modifier = Modifier.announceChanges(), style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = onRelease,
                enabled = waitReason == null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics { if (waitReason != null) stateDescription = waitReason },
            ) {
                Text(
                    when {
                        state.releasing -> "Releasing…"
                        again -> "Release again…"
                        count == 1 -> "Release job"
                        else -> "Release $count jobs"
                    },
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// §3.9 — Result: an acknowledgement screen, not a page. No back arrow; the user must acknowledge.
// ---------------------------------------------------------------------------------------------

@Composable
fun ReleaseResult(
    state: AppState,
    session: Session,
    router: Router,
) {
    val outcome = state.outcome
    Scaffold(topBar = { ReleaseTopBar("Release result", onBack = null) }) { bar ->
        val haptics = LocalHapticFeedback.current
        val clipboard = LocalClipboardManager.current
        val context = LocalContext.current

        // Once: the outcome changes again when the queue has been checked, which is not a new result.
        LaunchedEffect(Unit) {
            if (outcome != null) {
                haptics.performHapticFeedback(
                    if (outcome.allReleased) HapticFeedbackType.Confirm else HapticFeedbackType.Reject,
                )
            }
        }
        val acknowledge = {
            ReleaseHandoff.openedFromCode = false
            session.clearOutcome()
            router.reset(Route.Queue)
        }
        // No back arrow, but Android's back still has to land somewhere: treat it as acknowledging.
        BackHandler(onBack = acknowledge)

        Column(
            Modifier
                .fillMaxSize()
                .padding(bar)
                .verticalScroll(rememberScrollState())
                .padding(MasonScreenPadding),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (outcome == null) {
                EmptyState(
                    icon = Icons.Filled.DoneAll,
                    title = "Nothing to report",
                    body = "This release was already acknowledged.",
                )
                Button(onClick = { router.reset(Route.Queue) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Back to the queue")
                }
                Spacer(Modifier.height(MasonScrollSpacer))
                return@Column
            }

            val transport = outcome.transport
            val mayHaveLanded = transport != null && releaseMayHaveLanded(transport)
            val tone = when {
                outcome.allReleased -> MasonTone.Ok
                transport != null -> MasonTone.Error
                else -> MasonTone.Warn
            }
            val (bg, fg) = MasonToneSurfaces(tone)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = bg,
                contentColor = fg,
            ) {
                Row(
                    Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    RowAvatar(
                        icon = if (transport != null) Icons.Filled.Error else Icons.Filled.DoneAll,
                        tone = tone,
                        size = 56,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        // "3 of 4 jobs released" — the count is the headline, not a green tick.
                        Text(
                            when {
                                transport == null -> outcome.releasedText
                                mayHaveLanded -> "Release not confirmed"
                                else -> "Release not accepted"
                            },
                            style = MaterialTheme.typography.titleLarge,
                            color = fg,
                            modifier = Modifier.semantics {
                                heading()
                                liveRegion = LiveRegionMode.Assertive
                            },
                        )
                        Text(
                            when {
                                transport != null && mayHaveLanded -> "${transport.shortReason()} The documents may have " +
                                    "been released anyway. Check each one below before trying again."

                                transport != null -> transport.shortReason()

                                outcome.refused.isEmpty() ->
                                    "${outcome.printer} · the server accepted the release. Printing is not yet confirmed."

                                else -> {
                                    val k = outcome.refused.size
                                    "${outcome.printer} · $k ${jobWord(k)} " +
                                        "${if (k == 1) "was" else "were"} refused and " +
                                        "${if (k == 1) "is" else "are"} still in the queue."
                                }
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = fg,
                        )
                    }
                }
            }

            if (outcome.released.isNotEmpty() || mayHaveLanded || (transport == null && outcome.refused.size < outcome.requested)) {
                StopPrintingGuide(outcome.printer, state.selectedDevice?.make, state.host, showQuickStep = true)
            }

            FilledTonalButton(
                onClick = {
                    session.clearOutcome()
                    router.reset(Route.Queue)
                    router.push(Route.ReleasedJobs)
                }, modifier = Modifier.fillMaxWidth(),
            ) { Text("Released jobs and cancellation") }

            SectionLabel("Each job")
            outcome.released.forEach { loc ->
                val job = state.jobs.firstOrNull { it.location == loc }
                ResultRow(
                    icon = Icons.Filled.CheckCircle,
                    tone = MasonTone.Ok,
                    name = job?.name ?: outcome.releasedNames[loc] ?: loc.substringAfterLast('/'),
                    amount = job?.let { releaseMoney(state, it.cost) },
                    line = "Release accepted · printing not confirmed.",
                )
            }
            outcome.refused.forEach { rj ->
                if (transport != null) {
                    val verdict = queueVerdict(rj.queue, mayHaveLanded)
                    ResultRow(
                        icon = if (mayHaveLanded) Icons.Filled.Warning else Icons.Filled.Error,
                        tone = if (mayHaveLanded) MasonTone.Warn else MasonTone.Error,
                        name = rj.name,
                        amount = null,
                        chip = verdict.chip,
                        line = verdict.line,
                        live = true,
                    )
                } else {
                    ResultRow(
                        icon = Icons.Filled.Error,
                        tone = MasonTone.Error,
                        name = rj.name,
                        amount = null,
                        chip = "Refused",
                        // The server's sentence, verbatim inside quotes — the prototype's exact frame.
                        // Client prose never fronts a server-supplied one (§7.1 #1); GMU's own
                        // JobRelease_JobsFailedCosting line wins over anything this app could say.
                        line = if (rj.reason != null) "Refused. The server said: “${rj.reason}”"
                        else "Refused. The server gave no reason for this job. Ask the service desk.",
                    )
                }
            }
            if (transport != null && outcome.refused.any { it.queue != QueueCheck.StillWaiting && it.queue != QueueCheck.NoLongerWaiting }) {
                OutlinedButton(
                    onClick = { session.refresh() },
                    enabled = !state.refreshing,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(if (state.refreshing) "Checking your queue…" else "Check the queue again") }
            }
            if (transport == null && outcome.refused.isNotEmpty() && state.chosen.any { it.pending }) {
                OutlinedButton(
                    onClick = {
                        session.clearOutcome()
                        router.reset(Route.Queue)
                        router.push(Route.Confirm)
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("Review the refused documents") }
            }

            SectionLabel("What moved")
            MonoBlock(
                buildString {
                    appendLine("Printer".padEnd(16) + outcome.printer)
                    appendLine(
                        "Balance".padEnd(16) + "${outcome.balanceBefore ?: "—"} → " +
                            if (transport != null) "not confirmed" else outcome.balanceAfter ?: "—",
                    )
                    append("Asked to charge".padEnd(16) + outcome.fundingIntent)
                },
            )
            Text(
                if (outcome.fundingIntent != "My own balance") {
                    // §7.1 #4: never "Charged to X" off a write — quote what was asked, and who
                    // actually confirms it.
                    "The release asked to charge ${outcome.fundingIntent}. A cost centre leaves " +
                        "your balance untouched. And the server, not this app, confirms it moved."
                } else {
                    "Money moves when the server says it moved. If it drew from more than one " +
                        "purse, the server set the order; Mason Print only reports what came back."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Button(
                onClick = acknowledge,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) { Text("Back to the queue") }
            OutlinedButton(
                onClick = {
                    clipboard.setText(
                        AnnotatedString(
                            releaseReportText(outcome, state.host, state.apiVersion) { loc ->
                                state.jobs.firstOrNull { it.location == loc }?.name
                                    ?: outcome.releasedNames[loc]
                                    ?: loc.substringAfterLast('/')
                            },
                        ),
                    )
                    android.widget.Toast
                        .makeText(context, "Copied for the service desk", android.widget.Toast.LENGTH_SHORT)
                        .show()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                ButtonGlyph(Icons.Filled.ContentCopy)
                Text("Copy this for the service desk")
            }

            Spacer(Modifier.height(MasonScrollSpacer))
        }
    }
}

/** What can honestly be said about one document of a release that was not acknowledged. */
internal data class QueueVerdict(val chip: String, val line: String)

/** Leaving the queue is not proof of printing, and GMU can still list a job it has started. */
internal fun queueVerdict(queue: QueueCheck?, mayHaveLanded: Boolean): QueueVerdict = when {
    queue == QueueCheck.NoLongerWaiting -> QueueVerdict(
        "No longer waiting",
        "It has left your queue, so it was probably released. Check the printer before sending it again.",
    )
    !mayHaveLanded -> QueueVerdict("Not released", "The server did not take this release. You can try again.")
    queue == QueueCheck.StillWaiting -> QueueVerdict(
        "Still waiting",
        "Your queue still lists it, so it was probably not released. Check the printer, then try again.",
    )
    queue == QueueCheck.Checking -> QueueVerdict("Checking", "Checking whether it is still in your queue…")
    else -> QueueVerdict(
        "Unconfirmed",
        "Your queue could not be checked. Check the printer and Released jobs before trying again.",
    )
}

@Composable
private fun ResultRow(
    icon: ImageVector,
    tone: MasonTone,
    name: String,
    amount: String?,
    chip: String? = null,
    line: String,
    live: Boolean = false,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RowAvatar(icon, tone = tone, size = 40)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 2)
                Text(
                    line,
                    modifier = if (live) Modifier.announceChanges() else Modifier,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (chip != null) {
                    FactChip(
                        icon = Icons.Filled.Block,
                        label = chip,
                        tone = tone,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            if (amount != null) MoneyText(amount)
        }
    }
}

/**
 * The clipboard artifact for the service desk, as a pure function so a test can pin it.
 *
 * It quotes, it does not summarise: the refused reason is the server's byte-for-byte sentence and
 * the money line is the pair of balance reads — the two things the desk asks for on the phone.
 */
internal fun releaseReportText(
    outcome: ReleaseOutcome,
    host: String,
    apiVersion: String?,
    nameFor: (String) -> String,
): String = buildString {
    appendLine("Mason Print. Release report")
    appendLine("Server: $host${apiVersion?.let { " (API $it)" } ?: ""}")
    appendLine("Printer: ${outcome.printer}")
    appendLine(
        "Requested ${outcome.requested} · released ${outcome.released.size} · " +
            "${if (outcome.transport == null) "refused" else "unconfirmed"} ${outcome.refused.size}",
    )
    appendLine("Asked to charge: ${outcome.fundingIntent}")
    // Without an answer the balance was not read again, so the old number would be a claim.
    appendLine("Balance: ${outcome.balanceBefore ?: "—"} → ${outcome.balanceAfter?.takeIf { outcome.transport == null } ?: "—"}")
    outcome.transport?.let { appendLine("No answer from the server: ${it.headline()}") }
    if (outcome.released.isNotEmpty()) {
        appendLine("Released:")
        outcome.released.forEach { appendLine("- ${nameFor(it)}") }
    }
    if (outcome.refused.isNotEmpty()) {
        appendLine(if (outcome.transport == null) "Refused:" else "Release unconfirmed:")
        outcome.refused.forEach { job ->
            val said = outcome.transport?.let { queueVerdict(job.queue, releaseMayHaveLanded(it)) }
                ?.let { "${it.chip}. ${it.line}" }
            appendLine("- ${job.name}: ${said ?: job.reason ?: "no reason given by the server"}")
        }
    }
}.trimEnd()
