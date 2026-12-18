package com.Johnny.wcx.features.api.core.models

interface IWeContact {
    val wxId: String
    val nickname: String
    val displayName: String
    val avatarUrl: String
}

// 基础用户信息模型
data class WeContact(
    override val wxId: String,
    override val nickname: String,
    val customWxId: String,
    val remarkName: String,
    val initialNickname: String,
    val nicknamePinyin: String,
    override val avatarUrl: String,
    val encryptedUsername: String,
    val type: Int
) : IWeContact {
    override val displayName: String
        get() = if (remarkName.isNotBlank()) "$remarkName ($nickname)" else nickname
}

// 群聊信息模型
data class WeGroup(
    override val wxId: String,
    override val nickname: String,
    val nicknameShortPinyin: String,
    val nicknamePinyin: String,
    override val avatarUrl: String
) : IWeContact {
    override val displayName: String
        get() = nickname
}

enum class OfficialAccountKind(val label: String) {
    SUBSCRIPTION("订阅号"), SERVICE("服务号"), UNKNOWN("类型未知");

    companion object {
        fun fromBizType(value: Any?): OfficialAccountKind = when (value?.toString()?.toIntOrNull()) {
            0 -> SUBSCRIPTION
            1 -> SERVICE
            else -> UNKNOWN
        }
    }
}

// 公众号信息模型
data class WeOfficialAccount(
    override val wxId: String,
    override val nickname: String,
    override val avatarUrl: String,
    val kind: OfficialAccountKind = OfficialAccountKind.UNKNOWN,
) : IWeContact {
    override val displayName: String
        get() = nickname
}

// 消息模型
data class WeMessage(
    val msgId: Long,
    val msgSvrId: Long,
    val talker: String,
    val content: String,
    val typeCode: Int,
    val createTime: Long,
    val isSend: Int
) {
    val type = MessageType.fromCode(typeCode)
}
