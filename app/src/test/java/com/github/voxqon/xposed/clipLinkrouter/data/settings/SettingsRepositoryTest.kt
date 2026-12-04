package com.github.voxqon.xposed.clipLinkrouter.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.github.voxqon.xposed.clipLinkrouter.price.PriceConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRepositoryTest {
    private class MemoryStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    @Test fun `关闭后台监听后读取保存的状态`() = runTest {
        val repo = SettingsRepository(MemoryStore())
        assertTrue(repo.settings.first().backgroundListening)
        repo.setBackgroundListening(false)
        assertFalse(repo.settings.first().backgroundListening)
        repo.setBackgroundListening(true)
        assertTrue(repo.settings.first().backgroundListening)
    }

    @Test fun `重新创建仓库后保留旧版本关闭监听的设置`() = runTest {
        val store = MemoryStore(preferencesOf(booleanPreferencesKey("background_listening") to false))
        assertFalse(SettingsRepository(store).settings.first().backgroundListening)
        assertFalse(SettingsRepository(store).settings.first().backgroundListening)
    }

    @Test fun `比价设置默认关闭且保存的字段可由新仓库读取`() = runTest {
        val store = MemoryStore()
        val repo = SettingsRepository(store)
        val initial = repo.settings.first()
        assertFalse(initial.priceEnabled)
        val config = PriceConfig("mock-token", "BasicAuth mock-auth", "sid=mock-cookie", "http://proxy.example:8080")
        repo.setPriceConfig(config, initial.priceConfig)
        repo.setPriceEnabled(true)
        val saved = SettingsRepository(store).settings.first()
        assertEquals(config, saved.priceConfig)
        assertTrue(saved.priceEnabled)
        repo.setPriceEnabled(false)
        assertEquals(config, repo.settings.first().priceConfig)
    }

    @Test fun `自动授权更新不能覆盖用户刚保存的会话`() = runTest {
        val repo = SettingsRepository(MemoryStore())
        val config = PriceConfig(cookie = "sid=mock-original", proxy = "http://proxy.example:8080")
        repo.setPriceConfig(config, PriceConfig())
        repo.setPriceEnabled(true)
        val before = repo.settings.first()
        val updated = config.copy(authorization = "BasicAuth mock-renewed", cookie = "sid=mock-rotated")
        repo.refreshPriceCredentials(before, updated)
        assertEquals(updated, repo.settings.first().priceConfig)
        repo.setPriceConfig(config.copy(cookie = "sid=mock-manual"), updated)
        repo.refreshPriceCredentials(before, updated.copy(cookie = "sid=mock-stale"))
        assertEquals(config.copy(cookie = "sid=mock-manual"), repo.settings.first().priceConfig)
    }
}
