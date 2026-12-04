package com.github.voxqon.xposed.clipLinkrouter.price

import com.github.voxqon.xposed.clipLinkrouter.data.settings.AppSettings
import com.github.voxqon.xposed.clipLinkrouter.notification.MatchNotice
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

internal class PriceLookups(
    private val scope: CoroutineScope,
    private val cache: PriceCache,
    private val updateMatch: (MatchNotice, PriceDetails?) -> Unit,
    private val refreshCredentials: suspend (AppSettings, PriceConfig) -> Unit,
    private val lookupPrice: suspend (PriceProduct, PriceConfig, () -> Boolean) -> PriceLookup = PriceClient()::lookup,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val pending = mutableMapOf<String, Query>()
    private val _lastStatus = MutableStateFlow<PriceStatus?>(null)
    val lastStatus: StateFlow<PriceStatus?> = _lastStatus.asStateFlow()
    private var latestId: String? = null

    private class Query(val notice: MatchNotice, val allowed: () -> Boolean) {
        val state = MutableStateFlow(PriceResult(PriceStatus.LOADING))
        var opened = false
        var viewers = 0
        lateinit var job: Job
    }

    fun cleanCache() { scope.launch(Dispatchers.IO) { cache.clean() } }

    fun start(notice: MatchNotice, product: PriceProduct, settings: AppSettings, allowed: () -> Boolean) {
        latestId = notice.id
        _lastStatus.value = PriceStatus.LOADING
        val query = Query(notice, allowed)
        query.job = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            try {
                if (!allowed()) {
                    stop(query, restore = true)
                    return@launch
                }
                val lookup = withContext(ioDispatcher) { lookupPrice(product, settings.priceConfig, allowed) }
                if (!allowed()) return@launch
                lookup.result.details?.takeIf { it.hasHistory() }?.let { cache.put(notice.id, it) }
                if (!allowed()) return@launch
                publish(query, lookup.result)
                updateNotice(query, lookup.result.details)
                lookup.updatedConfig?.let {
                    try { refreshCredentials(settings, it) } catch (_: IOException) { /* Retain the prior session. */ }
                }
            } finally {
                if (pending.remove(notice.id, query) && query.state.value.status == PriceStatus.LOADING) {
                    publish(query, PriceResult(PriceStatus.STOPPED))
                    updateNotice(query, null)
                }
            }
        }
        pending[notice.id] = query
        query.job.start()
    }

    fun retire(tag: String, id: String? = null) {
        pending.values.filter { it.notice.tag == tag && (id == null || it.notice.id == id) }.forEach { query ->
            if (query.viewers == 0 && query.state.value.status == PriceStatus.LOADING) {
                stop(query, restore = false)
            }
        }
    }

    fun checkAllowed() {
        pending.values.filterNot { it.allowed() }.toList().forEach { stop(it, restore = true) }
    }

    private fun stop(query: Query, restore: Boolean) {
        pending.remove(query.notice.id)
        publish(query, PriceResult(PriceStatus.STOPPED))
        query.job.cancel()
        if (restore) updateNotice(query, null)
    }

    private fun updateNotice(query: Query, details: PriceDetails?) {
        if (!query.opened) updateMatch(query.notice, details)
    }

    private fun publish(query: Query, result: PriceResult) {
        query.state.value = result
        if (latestId == query.notice.id) _lastStatus.value = result.status
    }

    suspend fun awaitHistory(id: String): PriceDetails? {
        val query = pending[id] ?: return cache.get(id)?.takeIf { it.hasHistory() }
        query.opened = true
        query.viewers++
        return try {
            if (!query.allowed()) return null
            val result = withTimeoutOrNull(HISTORY_OPEN_WAIT_MILLIS) {
                query.state.first { it.status != PriceStatus.LOADING }
            }
            result?.details?.takeIf { query.allowed() && it.hasHistory() }
        } finally {
            query.viewers--
            retire(query.notice.tag, id)
        }
    }
}

internal const val HISTORY_OPEN_WAIT_MILLIS = 5_000L
