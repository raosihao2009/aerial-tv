package app.orchard.tv.apps.danmaku

/**
 * 一条直播间弹幕。
 *
 * 匿名/未登录拉到的弹幕, 服务端会把昵称保护成 `*`、uid 记 0; 这里原样保留, 由渲染层决定怎么显名。
 *
 * @param mode B 站弹幕类型: 1=滚动(右→左), 2=顶部, 3=底部, 4=反向(左→右)。
 * @param fontSize B 站字号档(px): 12 非常小 / 16 特小 / 18 小 / 25 中 / 36 大 / 45 很大 / 64 特别大; 缺省 25(中字)。
 */
data class DanmakuMsg(
    val uid: Long,
    val uname: String,
    val text: String,
    val color: Long,
    val mode: Int,
    val fontSize: Int = 25,
)
