package com.Johnny.wcx.features.items.moments

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.items.contacts.HideContacts
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.ui.content.*
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.showToast
import dev.ujhhgtg.reflekt.reflekt
import org.json.JSONObject
import java.time.LocalTime
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@Feature(name = "通知提醒", categories = ["朋友圈"], description = "关注好友发布、点赞及评论的独立通知")
object MomentsNotification : ClickableFeature(), WeMomentsApi.PostStoredListener, WeMomentsApi.InteractionListener {
    private const val TAG = "MomentsNotification"
    private const val MAX_EVENT_AGE = 86400L
    private const val CHANNEL_PREFIX = "wcx_moments_follow_"
    private enum class Kind(val label: String) {
        POST("好友发布新动态"), MY_LIKE("点赞我的动态"), MY_COMMENT("评论我的动态"),
        RELATED_LIKE("点赞我互动过的动态"), RELATED_COMMENT("评论我互动过的动态"), REPLY("直接回复我的评论")
    }
    private val gen = AtomicLong()
    private val queued = ConcurrentHashMap.newKeySet<String>()
    private val worker = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(128),
        { r -> Thread(r, "MomentsNotificationWorker") }).apply { allowCoreThreadTimeOut(true) }
    private var targets by WePrefs.prefOption("moments_notification_targets", emptySet())
    private var kinds by WePrefs.prefOption("moments_notification_kinds", Kind.entries.map { it.name }.toSet())
    private var sound by WePrefs.prefOption("moments_notification_sound", true)
    private var vibration by WePrefs.prefOption("moments_notification_vibrate", false)
    private var from by WePrefs.prefOption("moments_notification_start", "")
    private var until by WePrefs.prefOption("moments_notification_end", "")
    private var showText by WePrefs.prefOption("moments_notification_text", false)
    private fun now() = System.currentTimeMillis() / 1000L
    private fun startKey(account: String) = "moments_notification_start_$account"
    private fun pendingKey(account: String) = "moments_notification_reset_$account"
    private fun followKey(account: String) = "moments_notification_follow_$account"
    private fun dedupKey(account: String) = "moments_notification_seen_$account"

    @Synchronized
    private fun boundary(account: String): Long {
        if (account.isBlank()) return 0L
        val k = startKey(account)
        val saved = WePrefs.getLongOrDef(k, 0L)
        if (saved > 0 && !WePrefs.getBoolOrFalse(pendingKey(account))) return saved
        val current = now()
        WePrefs.putLong(k, current)
        if (WePrefs.getLongOrDef(k, 0L) != current) return 0
        WePrefs.remove(pendingKey(account))
        return current
    }

    @Synchronized
    private fun followBoundary(account: String, owner: String): Long = runCatching {
        val key = followKey(account)
        val map = JSONObject(WePrefs.getStringOrDef(key, "{}"))
        val saved = map.optLong(owner, 0)
        if (saved > 0) return saved
        val current = now()
        map.put(owner, current)
        val raw = map.toString()
        WePrefs.putString(key, raw)
        if (WePrefs.getString(key) == raw) current else 0L
    }.getOrDefault(0L)

    @Synchronized
    private fun updateFollow(account: String, selected: Set<String>) {
        if (account.isBlank()) return
        runCatching {
            val key = followKey(account)
            val old = JSONObject(WePrefs.getStringOrDef(key, "{}"))
            val map = JSONObject()
            selected.forEach { map.put(it, old.optLong(it, 0).takeIf { n -> n > 0 } ?: now()) }
            WePrefs.putString(key, map.toString())
        }
    }

    override fun onEnable() {
        val account = WeApi.selfWxId
        boundary(account)
        updateFollow(account, targets)
        WeMomentsApi.addPostStoredListener(this)
        WeMomentsApi.addInteractionListener(this)
    }
    override fun onDisable() {
        gen.incrementAndGet()
        WeMomentsApi.removePostStoredListener(this)
        WeMomentsApi.removeInteractionListener(this)
        val account = WeApi.selfWxId
        if (account.isNotBlank()) WePrefs.putBool(pendingKey(account), true)
    }
    internal fun wantsRefresh() = isActive && isEnabled && targets.isNotEmpty() && kinds.isNotEmpty()

    private fun enqueue(id: String, block: (String, Long) -> Unit) {
        val account = WeApi.selfWxId
        val token = gen.get()
        val key = "$account:$token:$id"
        if (!isActive || !isEnabled || account.isBlank() || !queued.add(key)) return
        try {
            worker.execute {
                try { if (active(account, token)) block(account, token) }
                catch (e: Exception) { WeLogger.w(TAG, "通知提醒处理失败", e) }
                finally { queued.remove(key) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { queued.remove(key) }
    }
    private fun active(account: String, token: Long) = isActive && isEnabled && account == WeApi.selfWxId && gen.get() == token

    private fun eligible(account: String, actor: String, time: Long): Boolean {
        if (actor == account || actor !in targets || HideContacts.isHiddenNow(actor) || actor.endsWith("@stranger")) return false
        if (WeDatabaseApi.getFriend(actor)?.wxId != actor) return false
        val enabledAt = boundary(account)
        val followingAt = followBoundary(account, actor)
        if (enabledAt <= 0 || followingAt <= 0 || time <= maxOf(enabledAt, followingAt) ||
            time > now() || now() - time > MAX_EVENT_AGE) return false
        val rule = MomentsInteractionRules("", "", emptySet(), from, until, 0, 0)
        val eventClock = java.time.Instant.ofEpochSecond(time).atZone(java.time.ZoneId.systemDefault()).toLocalTime()
        return rule.skip(null, false, LocalTime.now(), now()) == null &&
            rule.skip(null, false, eventClock, time) == null
    }

    private fun validInfo(account: String, id: Long): Any? {
        val info = WeMomentsApi.getSnsInfoBySnsId(id) ?: return null
        val owner = WeMomentsApi.getOwnerWxId(info).orEmpty()
        if (owner.isBlank() || HideContacts.isHiddenNow(owner) || owner.endsWith("@stranger") ||
            WeMomentsApi.isAd(info) || WeMomentsApi.isDieItem(info) || WeMomentsApi.isWaitPost(info) ||
            AntiMomentsDelete.wasIntercepted(account, id) ||
            (owner != account && !WeMomentsApi.isSourceExist(info, 2))) return null
        return info
    }

    override fun onStored(snsId: Long) {
        if (Kind.POST.name !in kinds) return
        enqueue("post:$snsId") { account, token ->
            val info = validInfo(account, snsId) ?: return@enqueue
            val owner = WeMomentsApi.getOwnerWxId(info).orEmpty()
            val proto = WeMomentsApi.getTimelineProto(info) ?: return@enqueue
            if (proto.contentDesc.orEmpty().contains(AntiMomentsDelete.INTERCEPT_MARKER)) return@enqueue
            if (!eligible(account, owner, proto.createTime.toLong())) return@enqueue
            if (active(account, token)) publish(account, owner, Kind.POST, "post:$snsId",
                proto.createTime.toLong(), proto.contentDesc.orEmpty())
        }
    }

    private fun actor(entry: Any) = entry.reflekt().firstFieldOrNull { name = "d" }?.get() as? String
    private fun time(entry: Any) = (entry.reflekt().firstFieldOrNull { name = "i" }?.get() as? Int)?.toLong() ?: 0
    private fun cid(entry: Any) = (entry.reflekt().firstFieldOrNull { name = "m" }?.get() as? Int)?.toLong() ?: 0
    private fun content(entry: Any) = entry.reflekt().firstFieldOrNull { name = "h" }?.get() as? String
    private fun retained(entry: Any) = content(entry).orEmpty().contains(AntiMomentsDelete.INTERCEPT_MARKER)

    override fun onInteraction(event: WeMomentsApi.InteractionEvent) {
        if (event.actor !in targets || event.type !in 1..2) return
        enqueue("action:${event.snsId}:${event.actor}:${event.type}:${event.time}:${event.commentId}") { account, token ->
            if (!eligible(account, event.actor, event.time)) return@enqueue
            val info = validInfo(account, event.snsId) ?: return@enqueue
            val owner = WeMomentsApi.getOwnerWxId(info).orEmpty()
            if (FakeMomentsComments.isActive || FakeMomentsLikes.isActive) return@enqueue
            val obj = WeMomentsApi.readSnsObject(info) ?: return@enqueue
            if (obj.Username != owner) return@enqueue
            val likes = obj.LikeUserList.orEmpty()
            val comments = obj.CommentUserList.orEmpty()
            val eventEntry = (if (event.type == 1) likes else comments).firstOrNull {
                actor(it) == event.actor && time(it) == event.time && !retained(it) &&
                    (event.type == 1 || event.commentId != 0L && cid(it) == event.commentId)
            } ?: return@enqueue
            // 仅在原生同步与真实入库列表一致时判定；本人既往互动发生时间必须早于通知事件。
            val ownComments = comments.filter { actor(it) == account && cid(it) != 0L && !retained(it) && time(it) in 1L until event.time }
            val ownLiked = likes.any { actor(it) == account && time(it) in 1L until event.time }
            val replied = event.type == 2 && event.refActor == account && event.refCommentId != 0L &&
                ownComments.any { cid(it) == event.refCommentId }
            val kind = when {
                replied && Kind.REPLY.name in kinds -> Kind.REPLY
                owner == account -> if (event.type == 1) Kind.MY_LIKE else Kind.MY_COMMENT
                ownLiked || ownComments.isNotEmpty() -> if (event.type == 1) Kind.RELATED_LIKE else Kind.RELATED_COMMENT
                else -> return@enqueue
            }
            if (kind.name !in kinds || !active(account, token)) return@enqueue
            val eventKey = if (event.type == 2) "comment:${event.snsId}:${event.commentId}"
                else "like:${event.snsId}:${event.actor}:${event.time}"
            publish(account, event.actor, kind, eventKey, event.time, if (event.type == 2) content(eventEntry).orEmpty() else "")
        }
    }

    private fun manager(): NotificationManager = HostInfo.application.getSystemService(NotificationManager::class.java) ?: error("系统通知服务不可用")
    private fun channelId(play: Boolean, vibrate: Boolean) = CHANNEL_PREFIX + (if (play) "sound" else "silent") + (if (vibrate) "_vibrate" else "")
    private fun ensureChannel(play: Boolean, vibrate: Boolean): String {
        val id = channelId(play, vibrate)
        val manager = manager()
        if (manager.getNotificationChannel(id) == null) {
            val name = "朋友圈提醒 · " + if (play) "响铃" else "静音"
            val channel = NotificationChannel(id, name + if (vibrate) "及振动" else "", NotificationManager.IMPORTANCE_DEFAULT)
            channel.enableVibration(vibrate)
            channel.lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            channel.setSound(if (play) RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) else null,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build())
            manager.createNotificationChannel(channel)
        }
        return id
    }

    /** 持久化去重独立于展示，过期后不补发；容量不足时保守停发。 */
    @Synchronized
    private fun claim(account: String, eventId: String, eventTime: Long): Boolean = runCatching {
        val k = dedupKey(account)
        val seen = JSONObject(WePrefs.getStringOrDef(k, "{}"))
        if (seen.has(eventId)) return false
        seen.keys().asSequence().toList().filter { seen.optLong(it) < now() - MAX_EVENT_AGE }.forEach { seen.remove(it) }
        if (seen.length() >= 4096) return false
        seen.put(eventId, eventTime)
        val raw = seen.toString()
        WePrefs.putString(k, raw)
        WePrefs.getString(k) == raw
    }.getOrDefault(false)

    private fun publish(account: String, actor: String, kind: Kind, eventId: String, eventTime: Long, text: String) {
        if (!isActive || !isEnabled || WeApi.selfWxId != account || actor !in targets || kind.name !in kinds) return
        val context = HostInfo.application
        val nm = manager()
        if (!nm.areNotificationsEnabled()) return
        val channel = ensureChannel(sound, vibration)
        if (nm.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return
        if (!claim(account, eventId, eventTime)) return
        val id = ("$account:$eventId").hashCode()
        val intent = Intent().setClassName(HostInfo.packageName,
            if (kind == Kind.POST) "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI" else "com.tencent.mm.plugin.sns.ui.SnsMsgUI")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val display = WeDatabaseApi.getFriend(actor)?.displayName.orEmpty().ifBlank { actor }
        val message = kind.label + if (showText && text.isNotBlank()) "：${text.take(120)}" else ""
        val notification = Notification.Builder(context, channel).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(display).setContentText(message).setContentIntent(pending)
            .setWhen(eventTime * 1000L).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).build()
        runCatching { nm.notify("wcx_moments_follow", id, notification) }
            .onFailure { WeLogger.w(TAG, "朋友圈通知发布失败", it) }
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var selected by remember { mutableStateOf(targets) }
            var events by remember { mutableStateOf(kinds) }
            var play by remember { mutableStateOf(sound) }
            var vibrate by remember { mutableStateOf(vibration) }
            var begin by remember { mutableStateOf(from) }
            var finish by remember { mutableStateOf(until) }
            var preview by remember { mutableStateOf(showText) }
            AlertDialogContent(title = { Text("通知提醒") }, text = {
                DefaultColumn(Modifier.verticalScroll(rememberScrollState())) {
                    AppearanceSettingsSection("关注好友") {
                        AppearanceSettingsEntry("选择关注好友", "已选择 ${selected.size} 人") {
                            showComposeDialog(context) {
                                ContactsSelector(title = "关注好友", contacts = WeDatabaseApi.getFriends(),
                                    initialSelectedWxIds = selected, confirmLabel = "保存", onDismiss = onDismiss) {
                                    selected = it; onDismiss()
                                }
                            }
                        }
                    }
                    AppearanceSettingsSection("提醒事件") {
                        Kind.entries.forEach { kind ->
                            Row {
                                Checkbox(kind.name in events, { checked ->
                                    events = if (checked) events + kind.name else events - kind.name
                                })
                                Text(kind.label, Modifier.padding(top = 12.dp))
                            }
                        }
                    }
                    AppearanceSettingsSection("通知方式") {
                        Text("使用通知栏提醒，遵循系统通知权限和勿扰设置。")
                        Row { Checkbox(play, { play = it }); Text("通知铃声", Modifier.padding(top = 12.dp)) }
                        Row { Checkbox(vibrate, { vibrate = it }); Text("振动", Modifier.padding(top = 12.dp)) }
                        Row { Checkbox(preview, { preview = it }); Text("显示动态或评论正文", Modifier.padding(top = 12.dp)) }
                        AppearanceSettingsEntry("系统通知及铃声设置", "在对应渠道选择铃声、重要程度及权限") {
                            val channel = ensureChannel(play, vibrate)
                            runCatching { context.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, HostInfo.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, channel)) }
                                .onFailure { showToast("无法打开通知设置") }
                        }
                        TextField(begin, { begin = it.take(5) }, label = { Text("开始 HH:mm") }, modifier = Modifier.fillMaxWidth())
                        TextField(finish, { finish = it.take(5) }, label = { Text("结束 HH:mm（空为不限）") }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }, dismissButton = { TextButton(onDismiss) { Text("取消") } }, confirmButton = {
                Button(onClick = {
                    if (!MomentsInteractionRules.validRange(begin, finish)) {
                        showToast("请输入完整有效的提醒时段"); return@Button
                    }
                    gen.incrementAndGet()
                    updateFollow(WeApi.selfWxId, selected)
                    targets = selected; kinds = events; sound = play; vibration = vibrate; from = begin; until = finish; showText = preview
                    gen.incrementAndGet()
                    showToast("已保存"); onDismiss()
                }) { Text("保存") }
            })
        }
    }
}
