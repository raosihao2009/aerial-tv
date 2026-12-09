package app.orchard.tv.apps

/**
 * 当前在播直播源的有序候选流共享给手机端(H5)。
 *
 * 手机端「电视直给」取流模式下, 不再自己走壳解析, 直接沿用电视探速/排好序的候选;
 * 候选只在内存态, 换源/断流即清空。候选带签名时效, 电视侧重拉刷新后这里同步更新。
 */
object LiveStreamShare {
    @Volatile
    var sourceId: String = ""
        private set

    @Volatile
    var urls: List<String> = emptyList()
        private set

    fun update(id: String, streams: List<String>) {
        sourceId = id
        urls = streams
    }

    fun clear() {
        sourceId = ""
        urls = emptyList()
    }
}
