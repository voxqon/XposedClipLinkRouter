package com.github.voxqon.xposed.clipLinkrouter.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.github.voxqon.xposed.clipLinkrouter.ClipLinkApp
import com.github.voxqon.xposed.clipLinkrouter.core.engine.OpenOutcome
import com.github.voxqon.xposed.clipLinkrouter.core.engine.OpenStrategy
import com.github.voxqon.xposed.clipLinkrouter.core.engine.RuleEngine
import com.github.voxqon.xposed.clipLinkrouter.core.extract.KoulingResult
import com.github.voxqon.xposed.clipLinkrouter.core.model.Platform
import com.github.voxqon.xposed.clipLinkrouter.notification.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 点击匹配通知后按当前规则打开目标，不保存打开记录。 */
class OpenLinkActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NotificationHelper.finishMatch(application as ClipLinkApp, intent)
        scope.launch {
            try {
                openMatchedLink(intent)
            } finally {
                if (!isFinishing && !isDestroyed) finish()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** Use the original payload and re-read the current routing rules. */
internal suspend fun Context.openMatchedLink(intent: Intent): OpenOutcome {
    val payload = intent.getStringExtra(NotificationHelper.EXTRA_PAYLOAD)
    val kind = intent.getStringExtra(NotificationHelper.EXTRA_KIND) ?: NotificationHelper.KIND_URL
    if (payload.isNullOrBlank() || kind !in setOf(NotificationHelper.KIND_URL, NotificationHelper.KIND_KOULING)) {
        return OpenOutcome.Failed("商品链接或口令不可用")
    }
    val app = applicationContext as ClipLinkApp
    app.rulesReady.await()
    val rules = app.rules.ruleSpecs.first()
    val settings = app.settings.settings.first()
    if (!settings.enabled || (kind == NotificationHelper.KIND_KOULING && !settings.koulingEnabled)) {
        return OpenOutcome.Failed("路由或口令识别已关闭")
    }
    val strategy = OpenStrategy(AndroidIntentLauncher(this), defaultFallback = settings.alwaysFallbackToBrowser)
    if (kind == NotificationHelper.KIND_KOULING) {
        val platform = intent.getStringExtra(NotificationHelper.EXTRA_PLATFORM_HINT)?.let {
            runCatching { Platform.valueOf(it) }.getOrNull()
        } ?: Platform.GENERIC
        val probe = KoulingResult(payload, ' ', platform, 0, 0)
        val rule = withContext(Dispatchers.Default) { RuleEngine.matchKouling(probe, rules) }
            ?: return OpenOutcome.Failed("没有启用的口令规则")
        return strategy.openKouling(payload, rule)
    }
    val rule = withContext(Dispatchers.Default) { RuleEngine.match(payload, rules) }
    return if (rule.enabled) strategy.open(payload, rule) else OpenOutcome.Failed("商品的路由规则已关闭")
}
