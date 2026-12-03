package com.muxlume.app.ui.live

import com.muxlume.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.SortByAlpha
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.muxlume.app.AppContainer
import com.muxlume.app.container
import com.muxlume.app.data.db.FavoriteEntity
import com.muxlume.app.data.db.ItemEntity
import com.muxlume.app.data.db.ItemKind
import com.muxlume.app.data.db.SourceEntity
import com.muxlume.app.ui.Nav
import com.muxlume.app.ui.components.Artwork
import com.muxlume.app.ui.components.EmptyState
import com.muxlume.app.ui.components.PillRow
import com.muxlume.app.ui.components.pressable
import com.muxlume.app.ui.guide.NowNextLine
import com.muxlume.app.ui.guide.rememberNowNext
import com.muxlume.app.ui.main.BottomBarSpace
import com.muxlume.app.ui.main.TopHeader
import com.muxlume.app.playback.ChannelList
import com.muxlume.app.playback.MediaIds
import com.muxlume.app.ui.playChannel
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import kotlinx.coroutines.flow.Flow
import com.muxlume.app.ui.theme.Mux
import com.muxlume.app.ui.theme.MuxTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Group filter: all channels, favorites, or one provider group. */
sealed interface GroupFilter {
    data object Categories : GroupFilter
    data object All : GroupFilter
    data object Favorites : GroupFilter
    data class Group(val title: String) : GroupFilter
}

data class Browse(val sourceId: Long?, val filter: GroupFilter, val alphabetical: Boolean)

/**
 * Shared by Live TV, Movies and Series: one source at a time, provider groups as pills,
 * favorites as a filter, provider order or A-Z.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowseViewModel(private val c: AppContainer, val kind: ItemKind) : ViewModel() {
    private val defaultFilter = if (kind == ItemKind.LIVE) GroupFilter.Categories else GroupFilter.All
    private val expandedBySource = mutableMapOf<Long, GroupFilter.Group>()
    val browse = MutableStateFlow(Browse(null, defaultFilter, false))

    val sources: StateFlow<List<SourceEntity>?> = c.sources.sources
        .map { list -> list.filter { s -> s.lastError != null || s.refreshedAt == null || countOf(s) > 0 } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private fun countOf(s: SourceEntity) = when (kind) {
        ItemKind.LIVE -> s.liveCount
        ItemKind.MOVIE -> s.movieCount
        ItemKind.SERIES -> s.seriesCount
    }

    /** The selected source, or the first one with items of this kind. */
    val sourceId: StateFlow<Long?> = combine(sources, browse) { list, b ->
        list?.let { l -> b.sourceId?.takeIf { id -> l.any { it.id == id } } ?: (l.firstOrNull { countOf(it) > 0 } ?: l.firstOrNull())?.id }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val groups = combine(sourceId, c.lock.unlocked, ::Pair)
        .flatMapLatest { (id, unlocked) -> if (id == null) flowOf(null) else c.db.items().groups(id, kind, unlocked).map { id to it } }
        .onEach { if (kind == ItemKind.LIVE && it != null) discardMissingCategory(it.first, it.second) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Loaded a page at a time, so groups with hundreds of thousands of channels stay light. */
    val items: Flow<PagingData<ItemEntity>> = combine(sourceId, browse, c.lock.unlocked, ::Triple).flatMapLatest { (id, b, unlocked) ->
        if (id == null || b.filter == GroupFilter.Categories) {
            flowOf(PagingData.empty())
        } else {
            Pager(PagingConfig(pageSize = PAGE_SIZE)) {
                if (b.filter is GroupFilter.Favorites) c.db.items().favoritesPage(kind, id, unlocked)
                else c.db.items().page(id, kind, (b.filter as? GroupFilter.Group)?.title, b.alphabetical, unlocked)
            }.flow
        }
    }.cachedIn(viewModelScope)

    /** Favorite channel keys for the current playlist. */
    val favorites: StateFlow<Set<String>> = sourceId.flatMapLatest { id -> if (id == null) flowOf(emptyList()) else c.db.favorites().keys(id) }
        .map { it.toSet() }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun selectSource(id: Long) {
        if (sourceId.value != id) browse.value = Browse(id, expandedBySource[id] ?: defaultFilter, browse.value.alphabetical)
    }

    fun showCategories() {
        sourceId.value?.let(expandedBySource::remove)
        filter(GroupFilter.Categories)
    }

    private fun discardMissingCategory(id: Long, groups: List<String>) {
        val remembered = expandedBySource[id] ?: return
        if (remembered.title in groups) return
        expandedBySource.remove(id)
        val selection = browse.value
        if (selection.sourceId != null && selection.sourceId != id) return
        if (sourceId.value == id && selection.filter == remembered) filter(GroupFilter.Categories)
    }

    fun toggleCategory(id: Long, title: String) {
        val category = GroupFilter.Group(title)
        if (browse.value.filter == category) {
            expandedBySource.remove(id)
            filter(GroupFilter.Categories)
        } else {
            expandedBySource[id] = category
            filter(category)
        }
    }

    fun filter(f: GroupFilter) { browse.value = browse.value.copy(filter = f) }
    fun toggleSort() { browse.value = browse.value.copy(alphabetical = !browse.value.alphabetical) }

    fun moveFavorite(item: ItemEntity, up: Boolean) = viewModelScope.launch {
        c.db.favorites().move(item, sourceId.value, c.lock.unlockedNow(), up)
    }

    fun toggleFavorite(item: ItemEntity, isFavorite: Boolean) = viewModelScope.launch {
        if (isFavorite) c.db.favorites().remove(item.sourceId, item.stableKey)
        else c.db.favorites().add(FavoriteEntity(item.sourceId, item.stableKey, System.currentTimeMillis()))
    }

    private companion object {
        const val PAGE_SIZE = 60
    }
}

/** The list as shown, so channel up/down in the player follows it. */
private fun Browse.channelList(sourceId: Long): ChannelList = when (val f = filter) {
    GroupFilter.Favorites -> ChannelList(ChannelList.Order.FAVORITES, group = null, favoritesSourceId = sourceId)
    else -> ChannelList(if (alphabetical) ChannelList.Order.NAME else ChannelList.Order.PROVIDER, (f as? GroupFilter.Group)?.title)
}

/** True once the first page has loaded and the list is empty (not while it's still loading). */
val LazyPagingItems<*>.isLoadedEmpty: Boolean get() = itemCount == 0 && loadState.refresh is LoadState.NotLoading

@Composable
fun LiveScreen(nav: Nav) {
    val context = LocalContext.current
    val vm: BrowseViewModel = viewModel(key = "live") { BrowseViewModel(context.container, ItemKind.LIVE) }
    val sources by vm.sources.collectAsStateWithLifecycle()
    val sourceId by vm.sourceId.collectAsStateWithLifecycle()
    val browse by vm.browse.collectAsStateWithLifecycle()
    val sourceGroups by vm.groups.collectAsStateWithLifecycle()
    val channels = vm.items.collectAsLazyPagingItems()
    val favorites by vm.favorites.collectAsStateWithLifecycle()
    val guide = sources?.firstOrNull { it.id == sourceId }?.guideEnabled == true
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var options by remember { mutableStateOf<ItemEntity?>(null) }
    val categories = browse.filter == GroupFilter.Categories || browse.filter is GroupFilter.Group
    val expanded = (browse.filter as? GroupFilter.Group)?.title
    val groups = sourceGroups?.takeIf { it.first == sourceId }?.second
    // Keep the list anchored while expanding or returning from playback.
    var seen by rememberSaveable { mutableStateOf<String?>(null) }
    val mode = if (categories) GroupFilter.Categories else browse.filter
    LaunchedEffect(mode, sourceId, browse.alphabetical) {
        val now = "$sourceId|$mode|${browse.alphabetical}"
        if (seen != null && seen != now) listState.scrollToItem(0)
        seen = now
    }

    Column(Modifier.fillMaxSize()) {
        TopHeader(
            stringResource(R.string.live_live_tv), onSearch = nav::search,
            actions = { IconButton(nav::guide) { Icon(Icons.Rounded.CalendarMonth, stringResource(R.string.guide_title), tint = MuxTheme.TextPrimary) } },
        )
        val list = sources ?: return@Column
        if (list.isEmpty()) {
            EmptyState(
                stringResource(R.string.live_no_channels_yet),
                stringResource(R.string.live_add_an_m3u_playlist_or),
                action = stringResource(R.string.live_add_a_playlist),
                onAction = { nav.addSource() },
            )
            return@Column
        }
        BrowseFilters(vm, list, sourceId, browse, emptyList(), categories = true)
        val id = sourceId ?: return@Column
        if (if (categories) groups?.isEmpty() == true else channels.isLoadedEmpty) {
            EmptyState(
                stringResource(if (browse.filter is GroupFilter.Favorites) R.string.live_no_favorites_here else R.string.live_nothing_in_this_list),
                stringResource(if (browse.filter is GroupFilter.Favorites) R.string.live_tap_the_star_next_to else R.string.live_this_playlist_has_no_live),
            )
            return@Column
        }
        val channelRows: LazyListScope.() -> Unit = {
            val first = channels.itemSnapshotList.items.firstOrNull()
            val matches = first?.let { it.sourceId == id && (!categories || it.groupTitle == expanded) } == true
            items(if (matches) channels.itemCount else 0, key = channels.itemKey { "channel|${MediaIds.of(it.sourceId, it.stableKey)}" }) { i ->
                val ch = channels[i]
                if (ch == null) {
                    Spacer(Modifier.height(68.dp)) // give Paging placeholders a real size
                    return@items
                }
                val fav = ch.stableKey in favorites
                ChannelRow(
                    ch, fav, guide,
                    onClick = { scope.launch { if (context.playChannel(ch, browse.channelList(id))) nav.player() } },
                    onFavorite = { vm.toggleFavorite(ch, fav) },
                    onOptions = { options = ch },
                )
            }
        }
        LazyColumn(state = listState, contentPadding = PaddingValues(bottom = BottomBarSpace + 16.dp, top = 8.dp)) {
            if (categories) {
                groups.orEmpty().forEach { group ->
                    item(key = "group|$id|$group") { CategoryRow(group, group == expanded) { vm.toggleCategory(id, group) } }
                    if (group == expanded) channelRows()
                }
            } else {
                channelRows()
            }
        }
        options?.let { ch ->
            // Only in the Favorites list: its position among the rows shown decides what can move where.
            val move = if (browse.filter is GroupFilter.Favorites) {
                val snapshot = channels.itemSnapshotList
                val loadedIndex = snapshot.items.indexOfFirst { it.id == ch.id }
                if (loadedIndex < 0) null else {
                    val at = snapshot.placeholdersBefore + loadedIndex
                    FavoriteMove(at > 0, at < channels.itemCount - 1) { up -> vm.moveFavorite(ch, up) }
                }
            } else null
            ChannelOptionsSheet(ch, move) { options = null }
        }
    }
}

@Composable
private fun CategoryRow(group: String, expanded: Boolean, onClick: () -> Unit) {
    val state = stringResource(if (expanded) R.string.live_category_expanded else R.string.live_category_collapsed)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).pressable(onClick)
            .semantics { stateDescription = state }.padding(horizontal = Mux.ScreenPadding, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(group.ifEmpty { stringResource(R.string.live_ungrouped) }, Modifier.weight(1f), color = MuxTheme.TextPrimary, style = MaterialTheme.typography.titleMedium)
        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = MuxTheme.TextSecondary)
    }
}

@Composable
fun BrowseFilters(vm: BrowseViewModel, sources: List<SourceEntity>, sourceId: Long?, browse: Browse, groups: List<String>, categories: Boolean = false) {
    if (sources.size > 1) {
        PillRow(sources.map { it.name }, sources.indexOfFirst { it.id == sourceId }, { vm.selectSource(sources[it].id) })
        Spacer(Modifier.height(8.dp))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        val filters: List<GroupFilter> = if (categories) listOf(GroupFilter.Categories, GroupFilter.All, GroupFilter.Favorites)
        else listOf(GroupFilter.All, GroupFilter.Favorites) + groups.map { GroupFilter.Group(it) }
        val labels = filters.map {
            when (it) {
                GroupFilter.Categories -> stringResource(R.string.live_categories)
                GroupFilter.All -> stringResource(R.string.live_all)
                GroupFilter.Favorites -> stringResource(R.string.live_favorites)
                is GroupFilter.Group -> it.title.ifEmpty { stringResource(R.string.live_ungrouped) }
            }
        }
        val selected = when (val f = browse.filter) {
            is GroupFilter.Group -> if (categories) 0 else filters.indexOf(f).coerceAtLeast(0)
            else -> filters.indexOf(f).coerceAtLeast(0)
        }
        PillRow(labels, selected, { i -> if (filters[i] == GroupFilter.Categories) vm.showCategories() else vm.filter(filters[i]) }, Modifier.weight(1f))
        IconButton(vm::toggleSort) {
            Icon(
                Icons.Rounded.SortByAlpha,
                stringResource(if (browse.alphabetical) R.string.live_sort_by_provider_order else R.string.live_sort_a_to_z),
                tint = if (browse.alphabetical) MuxTheme.Accent else MuxTheme.TextSecondary,
            )
        }
    }
}

@Composable
private fun ChannelRow(ch: ItemEntity, favorite: Boolean, guide: Boolean, onClick: () -> Unit, onFavorite: () -> Unit, onOptions: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .pressable(onClick, label = stringResource(R.string.live_play, ch.name), onLongClick = onOptions, longClickLabel = stringResource(R.string.channel_options))
            .padding(horizontal = Mux.ScreenPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(
            ch.logo, ch.name, ch.sourceId, Modifier.size(width = 72.dp, height = 52.dp).clip(Mux.CardShape).background(MuxTheme.Raised).padding(6.dp),
            contentScale = ContentScale.Fit, monogramSize = 16,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(ch.name, style = MaterialTheme.typography.titleMedium, color = MuxTheme.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(ch.number?.toString(), ch.groupTitle.ifEmpty { null }).joinToString(" · ")
            if (meta.isNotEmpty()) Text(meta, style = MaterialTheme.typography.bodySmall, color = MuxTheme.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            NowNextLine(rememberNowNext(ch.sourceId, ch.stableKey, guide).value)
        }
        IconButton(onFavorite) {
            Icon(
                if (favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                if (favorite) stringResource(R.string.live_remove_from_favorites, ch.name) else stringResource(R.string.live_add_to_favorites, ch.name),
                tint = if (favorite) MuxTheme.Accent else MuxTheme.TextSecondary,
            )
        }
    }
}
