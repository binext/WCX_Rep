package com.Johnny.wcx.features.items.moments

import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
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
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.showToast
import dev.ujhhgtg.reflekt.reflekt
import java.time.LocalTime
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@Feature(name = "自动评论", categories = ["朋友圈"], description = "按评论库与规则处理启用后的好友新动态")
object AutoCommentMoments : ClickableFeature(), WeMomentsApi.PostStoredListener {
    private const val TAG = "AutoCommentMoments"
    private val generation = AtomicLong()
    private val queued = ConcurrentHashMap.newKeySet<String>()
    private val worker = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(128), { r -> Thread(r, "MomentsCommentWorker") }).apply {
        allowCoreThreadTimeOut(true)
    }
    // 仅内存保留短时待确认：重启不补发评论或追加联动点赞。
    private data class Submitted(val owner: String, val text: String, val ownIds: Set<Int>, val expires: Long, val token: Long)
    private val submitted = LinkedHashMap<String, Submitted>()
    private var rulesJson by WePrefs.prefOption("moments_comment_rules", "[]")
    private var useWhitelist by WePrefs.prefOption("moments_comment_use_whitelist", true)
    private var whitelist by WePrefs.prefOption("moments_comment_whitelist", emptySet())
    private var blacklist by WePrefs.prefOption("moments_comment_blacklist", emptySet())
    private var types by WePrefs.prefOption("moments_comment_content_types", emptySet())
    private var start by WePrefs.prefOption("moments_comment_start", "")
    private var end by WePrefs.prefOption("moments_comment_end", "")
    private var ageHours by WePrefs.prefOption("moments_comment_age_hours", 0)
    private var dailyLimit by WePrefs.prefOption("moments_comment_daily_limit", 0)
    private var delaySeconds by WePrefs.prefOption("moments_comment_interval_seconds", 0)
    private var lastSentAt = 0L
    private var skipOwn by WePrefs.prefOption("moments_comment_skip_own", true)
    private var alsoLike by WePrefs.prefOption("moments_comment_also_like", false)
    private var onlyLiked by WePrefs.prefOption("moments_comment_only_liked", false)
    private fun now() = System.currentTimeMillis() / 1000L
    private fun watermarkKey(account: String) = "moments_comment_watermark_$account"
    private fun resetPendingKey(account: String) = "moments_comment_reset_pending_$account"

    private fun watermark(account: String): Long {
        if (account.isBlank()) return 0L
        val key = watermarkKey(account)
        val saved = WePrefs.getLongOrDef(key, 0L)
        if (saved > 0 && !WePrefs.getBoolOrFalse(resetPendingKey(account))) return saved
        val current = now()
        WePrefs.putLong(key, current)
        if (WePrefs.getLongOrDef(key, 0L) != current) return 0L
        WePrefs.remove(resetPendingKey(account))
        return current
    }

    override fun onEnable() {
        watermark(WeApi.selfWxId)
        WeMomentsApi.addPostStoredListener(this)
    }

    override fun onDisable() {
        generation.incrementAndGet()
        WeMomentsApi.removePostStoredListener(this)
        val account = WeApi.selfWxId
        if (account.isNotBlank()) WePrefs.putBool(resetPendingKey(account), true)
    }

    internal fun wantsRefresh(): Boolean = isActive && isEnabled &&
        (!useWhitelist || whitelist.isNotEmpty()) && MomentsCommentRule.decode(rulesJson).any { it.enabled && it.choices().isNotEmpty() }

    override fun onStored(snsId: Long) {
        val account = WeApi.selfWxId
        if (!isActive || !isEnabled || account.isBlank()) return
        val token = generation.get()
        val key = "$account:$token:$snsId"
        if (!queued.add(key)) return
        try {
            worker.execute {
                try {
                    if (stillActive(account, token)) process(account, snsId, token)
                } catch (e: Exception) {
                    WeLogger.w(TAG, "自动评论处理失败", e)
                } finally { queued.remove(key) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            queued.remove(key)
        }
    }

    internal fun canLink(account: String) = isActive && isEnabled && alsoLike && !onlyLiked && WeApi.selfWxId == account

    private fun stillActive(account: String, token: Long) = isActive && isEnabled &&
        generation.get() == token && WeApi.selfWxId == account

    private fun ownComments(info: Any, account: String): List<Pair<Int, String>>? {
        val obj = WeMomentsApi.readSnsObject(info) ?: return null
        val list = obj.CommentUserList ?: return null
        if (obj.CommentCount != list.size || obj.CommentUserListCount != list.size) return null
        val own = mutableListOf<Pair<Int, String>>()
        for (entry in list) {
            val actor = entry.reflekt().firstFieldOrNull { name = "d" }?.get() as? String ?: return null
            if (actor != account) continue
            val id = entry.reflekt().firstFieldOrNull { name = "m" }?.get() as? Int ?: return null
            val text = entry.reflekt().firstFieldOrNull { name = "h" }?.get() as? String ?: return null
            own.add(id to text)
        }
        return own
    }

    /** 不使用乐观 likeFlag 作为仅赞后评论的确认依据。 */
    internal fun hasConfirmedLike(info: Any, account: String): Boolean {
        if (FakeMomentsLikes.isActive) return false
        val obj = WeMomentsApi.readSnsObject(info) ?: return false
        return obj.LikeFlag != 0 && obj.LikeUserList.orEmpty().any { entry ->
            entry.reflekt().firstFieldOrNull { name = "d" }?.get() == account &&
                ((entry.reflekt().firstFieldOrNull { name = "i" }?.get() as? Int) ?: 0) > 0
        }
    }

    private fun process(account: String, snsId: Long, token: Long, retry: Int = 0, delayed: Boolean = false) {
        val current = now()
        submitted.entries.removeIf { it.value.expires <= current || it.value.token != token }
        val id = snsId.toString()
        val claimKey = "$account:$snsId"
        val info = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: return
        val owner = WeMomentsApi.getOwnerWxId(info)?.trim().orEmpty()
        if (owner.isBlank() || owner == account || owner.endsWith("@stranger") || HideContacts.isHiddenNow(owner)) return
        if (AntiMomentsDelete.wasIntercepted(account, snsId) || WeMomentsApi.isAd(info) ||
            WeMomentsApi.isDieItem(info) || WeMomentsApi.isWaitPost(info) || !WeMomentsApi.isSourceExist(info, 2)) return
        if (FakeMomentsComments.isActive || FakeMomentsLikes.isActive) return
        val previous = submitted[claimKey]
        if (previous != null) {
            val own = ownComments(info, account) ?: return
            if (owner == previous.owner && own.any { (cid, text) -> cid != 0 && cid !in previous.ownIds && text == previous.text }) {
                submitted.remove(claimKey)
                MomentsInteractionLedger.record(account, id, owner, "评论", "观察到新评论", "本人同文评论已入库")
                // 原生回执与待发 ID 未实机验证，仅基于同文回读不宣称服务端确认。
                // 联动只在观察到新本人评论后请求，且沿用原点赞条件。
                if (alsoLike && !onlyLiked && stillActive(account, token)) AutoLikeMoments.requestLinkedLike(account, snsId)
            }
            return
        }
        val boundary = watermark(account)
        val proto = WeMomentsApi.getTimelineProto(info) ?: return
        val created = proto.createTime.toLong()
        if (boundary <= 0L || created <= boundary || created > current) return
        if (proto.contentDesc.orEmpty().contains(AntiMomentsDelete.INTERCEPT_MARKER)) return
        if (useWhitelist && owner !in whitelist || !useWhitelist && owner in blacklist) return
        if (WeDatabaseApi.getFriend(owner)?.wxId != owner) return
        if (MomentsInteractionLedger.hasCommentClaim(account, snsId)) return
        fun skip(reason: String) = MomentsInteractionLedger.record(account, id, owner, "评论", "跳过", reason)
        val filters = MomentsInteractionRules("", "", types, start, end, ageHours, dailyLimit)
        filters.skip(proto, false, LocalTime.now(), current)?.let { reason ->
            // 明确在时段外观察到的动态不在稍后刷新时补发评论。
            if (reason == "不在生效时段") MomentsInteractionLedger.claimComment(account, snsId, created, boundary)
            skip(reason)
            return
        }
        val text = listOfNotNull(proto.contentDesc, proto.contentObj?.title).joinToString("\n")
        val rule = MomentsCommentRule.select(MomentsCommentRule.decode(rulesJson), text) ?: run {
            skip("未匹配评论规则"); return
        }
        val own = ownComments(info, account) ?: run { skip("本人评论状态未知"); return }
        if (skipOwn && own.isNotEmpty()) { skip("已有本人评论"); return }
        if (onlyLiked && !hasConfirmedLike(info, account)) {
            if (retry < 3 && AutoLikeMoments.isPendingLike(account, snsId)) {
                Thread.sleep(2000)
                if (stillActive(account, token)) process(account, snsId, token, retry + 1, delayed)
            } else skip("尚无可确认的本人点赞")
            return
        }
        val wait = delaySeconds.coerceIn(0, 300) * 1000L - (android.os.SystemClock.elapsedRealtime() - lastSentAt)
        if (!delayed && lastSentAt > 0 && wait > 0) {
            Thread.sleep(wait)
            if (stillActive(account, token)) process(account, snsId, token, retry, true)
            return
        }
        val choices = rule.choices()
        val cursorKey = "moments_comment_cursor_${account}_${rule.id}"
        val cursor = WePrefs.getIntOrDef(cursorKey, 0).coerceAtLeast(0) % choices.size
        val comment = if (rule.random) choices.random() else choices[cursor]
        if (!stillActive(account, token)) return
        val budget = MomentsInteractionLedger.reserve(account, owner, dailyLimit, "comment") ?: run {
            skip("每日评论上限或预算保存失败"); return
        }
        if (!MomentsInteractionLedger.claimComment(account, snsId, created, boundary)) {
            MomentsInteractionLedger.release(account, owner, budget, "comment")
            skip("已提交或防重复记录保存失败")
            return
        }
        // 持久化占位发生在调用之前，哪怕结果未知也不自动重发。
        if (!stillActive(account, token)) {
            MomentsInteractionLedger.release(account, owner, budget, "comment")
            skip("功能状态已变化")
            return
        }
        val result = WeMomentsApi.comment(info, comment)
        if (result.sent) {
            lastSentAt = android.os.SystemClock.elapsedRealtime()
            if (!rule.random) WePrefs.putInt(cursorKey, (cursor + 1) % choices.size)
            if (submitted.size < 128) submitted[claimKey] = Submitted(owner, comment, own.map { it.first }.toSet(), current + 300, token)
        } else if (result.error == null) {
            MomentsInteractionLedger.release(account, owner, budget, "comment")
        }
        MomentsInteractionLedger.record(account, id, owner, "评论",
            if (result.sent) "已提交" else if (result.error != null) "结果未知" else "失败",
            "${rule.title} · ${result.message}" + if (result.sent) " · $comment" else "")
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var localRules by remember { mutableStateOf(MomentsCommentRule.decode(rulesJson)) }
            var white by remember { mutableStateOf(useWhitelist) }
            var whites by remember { mutableStateOf(whitelist) }
            var blacks by remember { mutableStateOf(blacklist) }
            var selectedTypes by remember { mutableStateOf(types) }
            var from by remember { mutableStateOf(start) }
            var until by remember { mutableStateOf(end) }
            var age by remember { mutableStateOf(ageHours.toString()) }
            var limit by remember { mutableStateOf(dailyLimit.toString()) }
            var delay by remember { mutableStateOf(delaySeconds.toString()) }
            var skip by remember { mutableStateOf(skipOwn) }
            var linked by remember { mutableStateOf(alsoLike) }
            var liked by remember { mutableStateOf(onlyLiked) }
            AlertDialogContent(title = { Text("自动评论") }, text = {
                DefaultColumn(Modifier.verticalScroll(rememberScrollState())) {
                    AppearanceSettingsSection("评论范围") {
                        AppearanceSettingsSegments(listOf("黑名单", "白名单"), if (white) 1 else 0) { white = it == 1 }
                        AppearanceSettingsEntry(if (white) "配置白名单" else "配置黑名单",
                            "已选择 ${if (white) whites.size else blacks.size} 位好友") {
                            showComposeDialog(context) {
                                ContactsSelector(title = "选择好友", contacts = WeDatabaseApi.getFriends(),
                                    initialSelectedWxIds = if (white) whites else blacks, confirmLabel = "保存", onDismiss = onDismiss) {
                                    ids -> if (white) whites = ids else blacks = ids
                                    onDismiss()
                                }
                            }
                        }
                    }
                    AppearanceSettingsSection("随机评论库") {
                        Text("未命中场景规则时使用；每行一条，可随机或顺序循环。")
                        val general = localRules.firstOrNull { it.isGeneral }
                        AppearanceSettingsEntry("编辑通用评论库", if (general == null) "尚未设置" else "${general.choices().size} 条") {
                            editRule(context, general ?: MomentsCommentRule(title = "通用评论库", matchAll = true), true) { updated ->
                                localRules = localRules.filterNot { it.isGeneral } + updated
                            }
                        }
                        if (general != null) Row {
                            Checkbox(general.enabled, { enabled -> localRules = localRules.map {
                                if (it.id == general.id) it.copy(enabled = enabled) else it
                            } }); Text("启用通用评论库", Modifier.padding(top = 12.dp))
                        }
                    }
                    AppearanceSettingsSection("场景评论规则") {
                        Text("场景优先，按顺序匹配第一条启用规则。")
                        localRules.forEachIndexed { index, rule ->
                            if (rule.isGeneral) return@forEachIndexed
                            Row {
                                Text(rule.title, Modifier.weight(1f).clickable {
                                    editRule(context, rule) { updated ->
                                        localRules = localRules.map { if (it.id == rule.id) updated else it }
                                    }
                                }.padding(8.dp))
                                Checkbox(rule.enabled, { enabled -> localRules = localRules.map {
                                    if (it.id == rule.id) it.copy(enabled = enabled) else it
                                } })
                            }
                            Row {
                                TextButton({ if (index > 0) localRules = localRules.toMutableList().apply {
                                    add(index - 1, removeAt(index))
                                } }, enabled = index > 0) { Text("上移") }
                                TextButton({ localRules = localRules.filterNot { it.id == rule.id } }) { Text("删除") }
                                TextButton({ editRule(context, rule) { updated ->
                                    localRules = localRules.map { if (it.id == rule.id) updated else it }
                                } }) { Text("编辑") }
                            }
                        }
                        TextButton({ editRule(context, MomentsCommentRule()) { if (localRules.size < 50) localRules = localRules + it } },
                            enabled = localRules.size < 50) { Text("新建规则") }
                        AppearanceSettingsEntry("场景预设", "10 种可选场景") {
                            showComposeDialog(context) {
                                AlertDialogContent(title = { Text("添加场景预设") }, text = {
                                    DefaultColumn(Modifier.verticalScroll(rememberScrollState())) {
                                        MomentsCommentRule.presets().forEach { preset ->
                                            TextButton({ editRule(context, preset) {
                                                if (localRules.size < 50) localRules = localRules + it
                                            } }, enabled = localRules.size < 50) { Text(preset.title) }
                                        }
                                    }
                                }, confirmButton = { Button(onClick = onDismiss) { Text("关闭") } })
                            }
                        }
                    }
                    AppearanceSettingsSection("类型与时间") {
                        Text("动态类型（不选为不限）")
                        MomentsInteractionRules.typeOptions.forEach { kind ->
                            Row(Modifier.fillMaxWidth().clickable {
                                selectedTypes = if (kind.name in selectedTypes) selectedTypes - kind.name else selectedTypes + kind.name
                            }) { Checkbox(kind.name in selectedTypes, null); Text(kind.label, Modifier.padding(top = 12.dp)) }
                        }
                        TextField(from, { from = it.take(5) }, label = { Text("开始 HH:mm") }, modifier = Modifier.fillMaxWidth())
                        TextField(until, { until = it.take(5) }, label = { Text("结束 HH:mm（空为不限）") }, modifier = Modifier.fillMaxWidth())
                        TextField(age, { age = it.filter(Char::isDigit).take(5) }, label = { Text("有效期（小时，0 不限）") }, modifier = Modifier.fillMaxWidth())
                        TextField(limit, { limit = it.filter(Char::isDigit).take(5) }, label = { Text("每日单人评论上限（0 不限）") }, modifier = Modifier.fillMaxWidth())
                    }
                    TextField(delay, { delay = it.filter(Char::isDigit).take(3) }, label = { Text("评论最小间隔（秒，0–300）") }, modifier = Modifier.fillMaxWidth())
                    AppearanceSettingsSection("互动联动") {
                        Row { Checkbox(skip, { skip = it }); Text("已有本人评论时跳过", Modifier.padding(top = 12.dp)) }
                        Row { Checkbox(liked, { liked = it }); Text("仅评论已点赞的动态", Modifier.padding(top = 12.dp)) }
                        Row { Checkbox(linked, { linked = it }, enabled = !liked); Text("评论后同时点赞（沿用点赞筛选）", Modifier.padding(top = 12.dp)) }
                    }
                    AppearanceSettingsEntry("自动互动记录", "查看评论、点赞及跳过原因") { AutoLikeMoments.showRecords(context) }
                }
            }, dismissButton = { TextButton(onDismiss) { Text("取消") } }, confirmButton = {
                Button(onClick = {
                    if (!MomentsInteractionRules.validRange(from, until)) {
                        showToast("请输入完整有效的生效时段")
                        return@Button
                    }
                    generation.incrementAndGet()
                    rulesJson = MomentsCommentRule.encode(localRules)
                    useWhitelist = white; whitelist = whites; blacklist = blacks; types = selectedTypes
                    start = from; end = until; ageHours = age.toIntOrNull() ?: 0; dailyLimit = limit.toIntOrNull() ?: 0
                    skipOwn = skip; onlyLiked = liked; alsoLike = linked; delaySeconds = (delay.toIntOrNull() ?: 0).coerceIn(0, 300)
                    // 规则更改只适用于此后发布的动态。
                    val account = WeApi.selfWxId
                    if (account.isNotBlank()) WePrefs.putLong(watermarkKey(account), now())
                    generation.incrementAndGet()
                    showToast("已保存"); onDismiss()
                }) { Text("保存") }
            })
        }
    }

    private fun editRule(context: ComponentActivity, original: MomentsCommentRule, general: Boolean = false, save: (MomentsCommentRule) -> Unit) {
        showComposeDialog(context) {
            var title by remember { mutableStateOf(original.title) }
            var words by remember { mutableStateOf(original.keywords) }
            var excluded by remember { mutableStateOf(original.exclusions) }
            var templates by remember { mutableStateOf(original.templates) }
            var random by remember { mutableStateOf(original.random) }
            AlertDialogContent(title = { Text("评论规则") }, text = {
                DefaultColumn(Modifier.verticalScroll(rememberScrollState())) {
                    TextField(title, { title = it.take(50) }, label = { Text("名称") }, modifier = Modifier.fillMaxWidth())
                    if (!general) {
                    TextField(words, { words = it.take(1000) }, label = { Text("触发词（逗号或换行分隔）") }, modifier = Modifier.fillMaxWidth())
                    TextField(excluded, { excluded = it.take(1000) }, label = { Text("排除词") }, modifier = Modifier.fillMaxWidth())
                    }
                    TextField(templates, { templates = it.take(4000) }, label = { Text("评论库（每行一条）") }, modifier = Modifier.fillMaxWidth())
                    AppearanceSettingsSegments(listOf("随机选择", "顺序循环"), if (random) 0 else 1) { random = it == 0 }
                }
            }, dismissButton = { TextButton(onDismiss) { Text("取消") } }, confirmButton = {
                Button(onClick = {
                    val rule = original.copy(title = title.trim(), keywords = if (general) "" else words, exclusions = if (general) "" else excluded,
                        templates = templates, random = random, matchAll = general)
                    if (rule.title.isBlank() || rule.choices().isEmpty() || (words.isBlank() && !general)) {
                        showToast("请填写名称、评论库及触发条件")
                        return@Button
                    }
                    save(rule); onDismiss()
                }) { Text("保存") }
            })
        }
    }
}
