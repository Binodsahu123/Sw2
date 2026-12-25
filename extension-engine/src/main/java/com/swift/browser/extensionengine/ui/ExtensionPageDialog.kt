package com.swift.browser.extensionengine.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.swift.browser.extensionengine.ExtensionEngineApi
import com.swift.browser.extensionengine.ExtensionSurfaceType
import com.swift.browser.extensionengine.ParsedExtension

/**
 * Host for options pages, popup windows, DevTools panels, and other user-visible extension pages.
 * Renders embedded options (`openInTab = false`) and `POPUP_WINDOW` surfaces as centered modal cards
 * matching Kiwi/Chromium sizing; full-screen otherwise.
 */
@Composable
fun ExtensionPageDialog(
    show: Boolean,
    extension: ParsedExtension?,
    pageUrl: String?,
    api: ExtensionEngineApi,
    title: String = "Extension page",
    surfaceType: ExtensionSurfaceType = ExtensionSurfaceType.EXTENSION_PAGE,
    openInTab: Boolean = false,
    onDismiss: () -> Unit
) {
    if (!show || extension == null || pageUrl.isNullOrBlank()) return

    var isLoading by remember(extension.id, pageUrl) { mutableStateOf(true) }
    var reloadKey by remember(extension.id, pageUrl) { mutableIntStateOf(0) }
    var isDevToolsExpanded by remember(extension.id, pageUrl) { mutableStateOf(false) }
    val activeTabId = remember(extension.id, pageUrl) { api.getActiveTabId() }
    val isEmbeddedModal = (surfaceType == ExtensionSurfaceType.OPTIONS_PAGE && !openInTab) ||
        surfaceType == ExtensionSurfaceType.POPUP_WINDOW
    val isDevToolsDocked = surfaceType == ExtensionSurfaceType.DEVTOOLS_PANEL

    BackHandler(enabled = true, onBack = onDismiss)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (isEmbeddedModal || (isDevToolsDocked && !isDevToolsExpanded)) {
                        Modifier
                            .background(MaterialTheme.colorScheme.scrim.copy(alpha = if (isEmbeddedModal) 0.55f else 0.30f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onDismiss
                            )
                    } else {
                        Modifier
                    }
                ),
            contentAlignment = if (isDevToolsDocked && !isDevToolsExpanded) Alignment.BottomCenter else Alignment.Center
        ) {
            val isWideScreen = maxWidth >= 600.dp
            val containerModifier = when {
                isEmbeddedModal -> {
                    if (isWideScreen) {
                        val maxOptHeight = minOf(640.dp, maxHeight * 0.90f)
                        Modifier
                            .widthIn(min = 400.dp, max = 680.dp)
                            .fillMaxWidth(0.88f)
                            .heightIn(min = 360.dp, max = maxOptHeight)
                    } else {
                        Modifier
                            .fillMaxWidth(0.94f)
                            .heightIn(min = 320.dp, max = maxHeight * 0.85f)
                    }
                }
                isDevToolsDocked && !isDevToolsExpanded -> {
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(if (isWideScreen) 0.48f else 0.62f)
                }
                else -> Modifier.fillMaxSize()
            }
            val containerShape = when {
                isEmbeddedModal -> RoundedCornerShape(18.dp)
                isDevToolsDocked && !isDevToolsExpanded -> RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                else -> RoundedCornerShape(0.dp)
            }

            Surface(
                modifier = containerModifier
                    .then(
                        if (isEmbeddedModal || (isDevToolsDocked && !isDevToolsExpanded)) {
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {}
                            )
                        } else {
                            Modifier
                        }
                    ),
                shape = containerShape,
                tonalElevation = if (isEmbeddedModal || isDevToolsDocked) 6.dp else 0.dp,
                shadowElevation = if (isEmbeddedModal || isDevToolsDocked) 12.dp else 0.dp,
                color = MaterialTheme.colorScheme.background
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (!isEmbeddedModal) Modifier.navigationBarsPadding() else Modifier)
                ) {
                    Surface(
                        tonalElevation = 3.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (!isEmbeddedModal && (!isDevToolsDocked || isDevToolsExpanded)) Modifier.statusBarsPadding() else Modifier)
                                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                        ExtensionBrandIcon(
                            extension = extension,
                            api = api,
                            tabId = activeTabId,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = extension.name,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = title,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp
                            )
                        }
                        if (isDevToolsDocked) {
                            IconButton(
                                onClick = { isDevToolsExpanded = !isDevToolsExpanded },
                                modifier = Modifier.testTag("extension_devtools_expand_button")
                            ) {
                                Icon(
                                    imageVector = if (isDevToolsExpanded) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                                    contentDescription = if (isDevToolsExpanded) "Dock DevTools panel" else "Expand DevTools panel"
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                if (api.openUrlInTab(pageUrl)) {
                                    onDismiss()
                                }
                            },
                            modifier = Modifier.testTag("extension_page_open_tab_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open in new tab")
                        }
                        IconButton(
                            onClick = {
                                isLoading = true
                                reloadKey++
                            },
                            modifier = Modifier.testTag("extension_page_reload_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Reload Page")
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("extension_page_close_button")
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Close")
                        }
                    }
                }

                if (isLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(MaterialTheme.colorScheme.surface)
                ) {
                    key(reloadKey) {
                        val pageHost = remember(extension.id, pageUrl, surfaceType, activeTabId, reloadKey) {
                            when (surfaceType) {
                                ExtensionSurfaceType.OPTIONS_PAGE -> ExtensionUiHost.OptionsHost(
                                    extensionId = extension.id,
                                    optionsUrl = pageUrl
                                )
                                ExtensionSurfaceType.DEVTOOLS_PANEL -> ExtensionUiHost.DevToolsHost(
                                    extensionId = extension.id,
                                    devtoolsUrl = pageUrl,
                                    tabId = activeTabId
                                )
                                else -> ExtensionUiHost.ExtensionPageHost(
                                    extensionId = extension.id,
                                    pageUrl = pageUrl,
                                    tabId = activeTabId
                                )
                            }
                        }

                        GenericExtensionPageView(
                            extensionId = extension.id,
                            pageUrl = pageUrl,
                            api = api,
                            tabId = activeTabId,
                            uiHost = pageHost,
                            onPageFinished = { isLoading = false },
                            onCloseWindow = onDismiss,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }
}
}
