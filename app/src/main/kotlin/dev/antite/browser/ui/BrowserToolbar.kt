package dev.antite.browser.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.antite.browser.Browser
import dev.antite.browser.R
import dev.antite.browser.Urls
import dev.antite.browser.find
import dev.antite.browser.hideFind
import dev.antite.browser.l10n.T
import dev.antite.browser.pageInfo
import kotlin.math.roundToInt

@Composable
internal fun Toolbar(b: Browser, modifier: Modifier) {
    val p = LocalPalette.current
    val t = b.current
    val inc = t?.incognito == true
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var field by remember { mutableStateOf(TextFieldValue("")) }
    var hadFocus by remember { mutableStateOf(false) }

    LaunchedEffect(b.urlFocused) {
        if (b.urlFocused) {
            val url = t?.url.orEmpty().let { if (it == "about:blank") "" else it }
            field = TextFieldValue(url, TextRange(0, url.length))
            b.suggestQuery = ""
            focusQuietly(focus)
            keyboard?.show()
        } else {
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }

    LaunchedEffect(b.suggestFill) {
        val f = b.suggestFill ?: return@LaunchedEffect
        field = TextFieldValue(f, TextRange(f.length))
        b.suggestQuery = f
        b.suggestFill = null
    }

    val container = t?.let { b.containers.byId(it.container) }
    Column(modifier.fillMaxWidth().height(56.dp).background(if (inc) p.toolbarIncognito else p.toolbar)
        // A tab of a container carries its color along the bottom edge of the toolbar.
        .drawWithContent {
            drawContent()
            if (container != null) drawRect(Color(container.color), Offset(0f, size.height - 3.dp.toPx()), Size(size.width, 3.dp.toPx()))
        }
        .then(if (container != null) Modifier.semantics { contentDescription = T.containerIn(name = container.name) } else Modifier)) {
        Row(Modifier.fillMaxWidth().weight(1f).padding(start = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (b.prefs.bool("homeButton", false) && !b.urlFocused) IconBtn(R.drawable.ic_home, T.toolbarHome) { b.goHome() }
            Row(
                Modifier.weight(1f).height(40.dp).background(if (inc) p.pillIncognito else p.pill, RoundedCornerShape(20.dp))
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!b.urlFocused) {
                    Box(Modifier.size(40.dp).semantics { contentDescription = T.menuPageInfo }.clickable { b.pageInfo() }, contentAlignment = Alignment.Center) {
                        Ico(if (inc) R.drawable.ic_incognito else R.drawable.ic_tune, size = 20)
                    }
                }
                Box(Modifier.weight(1f).padding(start = if (b.urlFocused) 12.dp else 4.dp, end = 4.dp)) {
                    BasicTextField(
                        value = field,
                        onValueChange = {
                            field = it
                            b.suggestQuery = it.text
                        },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(color = p.text, fontSize = 16.sp),
                        cursorBrush = SolidColor(p.accent),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { b.navigate(field.text) }),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged {
                            if (it.isFocused) {
                                hadFocus = true
                                if (!b.urlFocused) b.urlFocused = true
                            } else if (hadFocus) {
                                hadFocus = false
                                b.urlFocused = false
                            }
                        },
                        decorationBox = { inner ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (b.urlFocused) {
                                    if (field.text.isEmpty()) Text(T.toolbarHint, color = p.textSecondary, fontSize = 16.sp)
                                    inner()
                                } else {
                                    UrlText(t?.url.orEmpty(), insecure = t != null && t.httpsOnlyFailed == t.url)
                                }
                            }
                        },
                    )
                }
                if (b.urlFocused && field.text.isNotEmpty()) {
                    Box(Modifier.size(36.dp).clickable {
                        field = TextFieldValue("")
                        b.suggestQuery = ""
                    }, contentAlignment = Alignment.Center) { Ico(R.drawable.ic_close, size = 20) }
                }
            }
            if (!b.urlFocused) {
                IconBtn(R.drawable.ic_add, T.tabNew) { b.newTabAndFocus(inc) }
                val n = b.incognitoCount(inc)
                Box(Modifier.size(48.dp).clickable(onClickLabel = T.toolbarTabs(count = n)) { b.showSwitcher() }
                    .semantics { contentDescription = T.toolbarTabs(count = n) }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(22.dp).border(2.dp, p.text, RoundedCornerShape(5.dp)), contentAlignment = Alignment.Center) {
                        Text(if (n >= 100) ":D" else n.toString(), color = p.text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Box(Modifier.width(40.dp).height(48.dp).clickable(onClickLabel = T.toolbarMenu) { b.menuOpen = true }.semantics { contentDescription = T.toolbarMenu }, contentAlignment = Alignment.Center) {
                    Ico(R.drawable.ic_more_vert)
                }
            }
        }
        if (t != null && t.loading) {
            LinearProgressIndicator(
                progress = { maxOf(5, t.progress) / 100f },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = p.accent,
                trackColor = if (inc) p.toolbarIncognito else p.toolbar,
                drawStopIndicator = {},
            )
        } else {
            Box(Modifier.height(2.dp))
        }
    }
}

@Composable
private fun UrlText(url: String, insecure: Boolean) {
    val p = LocalPalette.current
    if (Urls.isBlank(url)) {
        Text(T.toolbarHint, color = p.textSecondary, fontSize = 16.sp, maxLines = 1)
        return
    }
    val d = remember(url) { Urls.display(url) }
    val downgraded = insecure && d.scheme == "https://"
    val s = buildAnnotatedString {
        // The HTTPS upgrade failed, so the page is not https: show the scheme the site really has, in red.
        when {
            downgraded -> {
                withStyle(SpanStyle(color = p.insecure)) { append("http") }
                withStyle(SpanStyle(color = p.textSecondary)) { append("://") }
            }
            d.scheme == "https://" -> {
                withStyle(SpanStyle(color = p.secure)) { append("https") }
                withStyle(SpanStyle(color = p.textSecondary)) { append("://") }
            }
            else -> withStyle(SpanStyle(color = p.textSecondary)) { append(d.scheme) }
        }
        withStyle(SpanStyle(color = p.text)) { append(d.text.substring(0, d.hostEnd)) }
        withStyle(SpanStyle(color = if (d.hostEnd > 0) p.textSecondary else p.text)) { append(d.text.substring(d.hostEnd)) }
    }
    // Like Chrome's scroll to TLD: when the address does not fit, it is moved left until the end of the host shows,
    // so a.b.c.example.com is read as example.com and not cut off after its subdomains.
    val style = TextStyle(fontSize = 16.sp)
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.clipToBounds()) {
        val width = constraints.maxWidth
        val shift = remember(s, width) {
            val layout = measurer.measure(s, style, softWrap = false, maxLines = 1)
            (layout.getHorizontalPosition((if (downgraded) "http://".length else d.scheme.length) + d.hostEnd, usePrimaryDirection = true) - width).coerceAtLeast(0f)
        }
        Text(s, style = style, maxLines = 1, softWrap = false,
            modifier = Modifier.wrapContentWidth(Alignment.Start, unbounded = true).offset { IntOffset(-shift.roundToInt(), 0) })
    }
}

@Composable
internal fun FindBar(b: Browser) {
    val p = LocalPalette.current
    val focus = remember { FocusRequester() }
    var text by remember { mutableStateOf("") }
    Row(
        Modifier.fillMaxWidth().height(56.dp).background(if (b.current?.incognito == true) p.toolbarIncognito else p.toolbar)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = text,
            onValueChange = {
                text = it
                b.find(it)
            },
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(color = p.text, fontSize = 16.sp),
            cursorBrush = SolidColor(p.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { b.find(null) }),
            modifier = Modifier.weight(1f).focusRequester(focus),
            decorationBox = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (text.isEmpty()) Text(T.findHint, color = p.textSecondary, fontSize = 16.sp)
                    inner()
                }
            },
        )
        Text(b.findResult, color = p.textSecondary, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 8.dp))
        IconBtn(R.drawable.ic_keyboard_arrow_up, T.findPrevious) { b.find(null, backwards = true) }
        IconBtn(R.drawable.ic_keyboard_arrow_down, T.findNext) { b.find(null) }
        IconBtn(R.drawable.ic_close, T.actionClose) { b.hideFind() }
    }
    LaunchedEffect(Unit) { focusQuietly(focus) }
}
