package com.music.bitchord.data.netease

import com.music.bitchord.data.model.TopPickMood

/**
 * One mood card's NetEase search recipe.
 *
 * [tagNames] are matched against `/api/tag/list/get` (scenes, moods and styles);
 * [searchTerms] are the fallback song/playlist queries when a tag line is gone
 * or unavailable. Keeping these separate per mood is what stops every card from
 * falling back to the same generic recommended playlists.
 */
internal data class NeteaseMoodQuery(
    val mood: String,
    val label: String,
    val tagNames: List<String>,
    val searchTerms: List<String>,
)

internal object NeteaseMoodCatalog {
    private val queries = listOf(
        NeteaseMoodQuery("ENERGY", "活力", listOf("兴奋", "运动", "电子"), listOf("活力", "运动", "电子")),
        NeteaseMoodQuery("RELAX", "放松", listOf("放松", "轻音乐", "安静"), listOf("放松", "轻音乐", "安静")),
        NeteaseMoodQuery("FEELING_BLUE", "伤感", listOf("伤感", "孤独", "安静"), listOf("伤感", "难过", "孤独")),
        NeteaseMoodQuery("FEEL_GOOD", "快乐", listOf("快乐", "清新", "流行"), listOf("快乐", "开心", "清新")),
        NeteaseMoodQuery("FOCUS", "专注", listOf("学习", "工作", "轻音乐"), listOf("专注", "学习", "轻音乐")),
        NeteaseMoodQuery("HEARTBREAK", "心碎", listOf("伤感", "思念", "孤独"), listOf("失恋", "心碎", "伤感")),
        NeteaseMoodQuery("LOVE", "爱情", listOf("浪漫", "约会", "情歌"), listOf("浪漫", "情歌", "约会")),
        NeteaseMoodQuery("AFTER_HOURS", "下班后", listOf("夜晚", "爵士", "R&B/Soul"), listOf("微醺", "夜晚", "爵士")),
        NeteaseMoodQuery("ALONE_TIME", "独处", listOf("孤独", "民谣", "安静"), listOf("独处", "民谣", "安静")),
        NeteaseMoodQuery("CHILL", "放松一下", listOf("放松", "清新", "轻音乐"), listOf("chill", "放松", "清新")),
        NeteaseMoodQuery("COMMUTING", "通勤", listOf("驾车", "地铁", "旅行"), listOf("通勤", "驾车", "旅行")),
        NeteaseMoodQuery("EATING_COOKING", "做饭用餐", listOf("咖啡馆", "下午茶", "爵士"), listOf("咖啡", "下午茶", "做饭")),
        NeteaseMoodQuery("EVENING", "夜晚", listOf("夜晚", "放松", "爵士"), listOf("晚风", "夜晚", "放松")),
        NeteaseMoodQuery("FITNESS", "健身", listOf("运动", "电子", "舞曲"), listOf("健身", "运动", "电子")),
        NeteaseMoodQuery("GAMING", "游戏", listOf("游戏", "电子", "动漫"), listOf("游戏", "电音", "动漫")),
        NeteaseMoodQuery("HOME", "居家", listOf("下午茶", "咖啡馆", "轻音乐"), listOf("居家", "慵懒", "下午茶")),
        NeteaseMoodQuery("MORNING", "清晨", listOf("清晨", "清新", "流行"), listOf("清晨", "早安", "清新")),
        NeteaseMoodQuery("MOTIVATION", "励志", listOf("兴奋", "摇滚", "励志"), listOf("励志", "热血", "摇滚")),
        NeteaseMoodQuery("OUTDOORS", "户外", listOf("运动", "旅行", "民谣"), listOf("户外", "跑步", "旅行")),
        NeteaseMoodQuery("PARTY", "派对", listOf("聚会", "舞曲", "电子"), listOf("派对", "聚会", "舞曲")),
        NeteaseMoodQuery("SLEEP", "助眠", listOf("安静", "轻音乐", "助眠"), listOf("助眠", "睡眠", "轻音乐")),
        NeteaseMoodQuery("SOCIAL", "社交", listOf("聚会", "流行", "怀旧"), listOf("聚会", "朋友", "社交")),
        NeteaseMoodQuery("SPORTS", "运动", listOf("运动", "说唱", "摇滚"), listOf("运动", "篮球", "说唱")),
        NeteaseMoodQuery("SUMMERTIME", "夏日", listOf("夏天", "清新", "流行"), listOf("夏天", "夏日", "清新")),
        NeteaseMoodQuery("HOLIDAY", "假日", listOf("节日", "快乐", "怀旧"), listOf("节日", "假日", "快乐")),
        NeteaseMoodQuery("WEEKEND", "周末", listOf("聚会", "舞曲", "清新"), listOf("周末", "派对", "舞曲")),
        NeteaseMoodQuery("WELLBEING", "治愈", listOf("治愈", "放松", "冥想"), listOf("治愈", "放松", "冥想")),
        NeteaseMoodQuery("WORK", "工作", listOf("工作", "学习", "轻音乐"), listOf("工作", "专注", "轻音乐")),
    ).associateBy { it.mood }

    fun queryForMood(moodName: String?): NeteaseMoodQuery? =
        moodName?.let { queries[it] }

    /** Legacy YouTube mood category ids only identify a category, not the individual activity. */
    fun queryForParams(params: String?): NeteaseMoodQuery? {
        if (params.isNullOrBlank()) return null
        val mood = TopPickMood.entries.firstOrNull { it.params == params } ?: return null
        return queries[mood.name]
    }

    fun all(): List<NeteaseMoodQuery> = queries.values.toList()
}
