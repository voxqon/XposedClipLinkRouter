package com.github.voxqon.xposed.clipLinkrouter.price

import com.github.voxqon.xposed.clipLinkrouter.data.settings.AppSettings
import com.github.voxqon.xposed.clipLinkrouter.notification.MatchNotice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.math.BigDecimal
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class PriceLookupsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `a replaced match cannot update its successor and each surviving notification opens its own history`() = runTest {
        val main = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val cache = PriceCache(folder.newFolder(), main)
            val old = notice("same-tag")
            val newer = notice("same-tag")
            val other = notice("other-tag")
            val started = CompletableDeferred<Unit>()
            val oldResult = CompletableDeferred<PriceLookup>()
            val otherResult = CompletableDeferred<PriceLookup>()
            val otherPosted = CompletableDeferred<BigDecimal?>()
            val newerPosted = CompletableDeferred<BigDecimal?>()
            val controller = PriceLookups(backgroundScope, cache,
                updateMatch = { notice, details ->
                    when (notice.id) {
                        old.id -> error("Replaced notification updated")
                        newer.id -> newerPosted.complete(details?.current)
                        other.id -> otherPosted.complete(details?.current)
                    }
                },
                refreshCredentials = { _, _ -> },
                lookupPrice = { product, _, _ -> when (product.key) {
                    "old" -> { started.complete(Unit); oldResult.await() }
                    "other" -> otherResult.await()
                    else -> result("20")
                } },
                ioDispatcher = main,
            )
            controller.start(old, PriceProduct("old", null), settings) { true }
            started.await()
            controller.start(other, PriceProduct("other", null), settings) { true }
            controller.retire(newer.tag)
            controller.start(newer, PriceProduct("newer", null), settings) { true }
            assertEquals(BigDecimal("20"), newerPosted.await())
            oldResult.complete(result("10"))
            otherResult.complete(result("30"))
            assertEquals(BigDecimal("30"), otherPosted.await())
            assertNull(controller.awaitHistory(old.id))
            val recovered = PriceLookups(backgroundScope, cache, { _, _ -> }, { _, _ -> })
            assertEquals(BigDecimal("20"), recovered.awaitHistory(newer.id)?.current)
            assertEquals(BigDecimal("30"), recovered.awaitHistory(other.id)?.current)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun `tapping during lookup can open the original history even after a newer copy posts`() = runTest {
        val main = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val original = notice("same-tag")
            val next = notice("same-tag")
            val originalResponse = CompletableDeferred<PriceLookup>()
            val nextPosted = CompletableDeferred<Unit>()
            val controller = PriceLookups(backgroundScope, PriceCache(folder.newFolder(), main),
                updateMatch = { notice, _ ->
                    check(notice.id == next.id) { "The opened notification resurfaced" }
                    nextPosted.complete(Unit)
                },
                refreshCredentials = { _, _ -> },
                lookupPrice = { product, _, _ -> if (product.key == "original") originalResponse.await() else result("30") },
                ioDispatcher = main,
            )
            controller.start(original, PriceProduct("original", null), settings) { true }
            val clicked = backgroundScope.async(main) { controller.awaitHistory(original.id) }
            controller.retire(original.tag)
            controller.start(next, PriceProduct("next", null), settings) { true }
            nextPosted.await()
            assertFalse(clicked.isCompleted)
            originalResponse.complete(result("10"))
            assertEquals(BigDecimal("10"), clicked.await()?.current)
            assertEquals(BigDecimal("30"), controller.awaitHistory(next.id)?.current)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun `a tap falls back for no trend authentication failure or a lookup that takes too long`() = runTest {
        val main = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(main)
        try {
            val noTrend = notice("no-trend")
            val expired = notice("expired")
            val slow = notice("slow")
            val slowStarted = CompletableDeferred<Unit>()
            val controller = PriceLookups(backgroundScope, PriceCache(folder.newFolder(), main),
                updateMatch = { _, _ -> },
                refreshCredentials = { _, _ -> },
                lookupPrice = { product, _, _ -> when (product.key) {
                    "no-trend" -> result("10", withHistory = false)
                    "expired" -> PriceLookup(PriceResult(PriceStatus.AUTH_EXPIRED))
                    else -> {
                        slowStarted.complete(Unit)
                        CompletableDeferred<PriceLookup>().await()
                    }
                } },
                ioDispatcher = main,
            )
            controller.start(noTrend, PriceProduct("no-trend", null), settings) { true }
            assertNull(controller.awaitHistory(noTrend.id))
            controller.start(expired, PriceProduct("expired", null), settings) { true }
            assertNull(controller.awaitHistory(expired.id))
            controller.start(slow, PriceProduct("slow", null), settings) { true }
            slowStarted.await()
            val clicked = backgroundScope.async(main) { controller.awaitHistory(slow.id) }
            advanceTimeBy(HISTORY_OPEN_WAIT_MILLIS - 1)
            assertFalse(clicked.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertNull(clicked.await())
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun notice(tag: String) = MatchNotice(tag, UUID.randomUUID().toString(), 0) { _, _, _, _ ->
        error("Android notification rendering is tested on device")
    }

    private val settings = AppSettings(priceEnabled = true, priceConfig = PriceConfig(cookie = "sid=mock-session"))

    private fun result(value: String, withHistory: Boolean = true): PriceLookup {
        val price = BigDecimal(value)
        val history = if (withHistory) listOf(PricePoint(1_710_000_000_000L, price, null)) else emptyList()
        return PriceLookup(PriceResult(PriceStatus.SUCCESS,
            PriceDetails(null, price, null, null, null, history, emptyList())))
    }
}
