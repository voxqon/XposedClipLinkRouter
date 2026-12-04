package com.github.voxqon.xposed.clipLinkrouter.ui.price

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.github.voxqon.xposed.clipLinkrouter.ClipLinkApp
import com.github.voxqon.xposed.clipLinkrouter.core.engine.OpenOutcome
import com.github.voxqon.xposed.clipLinkrouter.notification.NotificationHelper
import com.github.voxqon.xposed.clipLinkrouter.price.PriceDetails
import com.github.voxqon.xposed.clipLinkrouter.price.PriceStatus
import com.github.voxqon.xposed.clipLinkrouter.price.loadPriceImage
import com.github.voxqon.xposed.clipLinkrouter.price.money
import com.github.voxqon.xposed.clipLinkrouter.price.priceDate
import com.github.voxqon.xposed.clipLinkrouter.service.openMatchedLink
import com.github.voxqon.xposed.clipLinkrouter.ui.theme.ClipLinkTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class PriceDetailsActivity : ComponentActivity() {
    private val entry by viewModels<HistoryOpenViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(NotificationHelper.EXTRA_NOTICE_ID) ?: run { finish(); return }
        val app = application as ClipLinkApp
        val isKouling = intent.getStringExtra(NotificationHelper.EXTRA_KIND) == NotificationHelper.KIND_KOULING
        entry.load(app, id, isKouling)
        NotificationHelper.cancelMatch(app, intent)
        lifecycleScope.launch {
            entry.state.first { it == HistoryEntry.OpenProduct }
            lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
            try { openMatchedLink(intent) } finally { finish() }
        }

        val canOpenProduct = !intent.getStringExtra(NotificationHelper.EXTRA_PAYLOAD).isNullOrBlank()
        var opening: Job? = null
        enableEdgeToEdge()
        setContent {
            ClipLinkTheme {
                val state by entry.state.collectAsStateWithLifecycle()
                val details = (state as? HistoryEntry.Details)?.value
                val snackbar = remember { SnackbarHostState() }
                val openProduct: (() -> Unit)? = if (canOpenProduct) {
                    {
                        when (state) {
                            HistoryEntry.Loading -> entry.skip()
                            HistoryEntry.OpenProduct -> Unit
                            is HistoryEntry.Details -> if (opening?.isActive != true) {
                                opening = lifecycleScope.launch {
                                    if (openMatchedLink(intent) is OpenOutcome.Failed) {
                                        snackbar.showSnackbar("无法按当前规则打开商品")
                                    }
                                }
                            }
                        }
                    }
                } else null
                PriceScreen(details, snackbar, ::finish, openProduct, loadImage = { url ->
                    val settings = app.settings.settings.first()
                    if (settings.priceEnabled && settings.priceConfig.usable()) {
                        loadPriceImage(url, settings.priceConfig.proxy)?.asImageBitmap()
                    } else null
                })
            }
        }
    }
}

internal sealed interface HistoryEntry {
    data object Loading : HistoryEntry
    data object OpenProduct : HistoryEntry
    data class Details(val value: PriceDetails) : HistoryEntry
}

internal class HistoryOpenViewModel : ViewModel() {
    private val _state = MutableStateFlow<HistoryEntry>(HistoryEntry.Loading)
    val state = _state.asStateFlow()
    private var lookup: Job? = null

    fun load(app: ClipLinkApp, id: String, isKouling: Boolean) {
        if (lookup != null) return
        lookup = viewModelScope.launch {
            val details = app.priceLookups.awaitHistory(id)?.takeIf {
                val settings = app.settings.settings.first()
                settings.enabled && settings.priceEnabled && settings.priceConfig.usable() &&
                    (!isKouling || settings.koulingEnabled)
            }
            _state.value = if (details == null) HistoryEntry.OpenProduct else HistoryEntry.Details(details)
        }
    }

    fun skip() {
        if (_state.value != HistoryEntry.Loading) return
        lookup?.cancel()
        _state.value = HistoryEntry.OpenProduct
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PriceScreen(
    details: PriceDetails?,
    snackbar: SnackbarHostState,
    close: () -> Unit,
    openProduct: (() -> Unit)?,
    loadImage: suspend (String) -> ImageBitmap?,
) {
    val imageUrl = details?.imageUrl
    var imageState by remember(imageUrl) { mutableStateOf(ImageState(loading = imageUrl != null)) }
    LaunchedEffect(imageUrl) {
        if (imageUrl != null) {
            imageState = ImageState(bitmap = loadImage(imageUrl))
        }
    }
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        TopAppBar(
            title = { Text("历史价格", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            actions = {
                openProduct?.let { TextButton(onClick = it) { Text("打开商品", maxLines = 1) } }
                TextButton(onClick = close) { Text("关闭", maxLines = 1) }
            },
        )
    }) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(insets),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (details == null) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator()
                        Text(PriceStatus.LOADING.description, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                return@LazyColumn
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    details.name?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
                    Text("当前价格　${money(details.current)}", style = MaterialTheme.typography.titleMedium)
                    Text("已收录最低价　${money(details.lowest)}" + (details.lowestDate?.let { "（$it）" } ?: ""))
                    details.average?.let { Text("近 60 天均价　${money(it)}") }
                    if (imageUrl != null) ProductImage(imageState)
                    Text("价格及优惠条件以商品页面为准。日期按北京时间显示。", style = MaterialTheme.typography.bodySmall)
                }
            }
            item {
                HorizontalDivider(Modifier.padding(bottom = 12.dp))
                Text("历史价格走势", style = MaterialTheme.typography.titleMedium)
            }
            item(key = "price-chart") {
                when {
                    details.history.isEmpty() -> Text("暂未收录历史价格走势")
                    details.history.first().time == details.history.last().time -> Text("有效记录仅覆盖一个时间点，暂不能绘制曲线")
                    else -> PriceChart(details.history)
                }
            }
            if (details.offers.isNotEmpty()) {
                item { Text("优惠条件", style = MaterialTheme.typography.titleMedium) }
                items(details.offers) { offer ->
                    Column {
                        val title = listOfNotNull(offer.label, offer.amount?.let(::money)).joinToString("　")
                        if (title.isNotEmpty()) Text(title)
                        offer.condition?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
            if (details.history.isNotEmpty()) {
                item { Text("历史价格记录 · ${details.history.size} 条", style = MaterialTheme.typography.titleMedium) }
                items(details.history.asReversed()) { point ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("${priceDate(point.time)}　${money(point.amount)}")
                        point.condition?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        HorizontalDivider(Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
    }
}

private data class ImageState(val loading: Boolean = false, val bitmap: ImageBitmap? = null)

@Composable
private fun ProductImage(state: ImageState) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val image = state.bitmap
        when {
            image != null -> Image(image, contentDescription = "商品图片", Modifier.fillMaxWidth().heightIn(max = 144.dp),
                contentScale = ContentScale.Fit)
            state.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> Text("商品图片暂不可用", style = MaterialTheme.typography.bodySmall)
        }
    }
}
