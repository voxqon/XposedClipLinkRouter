package com.github.voxqon.xposed.clipLinkrouter.notification

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.github.voxqon.xposed.clipLinkrouter.R
import com.github.voxqon.xposed.clipLinkrouter.ClipLinkApp
import com.github.voxqon.xposed.clipLinkrouter.core.extract.Hasher
import com.github.voxqon.xposed.clipLinkrouter.price.PRICE_NOTIFICATION_TTL
import com.github.voxqon.xposed.clipLinkrouter.price.PriceDetails
import com.github.voxqon.xposed.clipLinkrouter.price.hasHistory
import com.github.voxqon.xposed.clipLinkrouter.service.OpenLinkActivity
import com.github.voxqon.xposed.clipLinkrouter.ui.price.PriceDetailsActivity
import java.util.UUID

internal class MatchNotice(
    val tag: String,
    val id: String,
    val startedAt: Long,
    val build: (details: PriceDetails?, openHistory: Boolean, update: Boolean, timeout: Long) -> Notification,
)

internal fun sameMatchOccurrence(active: String?, expected: String) = active == expected

object NotificationHelper {
    const val CHANNEL_MATCH = "cliplink_match"
    private const val ID_MATCH = 2000
    const val ACTION_OPEN_LINK = "com.github.voxqon.xposed.clipLinkrouter.action.OPEN_LINK"
    const val EXTRA_PAYLOAD = "extra_payload"
    const val EXTRA_KIND = "extra_kind"
    const val EXTRA_PLATFORM_HINT = "extra_platform_hint"
    internal const val EXTRA_NOTICE_ID = "extra_notice_id"
    internal const val EXTRA_NOTICE_TAG = "extra_notice_tag"
    const val KIND_URL = "url"
    const val KIND_KOULING = "kouling"

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        // 覆盖安装后清理旧版的监听通知和通道。
        if (manager.getNotificationChannel("cliplink_foreground") != null) {
            manager.cancel(1001)
            manager.deleteNotificationChannel("cliplink_foreground")
        }
        manager.createNotificationChannel(NotificationChannel(CHANNEL_MATCH, "链接匹配",
            NotificationManager.IMPORTANCE_HIGH).apply {
            description = "识别链接或口令后，点击打开"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
    }

    fun canPostNotifications(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED && NotificationManagerCompat.from(context).areNotificationsEnabled()

    internal fun showMatchNotification(
        context: ClipLinkApp, payload: String, kind: String, platformLabel: String,
        platformHint: String,
        targetPackage: String? = null,
        lookupPending: Boolean = false,
    ): MatchNotice? {
        if (!canPostNotifications(context)) return null
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_MATCH)?.importance == NotificationManager.IMPORTANCE_NONE) return null
        val key = Hasher.sha256Hex("$kind:$platformHint:$payload")
        val id = UUID.randomUUID().toString()
        val intent = Intent(context, OpenLinkActivity::class.java).apply {
            action = ACTION_OPEN_LINK
            data = "cliplink://open/$id".toUri()
            putExtra(EXTRA_NOTICE_TAG, key)
            putExtra(EXTRA_NOTICE_ID, id)
            putExtra(EXTRA_PAYLOAD, payload)
            putExtra(EXTRA_KIND, kind)
            putExtra(EXTRA_PLATFORM_HINT, platformHint)
        }
        val pending = PendingIntent.getActivity(context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val largeIcon = targetPackage?.let { loadAppIcon(context, it) }
        val historyEntry = if (lookupPending) PendingIntent.getActivity(context, 0,
            Intent(context, PriceDetailsActivity::class.java).apply {
                data = "cliplink://price/$id".toUri()
                putExtras(intent)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }, PendingIntent.FLAG_IMMUTABLE) else null
        val dismiss = if (lookupPending) PendingIntent.getBroadcast(context, 0,
            Intent(context, MatchDismissReceiver::class.java).apply {
                data = "cliplink://dismiss/$id".toUri()
                putExtra(EXTRA_NOTICE_TAG, key)
                putExtra(EXTRA_NOTICE_ID, id)
            }, PendingIntent.FLAG_IMMUTABLE) else null
        val postedAt = System.currentTimeMillis()
        val notice = MatchNotice(key, id, android.os.SystemClock.elapsedRealtime()) { details, openHistory, update, timeout ->
            NotificationCompat.Builder(context, CHANNEL_MATCH)
                .setSmallIcon(R.drawable.ic_stat_link)
                .setLargeIcon(largeIcon)
                .setContentTitle("检测到 $platformLabel ${if (kind == KIND_KOULING) "口令" else "链接"}")
                .setContentText(details?.notificationText()?.replace('\n', ' ') ?: "点击打开")
                .setContentIntent(if (openHistory) historyEntry ?: pending else pending)
                .setAutoCancel(!openHistory).setDeleteIntent(dismiss)
                .addExtras(android.os.Bundle().apply { putString(EXTRA_NOTICE_ID, id) })
                .setWhen(postedAt).setOnlyAlertOnce(update)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setTimeoutAfter(timeout)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .apply {
                    if (details != null) setStyle(NotificationCompat.BigTextStyle().bigText(details.notificationText()))
                }.build()
        }
        return try {
            val old = manager.activeNotifications.filter { it.id == ID_MATCH && it.tag != key }
                .sortedBy { it.postTime }
            old.take((old.size - 4).coerceAtLeast(0)).forEach {
                manager.cancel(it.tag, it.id)
                context.priceLookups.retire(it.tag)
            }
            manager.notify(key, ID_MATCH, notice.build(null, lookupPending, false, PRICE_NOTIFICATION_TTL))
            context.priceLookups.retire(key)
            notice
        } catch (_: SecurityException) { null }
    }

    internal fun updateMatch(context: Context, notice: MatchNotice, details: PriceDetails?) {
        val remaining = PRICE_NOTIFICATION_TTL - (android.os.SystemClock.elapsedRealtime() - notice.startedAt)
        if (remaining <= 0 || !canPostNotifications(context)) return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (isActive(manager, notice.tag, notice.id)) {
                manager.notify(notice.tag, ID_MATCH, notice.build(details, details.hasHistory(), true, remaining))
            }
        } catch (_: SecurityException) { /* Permission may have been revoked while querying. */ }
    }

    internal fun finishMatch(context: ClipLinkApp, intent: Intent?) {
        val tag = intent?.getStringExtra(EXTRA_NOTICE_TAG) ?: return
        val id = intent.getStringExtra(EXTRA_NOTICE_ID) ?: return
        context.priceLookups.retire(tag, id)
        cancelMatch(context, intent)
    }

    internal fun cancelMatch(context: Context, intent: Intent) {
        val tag = intent.getStringExtra(EXTRA_NOTICE_TAG) ?: return
        val id = intent.getStringExtra(EXTRA_NOTICE_ID) ?: return
        val manager = context.getSystemService(NotificationManager::class.java)
        try {
            if (isActive(manager, tag, id)) manager.cancel(tag, ID_MATCH)
        } catch (_: SecurityException) { /* The notification is already unavailable. */ }
    }

    private fun isActive(manager: NotificationManager, tag: String, id: String): Boolean {
        val active = manager.activeNotifications.firstOrNull { it.id == ID_MATCH && it.tag == tag }
        return sameMatchOccurrence(active?.notification?.extras?.getString(EXTRA_NOTICE_ID), id)
    }

    /** 解析目标应用图标；应用未安装或解析失败时返回 null，通知照常弹出。 */
    private fun loadAppIcon(context: Context, packageName: String): Bitmap? = runCatching {
        val drawable = context.packageManager.getApplicationIcon(packageName)
        val size = context.resources.getDimensionPixelSize(android.R.dimen.notification_large_icon_width)
            .coerceAtLeast(96)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        bitmap
    }.getOrNull()
}

class MatchDismissReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) =
        NotificationHelper.finishMatch(context.applicationContext as ClipLinkApp, intent)
}
