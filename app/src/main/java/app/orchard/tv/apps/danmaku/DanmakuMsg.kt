package app.orchard.tv.apps.danmaku

/**
 * 一条直播间弹幕。
 *
 * 匿名/未登录拉到的弹幕, 服务端会把昵称保护成 `*`、uid 记 0; 这里原样保留, 由渲染层决定怎么显名。
 *
 * @param mode B 站弹幕类型: 1/2/3/6=滚动, 4=固定底部, 5=固定顶部, 7=高级/特殊。
 * @param fontSize B 站字号档(px): 12 非常小 / 16 特小 / 18 小 / 25 中 / 36 大 / 45 很大 / 64 特别大; 缺省 25(中字)。
 */
data class DanmakuMsg(
    val uid: Long,
    val uname: String,
    val text: String,
    val color: Long,
    val mode: Int,
    val fontSize: Int = 25,
    /** 弹幕唯一 id(dmid, info[0][7]); 用于去重指纹, 缺失为 0 时退回 uid|text。 */
    val dmId: Long = 0L,
)
