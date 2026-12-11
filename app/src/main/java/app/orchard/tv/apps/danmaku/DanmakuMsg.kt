package app.orchard.tv.apps.danmaku

/**
 * 一条直播间弹幕。
 *
 * 匿名/未登录拉到的弹幕, 服务端会把昵称保护成 `*`、uid 记 0; 这里原样保留, 由渲染层决定怎么显名。
 *
 * @param mode B 站弹幕类型: 1=滚动, 2=顶部, 3=底部, 4=反向。
 */
data class DanmakuMsg(
    val uid: Long,
    val uname: String,
    val text: String,
    val color: Long,
    val mode: Int,
)
