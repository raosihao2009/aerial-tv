package app.orchard.tv.apps.danmaku

/** 一条弹幕里的表情素材: 触发词/唯一标识 → 图片地址与尺寸。 */
data class Emote(
    val url: String,
    val width: Int,
    val height: Int,
    val unique: String,
    /** 触发词(全局表情=emoji 文本; 房间表情=emoticon_unique), 发送时回填到 msg。 */
    val label: String,
    /** 分组: system=系统小黄脸(可混排进文字) / official=通用大表情(直发) / room=房间专属大表情(直发)。 */
    val category: String = "official",
    /** 所属表情包包名(房间/通用包标题用)。 */
    val pkgName: String = "",
)

/**
 * 一条直播间弹幕。
 *
 * 匿名/未登录拉到的弹幕, 服务端会把昵称保护成 `*`、uid 记 0; 这里原样保留, 由渲染层决定怎么显名。
 *
 * @param mode B 站弹幕类型: 1/2/3/6=滚动, 4=固定底部, 5=固定顶部, 7=高级/特殊。
 * @param fontSize B 站字号档(px): 12 非常小 / 16 特小 / 18 小 / 25 中 / 36 大 / 45 很大 / 64 特别大; 缺省 25(中字)。
 * @param dmKey 去重指纹键: 优先 extra.id_str 唯一 id, 退回 uid|text, 再退随机 rnd; 用于挡重连/重复帧。
 * @param emotes 本条弹幕携带的表情素材表, 键为文本里的触发词; 空表表示纯文字弹幕。
 */
data class DanmakuMsg(
    val uid: Long,
    val uname: String,
    val text: String,
    val color: Long,
    val mode: Int,
    val fontSize: Int = 25,
    /** 旧数字 dmid(保留兼容); 去重统一走 [dmKey]。 */
    val dmId: Long = 0L,
    val dmKey: String = "",
    val emotes: Map<String, Emote> = emptyMap(),
)

/** 按 emoticon_unique 前缀归类: emoji_=系统小黄脸可混排; room_=房间专属; 其余=通用大表情, 两类大表情均直发。 */
fun emoticonCategory(unique: String?): String = when {
    unique == null -> "official"
    unique.startsWith("emoji_") -> "system"
    unique.startsWith("room_") -> "room"
    else -> "official"
}

/** 表情/封面图 URL 归一到 https: B 站 CDN 部分回包明文 http:// 或协议相对 //, 避免明文图被拦/裂图。 */
fun httpsUrl(u: String?): String {
    if (u.isNullOrBlank()) return ""
    if (u.startsWith("//")) return "https:$u"
    if (u.startsWith("http://")) return "https://" + u.removePrefix("http://")
    return u
}
