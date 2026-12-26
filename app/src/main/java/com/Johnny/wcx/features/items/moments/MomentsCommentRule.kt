package com.Johnny.wcx.features.items.moments

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** 自定义和场景预设共用同一规则结构，列表第一条命中生效。 */
internal data class MomentsCommentRule(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "",
    val enabled: Boolean = true,
    val keywords: String = "",
    val exclusions: String = "",
    val templates: String = "",
    val random: Boolean = true,
    val matchAll: Boolean = false,
) {
    fun choices() = templates.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.distinct().toList()
    private fun words(input: String) = input.split(Regex("[\\r\\n,，;；]+")).map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
    fun matches(text: String): Boolean {
        if (!enabled || choices().isEmpty()) return false
        val lower = text.lowercase(Locale.ROOT)
        if (words(exclusions).any { it in lower }) return false
        val include = words(keywords)
        return if (include.isEmpty()) matchAll else include.any { it in lower }
    }
    fun encode() = JSONObject().put("id", id).put("title", title).put("enabled", enabled)
        .put("keywords", keywords).put("exclusions", exclusions).put("templates", templates)
        .put("random", random).put("matchAll", matchAll)

    companion object {
        fun decode(raw: String): List<MomentsCommentRule> = runCatching {
            val array = JSONArray(raw)
            List(array.length()) { i ->
                val o = array.getJSONObject(i)
                MomentsCommentRule(o.getString("id"), o.getString("title"), o.optBoolean("enabled", true),
                    o.optString("keywords"), o.optString("exclusions"), o.optString("templates"),
                    o.optBoolean("random", true), o.optBoolean("matchAll", false))
            }.take(50)
        }.getOrDefault(emptyList())

        fun encode(rules: List<MomentsCommentRule>) = JSONArray().apply {
            rules.forEach { put(it.encode()) }
        }.toString()

        fun presets() = listOf(
            MomentsCommentRule(title = "生日祝福", keywords = "生日快乐,生日蛋糕", exclusions = "忌日,悼念,去世",
                templates = "生日快乐！\n祝你平安喜乐！"),
            MomentsCommentRule(title = "喜事祝福", keywords = "结婚啦,新婚快乐,喜结连理", exclusions = "离婚,分手,遗憾",
                templates = "恭喜恭喜！\n祝新婚快乐，幸福美满！"),
            MomentsCommentRule(title = "宝宝成长", keywords = "满月快乐,周岁快乐,宝宝生日", exclusions = "生病,住院",
                templates = "祝宝宝健康快乐成长！\n愿宝宝平安健康！")
        )
    }
}
