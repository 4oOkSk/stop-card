package io.github.user4ooksk.stopcard.ui.apps

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.user4ooksk.stopcard.AppGraph.BackgroundOperation
import io.github.user4ooksk.stopcard.R
import io.github.user4ooksk.stopcard.model.RuleMode
import io.github.user4ooksk.stopcard.ui.Protection
import io.github.user4ooksk.stopcard.ui.apps.AppsViewModel.Filter
import io.github.user4ooksk.stopcard.ui.components.AppIcon
import io.github.user4ooksk.stopcard.ui.graphViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(contentPadding: PaddingValues) {
    val viewModel = graphViewModel { AppsViewModel(it) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val search by viewModel.search.collectAsStateWithLifecycle()
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val editing by viewModel.editing.collectAsStateWithLifecycle()
    val bulkSelection by viewModel.bulkSelection.collectAsStateWithLifecycle()
    val undo by viewModel.undoNotice.collectAsStateWithLifecycle()
    val stopResult by viewModel.stopResult.collectAsStateWithLifecycle()
    val backgroundErrors by viewModel.backgroundErrors.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    LaunchedEffect(notice) {
        val value = notice ?: return@LaunchedEffect
        snackbar.showSnackbar(
            message = value,
            withDismissAction = true,
            duration = SnackbarDuration.Long,
        )
        viewModel.notice.compareAndSet(value, null)
    }

    LaunchedEffect(stopResult, selected) {
        val result = stopResult ?: return@LaunchedEffect
        if (selected != result.packageName) {
            snackbar.showSnackbar(result.message, withDismissAction = true, duration = SnackbarDuration.Long)
            viewModel.stopResult.compareAndSet(result, null)
        }
    }

    BackHandler(enabled = search.expanded, onBack = viewModel::closeSearch)

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Column(Modifier.padding(bottom = contentPadding.calculateBottomPadding())) {
                undo?.let { value ->
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(value.message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            TextButton(enabled = !editing, onClick = { viewModel.undo(value) }) { Text("撤销") }
                            IconButton(enabled = !editing, onClick = { viewModel.undoNotice.compareAndSet(value, null) }) {
                                Icon(Icons.Rounded.Close, contentDescription = "关闭撤销提示")
                            }
                        }
                    }
                }
            }
        },
        topBar = {
            TopAppBar(
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    if (search.expanded) {
                        IconButton(onClick = viewModel::closeSearch) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_close_search))
                        }
                    }
                },
                title = {
                    if (search.expanded) {
                        SearchField(query = search.query, onQueryChange = viewModel::updateQuery)
                    } else {
                        Text(stringResource(R.string.apps_title))
                    }
                },
                actions = {
                    if (!search.expanded) {
                        IconButton(onClick = viewModel::openSearch) {
                            Icon(Icons.Rounded.Search, contentDescription = stringResource(R.string.action_search))
                        }
                    } else if (search.query.isNotEmpty()) {
                        IconButton(onClick = { viewModel.updateQuery("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close_search))
                        }
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.action_more))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_show_system)) },
                                trailingIcon = { Checkbox(checked = state.showSystem, onCheckedChange = null) },
                                onClick = {
                                    menuOpen = false
                                    viewModel.setShowSystem(!state.showSystem)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_block_shown)) },
                                enabled = !state.loading && !editing,
                                onClick = {
                                    menuOpen = false
                                    viewModel.openBulk(state.items, RuleMode.BLOCK)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.menu_allow_shown)) },
                                enabled = !state.loading && !editing,
                                onClick = {
                                    menuOpen = false
                                    viewModel.openBulk(state.items, RuleMode.ALLOW)
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + 16.dp,
            ),
        ) {
            item(key = "filters") {
                FilterRow(filter = filter, counts = state.counts, onSelect = { viewModel.filter.value = it })
            }
            val syncMessage = state.syncMessage ?: if (state.protection == Protection.Pending) "配置待生效，等待模块确认。" else null
            if (syncMessage != null) item(key = "sync") { AppsMessage(syncMessage) }
            if (BackgroundOperation.APPS in backgroundErrors) item(key = "apps-error") {
                AppsMessage("应用列表更新失败，正在重试。")
            }
            if (BackgroundOperation.PACKAGE_WATCH in backgroundErrors) item(key = "watch-error") {
                AppsMessage("无法监听应用安装和卸载。请在设置中查看诊断。")
            }
            when {
                state.loading && BackgroundOperation.APPS in backgroundErrors -> Unit
                state.loading -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                state.items.isEmpty() -> item(key = "empty") {
                    Text(
                        if (search.query.isNotBlank()) stringResource(R.string.apps_empty_search, search.query) else stringResource(R.string.apps_empty_filter),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(48.dp),
                    )
                }
                else -> items(state.items, key = { it.app.packageName }) { item ->
                    AppRow(
                        item = item,
                        onToggle = { viewModel.setAllowed(item.app.packageName, it) },
                        onClick = { selected = item.app.packageName },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }

    val selectedItem = selected?.let { state.all[it] }
    if (selectedItem != null) {
        AppDetailSheet(
            item = selectedItem,
            protection = state.protection,
            syncMessage = state.syncMessage,
            viewModel = viewModel,
            onDismiss = { selected = null },
        )
    }
    // The app went away (uninstalled) while its details were open.
    LaunchedEffect(selected, state.loading, selectedItem) {
        if (selected != null && !state.loading && selectedItem == null) selected = null
    }

    bulkSelection?.let { selection ->
        val count = selection.targets.size
        AlertDialog(
            onDismissRequest = { viewModel.bulkSelection.value = null },
            title = {
                Text(
                    if (selection.mode == RuleMode.BLOCK) {
                        pluralStringResource(R.plurals.apps_bulk_confirm_block, count, count)
                    } else {
                        pluralStringResource(R.plurals.apps_bulk_confirm_allow, count, count)
                    }
                )
            },
            text = {
                if (selection.unidentified > 0) Text("有 ${selection.unidentified} 个应用的安装身份无法确认，将跳过。")
            },
            confirmButton = {
                TextButton(
                    enabled = count > 0 && !editing,
                    onClick = viewModel::confirmBulk,
                ) { Text(stringResource(R.string.apps_bulk_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.bulkSelection.value = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun AppsMessage(message: String) {
    Text(
        message,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit) {
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    TextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text(stringResource(R.string.apps_search_hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
    )
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
}

@Composable
private fun FilterRow(filter: Filter, counts: Map<Filter, Int>, onSelect: (Filter) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (option in Filter.entries) {
            val count = counts[option] ?: 0
            val label = when (option) {
                Filter.ALL -> "全部"
                Filter.MANAGED -> "受管"
                Filter.EXEMPT -> "例外"
                Filter.CARD -> "有卡"
            }
            FilterChip(
                selected = filter == option,
                onClick = { onSelect(option) },
                label = { Text("$label  $count") },
                leadingIcon = if (filter == option) {
                    { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
                } else {
                    null
                },
            )
        }
    }
}

@Composable
private fun AppRow(
    item: AppsViewModel.Item,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val status = item.statusLabel()
    ListItem(
        modifier = modifier.clickable(onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = { AppIcon(item.app.packageName, size = 40.dp) },
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.app.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.app.isSystem) {
                    Spacer(Modifier.width(8.dp))
                    Badge(stringResource(R.string.app_system_badge))
                }
            }
        },
        supportingContent = {
            Text(
                status,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = when {
                    item.cards > 0 || item.visible -> MaterialTheme.colorScheme.primary
                    item.exempt -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        },
        trailingContent = {
            Switch(
                checked = item.exempt,
                onCheckedChange = onToggle,
                enabled = !item.isProtected,
                modifier = Modifier.semantics { contentDescription = "允许后台运行的本地规则" },
            )
        },
    )
}

@Composable
fun Badge(text: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}
