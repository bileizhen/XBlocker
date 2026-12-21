package io.github.xblocker.core

import java.util.Locale

data class SymbolEntry(
    val token: String,
    val labelZhHans: String,
    val labelZhHant: String,
    val labelEn: String,
    val keywords: String = "",
)

data class SymbolCategory(
    val id: String,
    val items: List<SymbolEntry>,
)

data class NameCharPreset(
    val id: String,
    val example: String,
)

/** Curated dictionary of flags, identity signs, and decorative Unicode symbols plus character-class presets. */
object NameSymbolDictionary {
    const val MAX_SYMBOLS = 500
    const val MAX_SYMBOL_LENGTH = 64

    const val PRESET_ANY_FLAG = "preset:any_flag"
    const val PRESET_LGBTQ = "preset:lgbtq"
    const val PRESET_FANCY_FONT = "preset:fancy_font"
    const val PRESET_ENCLOSED = "preset:enclosed"
    const val PRESET_ZALGO = "preset:zalgo"
    const val PRESET_INVISIBLE = "preset:invisible"
    const val PRESET_DECORATIVE = "preset:decorative"

    val presets: List<NameCharPreset> = listOf(
        NameCharPreset(PRESET_ANY_FLAG, "🇺🇸 🇨🇳 🇯🇵 🇺🇦 🏳️‍🌈 🏳️‍⚧️"),
        NameCharPreset(PRESET_LGBTQ, "🏳️‍🌈 🏳️‍⚧️ ⚧️ ⚢ ⚣ ⚥ ⚲ 🩷💜💙"),
        NameCharPreset(PRESET_FANCY_FONT, "𝐀𝐥𝐢𝐜𝐞 𝔸𝕝𝕚𝕔𝕖 𝕏 𝓐𝓵𝓲𝓬𝓮"),
        NameCharPreset(PRESET_ENCLOSED, "Ⓐ Ⓑ ① 🅰 🅧 ㊙️"),
        NameCharPreset(PRESET_ZALGO, "A̸̡̪l̵i̶c̷e"),
        NameCharPreset(PRESET_INVISIBLE, "ZWSP · RLO · ㅤ"),
        NameCharPreset(PRESET_DECORATIVE, "★ ✦ ❖ ♠ ✞ ꧁꧂"),
    )

    val presetIds: Set<String> = presets.map { it.id }.toSet()

    private val lgbtqFlagSequences: List<String> = listOf(
        "🏳️‍🌈", "🏳️‍⚧️",
        "🩷💜💙", "💖💜💙", "💗💜💙",
        "🩷💛🩵", "🩷💛💙", "💖💛💙", "🩷🟨🟦",
        "❤️🧡🤍🩷💜", "❤️🧡🤍💖💜", "🧡🤍🩷", "🧡🤍💗", "🟥🟧⬜🩷🟪",
        "🩵🩷🤍", "💙🩷🤍", "🩵🩷🤍🩷🩵", "💙🩷🤍🩷💙", "🩷🤍🩵", "💙🤍🩷", "🟦🩷⬜🩷🟦",
        "💛🤍💜🖤", "🟨⬜🟪⬛",
        "🖤🩶🤍💜", "🖤🤍💜", "⬛⬜🟪",
        "💚🤍🩶🖤", "🟩⬜⬛",
        "💚🤍💜", "🟩⬜🟪",
        "💚🤍🩵💙", "💚🩵💙",
        "💛💜", "🟡🟣",
        "🩷🟪🟦",
        "🩷🤍💜🖤💙", "🟥🟧🟨🟩🟦🟪",
    ).map { normalizeForSymbolMatch(it) }

    val categories: List<SymbolCategory> = listOf(
        SymbolCategory(
            id = "lgbtq_identity",
            items = listOf(
                SymbolEntry("🏳️‍🌈", "彩虹旗", "彩虹旗", "Pride flag", "pride lgbt lgbtq rainbow"),
                SymbolEntry("🏳️‍⚧️", "跨性别旗", "跨性別旗", "Transgender flag", "transgender trans lgbtq 药娘 mtf hrt"),
                SymbolEntry("🌈", "彩虹", "彩虹", "Rainbow", "rainbow pride"),
                SymbolEntry("⚧️", "跨性别符号", "跨性別符號", "Transgender symbol", "transgender trans 药娘 mtf hrt"),
                SymbolEntry("⚢", "双女符号", "雙女符號", "Doubled female sign", "lesbian woman"),
                SymbolEntry("⚣", "双男符号", "雙男符號", "Doubled male sign", "gay man"),
                SymbolEntry("⚤", "男女交扣符号", "男女交扣符號", "Interlocked female and male sign", "heterosexual gender"),
                SymbolEntry("⚥", "男女组合符号", "男女組合符號", "Male and female sign", "intersex androgynous"),
                SymbolEntry("⚦", "斜线男性符号", "斜線男性符號", "Male with stroke sign", "transgender gender"),
                SymbolEntry("⚨", "竖线男性符号", "豎線男性符號", "Vertical male with stroke sign", "gender"),
                SymbolEntry("⚩", "横线男性符号", "橫線男性符號", "Horizontal male with stroke sign", "gender"),
                SymbolEntry("⚲", "中性符号", "中性符號", "Neuter", "neuter nonbinary gender"),
                SymbolEntry("♀️", "女性符号", "女性符號", "Female sign", "female venus woman"),
                SymbolEntry("♂️", "男性符号", "男性符號", "Male sign", "male mars man"),
                SymbolEntry("☿", "水星符号", "水星符號", "Mercury sign", "mercury gender"),
                SymbolEntry("🍬", "糖果（HRT 标识）", "糖果（HRT 標識）", "Candy (HRT marker)", "candy sugar 药娘 吃糖 mtf hrt 跨性别"),
                SymbolEntry("🍭", "棒棒糖（HRT 标识）", "棒棒糖（HRT 標識）", "Lollipop (HRT marker)", "lollipop 药娘 吃糖 mtf hrt"),
                SymbolEntry("🦈", "鲨鱼（Blåhaj 标识）", "鯊魚（Blåhaj 標識）", "Shark (Blåhaj trans marker)", "shark blahaj 宜家鲨鱼 药娘 跨性别 trans mtf"),
                SymbolEntry("🍥", "鱼板漩涡", "魚板漩渦", "Fish cake with swirl", "fish cake swirl 药娘 二次元"),
                SymbolEntry("🩷💜💙", "双性恋旗色心", "雙性戀旗色心", "Bisexual pride hearts", "bi bisexual pride"),
                SymbolEntry("💖💜💙", "双性恋闪心", "雙性戀閃心", "Bisexual sparkling hearts", "bi bisexual pride"),
                SymbolEntry("💗💜💙", "双性恋渐心", "雙性戀漸心", "Bisexual growing hearts", "bi bisexual pride"),
                SymbolEntry("🩷🟪🟦", "双性恋方块旗", "雙性戀方塊旗", "Bisexual pride squares", "bi bisexual pride"),
                SymbolEntry("🩷💛🩵", "泛性恋旗色心", "泛性戀旗色心", "Pansexual pride hearts", "pan pansexual pride"),
                SymbolEntry("🩷💛💙", "泛性恋心", "泛性戀心", "Pansexual hearts", "pan pansexual pride"),
                SymbolEntry("💖💛💙", "泛性恋闪心", "泛性戀閃心", "Pansexual sparkling hearts", "pan pansexual pride"),
                SymbolEntry("🩷🟨🟦", "泛性恋方块旗", "泛性戀方塊旗", "Pansexual pride squares", "pan pansexual pride"),
                SymbolEntry("❤️🧡🤍🩷💜", "女同性恋旗色心", "女同性戀旗色心", "Lesbian pride hearts", "lesbian pride"),
                SymbolEntry("❤️🧡🤍💖💜", "女同性恋闪心", "女同性戀閃心", "Lesbian pride variant hearts", "lesbian pride"),
                SymbolEntry("🧡🤍🩷", "女同性恋三色心", "女同性戀三色心", "Lesbian tri-color hearts", "lesbian pride"),
                SymbolEntry("🧡🤍💗", "女同性恋粉橙心", "女同性戀粉橙心", "Lesbian tri-color variant hearts", "lesbian pride"),
                SymbolEntry("🟥🟧⬜🩷🟪", "女同性恋方块旗", "女同性戀方塊旗", "Lesbian pride squares", "lesbian pride"),
                SymbolEntry("🩵🩷🤍", "跨性别旗色心", "跨性別旗色心", "Transgender pride hearts", "transgender trans pride 药娘 mtf"),
                SymbolEntry("💙🩷🤍", "跨性别三色心", "跨性別三色心", "Transgender tri-color hearts", "transgender trans pride 药娘 mtf"),
                SymbolEntry("🩵🩷🤍🩷🩵", "跨性别五心旗", "跨性別五心旗", "Transgender five-heart pride", "transgender trans pride 药娘 mtf"),
                SymbolEntry("💙🩷🤍🩷💙", "跨性别五心蓝旗", "跨性別五心藍旗", "Transgender blue five-heart pride", "transgender trans pride 药娘 mtf"),
                SymbolEntry("🩷🤍🩵", "跨性别粉白蓝心", "跨性別粉白藍心", "Transgender reversed tri-color hearts", "transgender trans pride"),
                SymbolEntry("💙🤍🩷", "跨性别蓝白粉心", "跨性別藍白粉心", "Transgender blue-white-pink hearts", "transgender trans pride"),
                SymbolEntry("🟦🩷⬜🩷🟦", "跨性别方块旗", "跨性別方塊旗", "Transgender pride squares", "transgender trans pride 药娘 mtf"),
                SymbolEntry("💛🤍💜🖤", "非二元旗色心", "非二元旗色心", "Non-binary pride hearts", "nonbinary enby nb pride"),
                SymbolEntry("🟨⬜🟪⬛", "非二元方块旗", "非二元方塊旗", "Non-binary pride squares", "nonbinary enby nb pride"),
                SymbolEntry("🖤🩶🤍💜", "无性恋旗色心", "無性戀旗色心", "Asexual pride hearts", "ace asexual pride"),
                SymbolEntry("🖤🤍💜", "无性恋三色心", "無性戀三色心", "Asexual tri-color hearts", "ace asexual pride"),
                SymbolEntry("⬛⬜🟪", "无性恋方块旗", "無性戀方塊旗", "Asexual pride squares", "ace asexual pride"),
                SymbolEntry("💚🤍🩶🖤", "无浪漫倾向旗色心", "無浪漫傾向旗色心", "Aromantic pride hearts", "aro aromantic pride"),
                SymbolEntry("🟩⬜⬛", "无浪漫倾向方块旗", "無浪漫傾向方塊旗", "Aromantic pride squares", "aro aromantic pride"),
                SymbolEntry("💚🤍💜", "性别酷儿旗色心", "性別酷兒旗色心", "Genderqueer pride hearts", "genderqueer pride"),
                SymbolEntry("🟩⬜🟪", "性别酷儿方块旗", "性別酷兒方塊旗", "Genderqueer pride squares", "genderqueer pride"),
                SymbolEntry("💚🤍🩵💙", "男同性恋四色心", "男同性戀四色心", "MLM pride hearts", "mlm gay pride"),
                SymbolEntry("💚🩵💙", "男同性恋三色心", "男同性戀三色心", "MLM tri-color hearts", "mlm gay pride"),
                SymbolEntry("💛💜", "双性人旗色心", "雙性人旗色心", "Intersex pride hearts", "intersex pride"),
                SymbolEntry("🟡🟣", "双性人旗色圆", "雙性人旗色圓", "Intersex pride circles", "intersex pride"),
                SymbolEntry("🩷🤍💜🖤💙", "流动性别旗色心", "流動性別旗色心", "Genderfluid pride hearts", "genderfluid pride"),
                SymbolEntry("🟥🟧🟨🟩🟦🟪", "彩虹方块旗", "彩虹方塊旗", "Rainbow pride squares", "pride lgbt rainbow"),
                SymbolEntry("LGBTQ", "LGBTQ", "LGBTQ", "LGBTQ", "lgbtq pride"),
                SymbolEntry("LGBT", "LGBT", "LGBT", "LGBT", "lgbt pride"),
                SymbolEntry("MtF", "MtF（男跨女）", "MtF（男跨女）", "MtF", "mtf trans 药娘 跨性别"),
                SymbolEntry("FtM", "FtM（女跨男）", "FtM（女跨男）", "FtM", "ftm trans 跨性别"),
                SymbolEntry("HRT", "HRT（激素替代疗法）", "HRT（荷爾蒙替代療法）", "HRT", "hrt 药娘 吃糖 跨性别"),
                SymbolEntry("药娘", "药娘", "藥娘", "药娘 (Chinese MtF)", "药娘 mtf hrt 跨性别 吃糖"),
                SymbolEntry("吃糖", "吃糖（HRT 用语）", "吃糖（HRT 用語）", "吃糖 (HRT term)", "吃糖 药娘 hrt mtf"),
                SymbolEntry("跨性别", "跨性别", "跨性別", "跨性别 (Transgender)", "跨性别 trans transgender 药娘"),
                SymbolEntry("男娘", "男娘", "男娘", "男娘 (Femboy)", "男娘 femboy 伪娘"),
                SymbolEntry("伪娘", "伪娘", "偽娘", "伪娘 (Crossdress)", "伪娘 crossdress 男娘"),
                SymbolEntry("女装", "女装", "女裝", "女装 (Crossdress)", "女装 crossdress 伪娘"),
                SymbolEntry("femboy", "Femboy", "Femboy", "Femboy", "femboy 男娘"),
                SymbolEntry("transgender", "Transgender", "Transgender", "Transgender", "transgender trans 跨性别"),
                SymbolEntry("nonbinary", "Non-binary", "Non-binary", "Non-binary", "nonbinary nb 非二元"),
                SymbolEntry("enby", "Enby", "Enby", "Enby", "enby nonbinary 非二元"),
                SymbolEntry("queer", "Queer", "Queer", "Queer", "queer 酷儿"),
                SymbolEntry("she/her", "she/her", "she/her", "she/her", "pronoun pronouns"),
                SymbolEntry("he/him", "he/him", "he/him", "he/him", "pronoun pronouns"),
                SymbolEntry("they/them", "they/them", "they/them", "they/them", "pronoun pronouns nonbinary"),
                SymbolEntry("she/they", "she/they", "she/they", "she/they", "pronoun pronouns"),
                SymbolEntry("he/they", "he/they", "he/they", "he/they", "pronoun pronouns"),
                SymbolEntry("xe/xem", "xe/xem", "xe/xem", "xe/xem", "neopronoun pronouns"),
                SymbolEntry("ze/zir", "ze/zir", "ze/zir", "ze/zir", "neopronoun pronouns"),
                SymbolEntry("any/all", "any/all", "any/all", "any/all", "pronoun pronouns"),
                SymbolEntry("it/its", "it/its", "it/its", "it/its", "pronoun pronouns"),
            ),
        ),
        SymbolCategory(
            id = "community_identity",
            items = listOf(
                SymbolEntry("ΘΔ", "Theta-Delta 符号", "Theta-Delta 符號", "Theta-Delta symbol", "therian furry"),
                SymbolEntry("θΔ", "小写 Theta-Delta", "小寫 Theta-Delta", "Lowercase Theta-Delta", "therian furry"),
                SymbolEntry("♾️", "神经多样性无限符号", "神經多樣性無限符號", "Neurodiversity infinity", "neurodivergent autism infinity"),
                SymbolEntry("🧩", "拼图标志", "拼圖標誌", "Puzzle piece", "puzzle autism"),
                SymbolEntry("🎗️", "意识丝带", "意識絲帶", "Awareness ribbon", "ribbon awareness"),
                SymbolEntry("🐾", "爪印", "爪印", "Paw prints", "furry paw"),
                SymbolEntry("🎀", "蝴蝶结", "蝴蝶結", "Ribbon bow", "bow coquette"),
                SymbolEntry("🩹", "创可贴", "OK繃", "Adhesive bandage", "bandage"),
                SymbolEntry("⛓️", "锁链", "鎖鏈", "Chains", "chains alt"),
                SymbolEntry("🖤", "黑心", "黑心", "Black heart", "black heart alt goth"),
                SymbolEntry("🦇", "蝙蝠", "蝙蝠", "Bat", "bat goth"),
                SymbolEntry("🥀", "枯萎玫瑰", "枯萎玫瑰", "Wilted flower", "wilted rose"),
                SymbolEntry("🦋", "蝴蝶", "蝴蝶", "Butterfly", "butterfly"),
                SymbolEntry("🪐", "带环行星", "帶環行星", "Ringed planet", "planet space"),
                SymbolEntry("🔮", "水晶球", "水晶球", "Crystal ball", "crystal ball"),
                SymbolEntry("🌙", "新月", "新月", "Crescent moon", "moon"),
                SymbolEntry("🍄", "蘑菇", "蘑菇", "Mushroom", "mushroom cottagecore"),
                SymbolEntry("🌿", "草叶", "草葉", "Herb", "herb vegan"),
                SymbolEntry("🌱", "幼苗", "幼苗", "Seedling", "seedling vegan"),
                SymbolEntry("🎭", "戏剧面具", "戲劇面具", "Performing arts", "theater drama"),
                SymbolEntry("🧸", "泰迪熊", "泰迪熊", "Teddy bear", "teddy"),
                SymbolEntry("🔪", "刀具", "刀具", "Kitchen knife", "knife"),
                SymbolEntry("🩸", "血滴", "血滴", "Drop of blood", "blood"),
                SymbolEntry("💊", "胶囊（药物标识）", "膠囊（藥物標識）", "Pill", "pill 药娘 吃糖 hrt mtf"),
                SymbolEntry("💉", "注射器（HRT 标识）", "注射器（HRT 標識）", "Syringe", "syringe vaccine 药娘 hrt mtf"),
                SymbolEntry("😷", "医用口罩", "醫用口罩", "Face with medical mask", "mask covid"),
                SymbolEntry("🪽", "翅膀", "翅膀", "Wing", "wing angel"),
                SymbolEntry("👼", "小天使", "小天使", "Baby angel", "angel"),
                SymbolEntry("🪦", "墓碑", "墓碑", "Headstone", "grave goth"),
                SymbolEntry("⚰️", "棺材", "棺材", "Coffin", "coffin goth"),
                SymbolEntry("🕸️", "蜘蛛网", "蜘蛛網", "Spider web", "web goth"),
                SymbolEntry("🕷️", "蜘蛛", "蜘蛛", "Spider", "spider goth"),
                SymbolEntry("🧷", "安全别针", "安全別針", "Safety pin", "safety pin punk"),
                SymbolEntry("🪒", "剃须刀", "刮鬍刀", "Razor", "razor"),
                SymbolEntry("✂️", "剪刀", "剪刀", "Scissors", "scissors"),
                SymbolEntry("🫀", "解剖心脏", "解剖心臟", "Anatomical heart", "heart"),
                SymbolEntry("🧠", "大脑", "大腦", "Brain", "brain"),
                SymbolEntry("🌸", "樱花", "櫻花", "Cherry blossom", "sakura blossom"),
                SymbolEntry("🌷", "郁金香", "鬱金香", "Tulip", "tulip"),
                SymbolEntry("🍓", "草莓", "草莓", "Strawberry", "strawberry"),
                SymbolEntry("🧁", "纸杯蛋糕", "紙杯蛋糕", "Cupcake", "cupcake"),
                SymbolEntry("🫧", "气泡", "氣泡", "Bubbles", "bubbles"),
                SymbolEntry("🐺", "狼", "狼", "Wolf", "wolf furry therian"),
                SymbolEntry("🦊", "狐狸", "狐狸", "Fox", "fox furry"),
                SymbolEntry("🐱", "猫", "貓", "Cat face", "cat furry"),
                SymbolEntry("🐶", "狗", "狗", "Dog face", "dog furry"),
                SymbolEntry("🐰", "兔子", "兔子", "Rabbit face", "rabbit bunny"),
                SymbolEntry("🦄", "独角兽", "獨角獸", "Unicorn", "unicorn"),
                SymbolEntry("🐉", "龙", "龍", "Dragon", "dragon"),
                SymbolEntry("𐙚", "线性文字蝴蝶结", "線性文字蝴蝶結", "Linear A ribbon bow", "bow coquette"),
                SymbolEntry("♰", "西叙利亚十字", "西敘利亞十字", "West Syriac cross", "cross goth"),
                SymbolEntry("♱", "东叙利亚十字", "東敘利亞十字", "East Syriac cross", "cross goth"),
                SymbolEntry("⛧", "倒五芒星", "倒五芒星", "Inverted pentagram", "pentagram occult"),
                SymbolEntry("⛤", "五芒星", "五芒星", "Pentagram", "pentagram"),
                SymbolEntry("☾", "下弦月符号", "下弦月符號", "Last quarter moon", "moon"),
                SymbolEntry("☽", "上弦月符号", "上弦月符號", "First quarter moon", "moon"),
                SymbolEntry("☼", "太阳符号", "太陽符號", "White sun with rays", "sun"),
                SymbolEntry("ෆ", "心形饰符", "心形飾符", "Heart ornament", "heart decorative"),
                SymbolEntry("꒰", "圆弧左括符", "圓弧左括符", "Ornamental left bracket", "bracket decorative"),
                SymbolEntry("꒱", "圆弧右括符", "圓弧右括符", "Ornamental right bracket", "bracket decorative"),
                SymbolEntry("୨", "翼饰左符", "翼飾左符", "Winged left ornament", "bracket decorative"),
                SymbolEntry("୧", "翼饰右符", "翼飾右符", "Winged right ornament", "bracket decorative"),
                SymbolEntry("♈", "白羊座", "牡羊座", "Aries", "zodiac astrology"),
                SymbolEntry("♉", "金牛座", "金牛座", "Taurus", "zodiac astrology"),
                SymbolEntry("♊", "双子座", "雙子座", "Gemini", "zodiac astrology"),
                SymbolEntry("♋", "巨蟹座", "巨蟹座", "Cancer", "zodiac astrology"),
                SymbolEntry("♌", "狮子座", "獅子座", "Leo", "zodiac astrology"),
                SymbolEntry("♍", "处女座", "處女座", "Virgo", "zodiac astrology"),
                SymbolEntry("♎", "天秤座", "天秤座", "Libra", "zodiac astrology"),
                SymbolEntry("♏", "天蝎座", "天蠍座", "Scorpio", "zodiac astrology"),
                SymbolEntry("♐", "射手座", "射手座", "Sagittarius", "zodiac astrology"),
                SymbolEntry("♑", "摩羯座", "摩羯座", "Capricorn", "zodiac astrology"),
                SymbolEntry("♒", "水瓶座", "水瓶座", "Aquarius", "zodiac astrology"),
                SymbolEntry("♓", "双鱼座", "雙魚座", "Pisces", "zodiac astrology"),
                SymbolEntry("18+", "18+", "18+", "18+", "nsfw adult"),
                SymbolEntry("NSFW", "NSFW", "NSFW", "NSFW", "nsfw adult"),
                SymbolEntry("DNI", "DNI", "DNI", "DNI", "do not interact"),
                SymbolEntry("BYF", "BYF", "BYF", "BYF", "before you follow"),
                SymbolEntry("MDNI", "MDNI", "MDNI", "MDNI", "minors do not interact"),
                SymbolEntry("ACAB", "ACAB", "ACAB", "ACAB", "acab"),
                SymbolEntry("BLM", "BLM", "BLM", "BLM", "blm"),
                SymbolEntry("MAGA", "MAGA", "MAGA", "MAGA", "maga"),
                SymbolEntry("FBR", "FBR", "FBR", "FBR", "fbr follow back"),
                SymbolEntry("地雷系", "地雷系", "地雷系", "Jirai-kei", "地雷系 jirai"),
                SymbolEntry("病娇", "病娇", "病嬌", "Yandere", "病娇 yandere"),
                SymbolEntry("抑郁", "抑郁", "抑鬱", "Depression", "抑郁"),
                SymbolEntry("双相", "双相", "雙相", "Bipolar", "双相"),
                SymbolEntry("BPD", "BPD", "BPD", "BPD", "bpd"),
                SymbolEntry("ADHD", "ADHD", "ADHD", "ADHD", "adhd"),
                SymbolEntry("ASD", "ASD", "ASD", "ASD", "asd autism"),
                SymbolEntry("DID", "DID", "DID", "DID", "did plural"),
                SymbolEntry("OCD", "OCD", "OCD", "OCD", "ocd"),
                SymbolEntry("PTSD", "PTSD", "PTSD", "PTSD", "ptsd"),
                SymbolEntry("BDSM", "BDSM", "BDSM", "BDSM", "bdsm nsfw"),
                SymbolEntry("therian", "therian", "therian", "therian", "therian"),
                SymbolEntry("plural", "plural", "plural", "plural", "plural system"),
                SymbolEntry("扩列", "扩列", "擴列", "扩列 (Friend-making)", "扩列"),
                SymbolEntry("互粉", "互粉", "互粉", "互粉 (Follow back)", "互粉 fbr"),
                SymbolEntry("互关", "互关", "互關", "互关 (Mutual follow)", "互关 fbr"),
                SymbolEntry("福利姬", "福利姬", "福利姬", "福利姬", "福利姬 nsfw"),
                SymbolEntry("INFP", "INFP", "INFP", "INFP", "mbti"),
                SymbolEntry("INTJ", "INTJ", "INTJ", "INTJ", "mbti"),
                SymbolEntry("ENFP", "ENFP", "ENFP", "ENFP", "mbti"),
                SymbolEntry("ENTP", "ENTP", "ENTP", "ENTP", "mbti"),
                SymbolEntry("INFJ", "INFJ", "INFJ", "INFJ", "mbti"),
                SymbolEntry("INTP", "INTP", "INTP", "INTP", "mbti"),
                SymbolEntry("ISFP", "ISFP", "ISFP", "ISFP", "mbti"),
                SymbolEntry("ISTP", "ISTP", "ISTP", "ISTP", "mbti"),
                SymbolEntry("ENFJ", "ENFJ", "ENFJ", "ENFJ", "mbti"),
                SymbolEntry("ENTJ", "ENTJ", "ENTJ", "ENTJ", "mbti"),
                SymbolEntry("ISFJ", "ISFJ", "ISFJ", "ISFJ", "mbti"),
                SymbolEntry("ISTJ", "ISTJ", "ISTJ", "ISTJ", "mbti"),
                SymbolEntry("ESFP", "ESFP", "ESFP", "ESFP", "mbti"),
                SymbolEntry("ESTP", "ESTP", "ESTP", "ESTP", "mbti"),
                SymbolEntry("ESFJ", "ESFJ", "ESFJ", "ESFJ", "mbti"),
                SymbolEntry("ESTJ", "ESTJ", "ESTJ", "ESTJ", "mbti"),
                SymbolEntry("furry", "furry", "furry", "furry", "furry"),
                SymbolEntry("vegan", "vegan", "vegan", "vegan", "vegan"),
            ),
        ),
        SymbolCategory(
            id = "flags_special",
            items = listOf(
                SymbolEntry("🏴‍☠️", "海盗旗", "海盜旗", "Pirate flag", "pirate"),
                SymbolEntry("🏳️", "白旗", "白旗", "White flag", "white flag"),
                SymbolEntry("🏴", "黑旗", "黑旗", "Black flag", "black flag"),
                SymbolEntry("🚩", "三角旗", "三角旗", "Triangular flag", "red flag triangular"),
                SymbolEntry("🏁", "方格旗", "方格旗", "Chequered flag", "checkered racing"),
                SymbolEntry("🎌", "交叉旗", "交叉旗", "Crossed flags", "crossed flags"),
                SymbolEntry("⚐", "白旗符号", "白旗符號", "White flag symbol", "white flag"),
                SymbolEntry("⚑", "黑旗符号", "黑旗符號", "Black flag symbol", "black flag"),
                SymbolEntry("🏴󠁧󠁢󠁥󠁮󠁧󠁿", "英格兰旗", "英格蘭旗", "England", "england"),
                SymbolEntry("🏴󠁧󠁢󠁳󠁣󠁴󠁿", "苏格兰旗", "蘇格蘭旗", "Scotland", "scotland"),
                SymbolEntry("🏴󠁧󠁢󠁷󠁬󠁳󠁿", "威尔士旗", "威爾斯旗", "Wales", "wales"),
            ),
        ),
        SymbolCategory(
            id = "flags_regions",
            items = listOf(
                SymbolEntry("🇺🇸", "美国", "美國", "United States", "usa america us"),
                SymbolEntry("🇨🇳", "中国", "中國", "China", "cn china prc"),
                SymbolEntry("🇹🇼", "台湾", "台灣", "Taiwan", "tw taiwan"),
                SymbolEntry("🇭🇰", "香港", "香港", "Hong Kong", "hk hong kong"),
                SymbolEntry("🇲🇴", "澳门", "澳門", "Macau", "mo macau"),
                SymbolEntry("🇯🇵", "日本", "日本", "Japan", "jp japan"),
                SymbolEntry("🇰🇷", "韩国", "韓國", "South Korea", "kr korea"),
                SymbolEntry("🇺🇦", "乌克兰", "烏克蘭", "Ukraine", "ua ukraine"),
                SymbolEntry("🇷🇺", "俄罗斯", "俄羅斯", "Russia", "ru russia"),
                SymbolEntry("🇮🇱", "以色列", "以色列", "Israel", "il israel"),
                SymbolEntry("🇵🇸", "巴勒斯坦", "巴勒斯坦", "Palestine", "ps palestine"),
                SymbolEntry("🇬🇧", "英国", "英國", "United Kingdom", "gb uk britain"),
                SymbolEntry("🇫🇷", "法国", "法國", "France", "fr france"),
                SymbolEntry("🇩🇪", "德国", "德國", "Germany", "de germany"),
                SymbolEntry("🇨🇦", "加拿大", "加拿大", "Canada", "ca canada"),
                SymbolEntry("🇦🇺", "澳大利亚", "澳洲", "Australia", "au australia"),
                SymbolEntry("🇮🇳", "印度", "印度", "India", "in india"),
                SymbolEntry("🇧🇷", "巴西", "巴西", "Brazil", "br brazil"),
                SymbolEntry("🇪🇺", "欧盟", "歐盟", "European Union", "eu europe"),
                SymbolEntry("🇺🇳", "联合国", "聯合國", "United Nations", "un united nations"),
                SymbolEntry("🇹🇷", "土耳其", "土耳其", "Türkiye", "tr turkey turkiye"),
                SymbolEntry("🇮🇷", "伊朗", "伊朗", "Iran", "ir iran"),
                SymbolEntry("🇰🇵", "朝鲜", "北韓", "North Korea", "kp north korea"),
                SymbolEntry("🇻🇳", "越南", "越南", "Vietnam", "vn vietnam"),
                SymbolEntry("🇹🇭", "泰国", "泰國", "Thailand", "th thailand"),
                SymbolEntry("🇸🇬", "新加坡", "新加坡", "Singapore", "sg singapore"),
                SymbolEntry("🇲🇾", "马来西亚", "馬來西亞", "Malaysia", "my malaysia"),
                SymbolEntry("🇵🇭", "菲律宾", "菲律賓", "Philippines", "ph philippines"),
                SymbolEntry("🇮🇩", "印度尼西亚", "印尼", "Indonesia", "id indonesia"),
                SymbolEntry("🇲🇽", "墨西哥", "墨西哥", "Mexico", "mx mexico"),
                SymbolEntry("🇪🇸", "西班牙", "西班牙", "Spain", "es spain"),
                SymbolEntry("🇮🇹", "意大利", "義大利", "Italy", "it italy"),
                SymbolEntry("🇵🇱", "波兰", "波蘭", "Poland", "pl poland"),
                SymbolEntry("🇳🇱", "荷兰", "荷蘭", "Netherlands", "nl netherlands"),
                SymbolEntry("🇸🇪", "瑞典", "瑞典", "Sweden", "se sweden"),
                SymbolEntry("🇨🇭", "瑞士", "瑞士", "Switzerland", "ch switzerland"),
                SymbolEntry("🇦🇷", "阿根廷", "阿根廷", "Argentina", "ar argentina"),
                SymbolEntry("🇿🇦", "南非", "南非", "South Africa", "za south africa"),
                SymbolEntry("🇸🇦", "沙特阿拉伯", "沙烏地阿拉伯", "Saudi Arabia", "sa saudi"),
                SymbolEntry("🇦🇪", "阿联酋", "阿聯酋", "United Arab Emirates", "ae uae"),
                SymbolEntry("🇵🇰", "巴基斯坦", "巴基斯坦", "Pakistan", "pk pakistan"),
                SymbolEntry("🇳🇬", "尼日利亚", "奈及利亞", "Nigeria", "ng nigeria"),
                SymbolEntry("🇳🇿", "新西兰", "紐西蘭", "New Zealand", "nz new zealand"),
                SymbolEntry("🇮🇪", "爱尔兰", "愛爾蘭", "Ireland", "ie ireland"),
                SymbolEntry("🇧🇪", "比利时", "比利時", "Belgium", "be belgium"),
                SymbolEntry("🇦🇹", "奥地利", "奧地利", "Austria", "at austria"),
                SymbolEntry("🇳🇴", "挪威", "挪威", "Norway", "no norway"),
                SymbolEntry("🇩🇰", "丹麦", "丹麥", "Denmark", "dk denmark"),
                SymbolEntry("🇫🇮", "芬兰", "芬蘭", "Finland", "fi finland"),
                SymbolEntry("🇵🇹", "葡萄牙", "葡萄牙", "Portugal", "pt portugal"),
                SymbolEntry("🇬🇷", "希腊", "希臘", "Greece", "gr greece"),
                SymbolEntry("🇨🇿", "捷克", "捷克", "Czechia", "cz czechia czech"),
                SymbolEntry("🇭🇺", "匈牙利", "匈牙利", "Hungary", "hu hungary"),
                SymbolEntry("🇷🇴", "罗马尼亚", "羅馬尼亞", "Romania", "ro romania"),
                SymbolEntry("🇧🇾", "白俄罗斯", "白俄羅斯", "Belarus", "by belarus"),
                SymbolEntry("🇬🇪", "格鲁吉亚", "喬治亞", "Georgia", "ge georgia"),
                SymbolEntry("🇦🇲", "亚美尼亚", "亞美尼亞", "Armenia", "am armenia"),
                SymbolEntry("🇨🇱", "智利", "智利", "Chile", "cl chile"),
                SymbolEntry("🇨🇴", "哥伦比亚", "哥倫比亞", "Colombia", "co colombia"),
                SymbolEntry("🇵🇪", "秘鲁", "秘魯", "Peru", "pe peru"),
                SymbolEntry("🇻🇪", "委内瑞拉", "委內瑞拉", "Venezuela", "ve venezuela"),
                SymbolEntry("🇨🇺", "古巴", "古巴", "Cuba", "cu cuba"),
                SymbolEntry("🇸🇾", "叙利亚", "敘利亞", "Syria", "sy syria"),
                SymbolEntry("🇮🇶", "伊拉克", "伊拉克", "Iraq", "iq iraq"),
                SymbolEntry("🇱🇧", "黎巴嫩", "黎巴嫩", "Lebanon", "lb lebanon"),
                SymbolEntry("🇯🇴", "约旦", "約旦", "Jordan", "jo jordan"),
                SymbolEntry("🇰🇪", "肯尼亚", "肯亞", "Kenya", "ke kenya"),
                SymbolEntry("🇪🇬", "埃及", "埃及", "Egypt", "eg egypt"),
                SymbolEntry("🇲🇦", "摩洛哥", "摩洛哥", "Morocco", "ma morocco"),
                SymbolEntry("🇺🇿", "乌兹别克斯坦", "烏茲別克", "Uzbekistan", "uz uzbekistan"),
                SymbolEntry("🇰🇿", "哈萨克斯坦", "哈薩克", "Kazakhstan", "kz kazakhstan"),
                SymbolEntry("🇲🇳", "蒙古", "蒙古", "Mongolia", "mn mongolia"),
                SymbolEntry("🇲🇲", "缅甸", "緬甸", "Myanmar", "mm myanmar"),
                SymbolEntry("🇰🇭", "柬埔寨", "柬埔寨", "Cambodia", "kh cambodia"),
                SymbolEntry("🇱🇰", "斯里兰卡", "斯里蘭卡", "Sri Lanka", "lk sri lanka"),
                SymbolEntry("🇳🇵", "尼泊尔", "尼泊爾", "Nepal", "np nepal"),
                SymbolEntry("🇧🇩", "孟加拉国", "孟加拉", "Bangladesh", "bd bangladesh"),
            ),
        ),
        SymbolCategory(
            id = "signs_ideology",
            items = listOf(
                SymbolEntry("🍉", "西瓜", "西瓜", "Watermelon", "watermelon"),
                SymbolEntry("🌻", "向日葵", "向日葵", "Sunflower", "sunflower"),
                SymbolEntry("🔻", "红色倒三角", "紅色倒三角", "Red triangle pointed down", "triangle"),
                SymbolEntry("🔺", "红色正三角", "紅色正三角", "Red triangle pointed up", "triangle"),
                SymbolEntry("🌹", "红玫瑰", "紅玫瑰", "Rose", "rose"),
                SymbolEntry("🕊️", "和平鸽", "和平鴿", "Dove", "dove peace"),
                SymbolEntry("✊", "举起的拳头", "舉起的拳頭", "Raised fist", "fist"),
                SymbolEntry("☭", "锤子与镰刀", "錘子與鐮刀", "Hammer and sickle", "hammer sickle"),
                SymbolEntry("✡️", "大卫星", "大衛之星", "Star of David", "star david"),
                SymbolEntry("☪️", "星月标志", "星月標誌", "Star and crescent", "crescent islam"),
                SymbolEntry("✝️", "拉丁十字", "拉丁十字", "Latin cross", "cross christian"),
                SymbolEntry("☦️", "东正教十字", "東正教十字", "Orthodox cross", "orthodox cross"),
                SymbolEntry("☸️", "法轮", "法輪", "Wheel of Dharma", "dharma wheel"),
                SymbolEntry("🕉️", "唵", "唵", "Om", "om hindu"),
                SymbolEntry("☯️", "太极", "太極", "Yin yang", "yin yang"),
                SymbolEntry("卍", "左旋卐字符", "左旋卐字元", "Left-facing svastika", "manji"),
                SymbolEntry("卐", "右旋卐字符", "右旋卐字元", "Right-facing svastika", "swastika"),
                SymbolEntry("⚖️", "天平", "天平", "Balance scale", "scale justice"),
                SymbolEntry("☢️", "辐射警告", "輻射警告", "Radioactive", "radioactive nuclear"),
                SymbolEntry("☣️", "生物危害", "生物危害", "Biohazard", "biohazard"),
                SymbolEntry("⚠️", "警告标志", "警告標誌", "Warning", "warning alert"),
                SymbolEntry("🚫", "禁止标志", "禁止標誌", "Prohibited", "prohibited ban"),
                SymbolEntry("⛔", "禁止通行", "禁止通行", "No entry", "no entry"),
                SymbolEntry("Ⓐ", "圆圈 A（无政府主义标识）", "圓圈 A（無政府主義標識）", "Circled A (Anarchism)", "anarchy circled a"),
                SymbolEntry("☥", "安卡十字", "安卡十字", "Ankh", "ankh"),
                SymbolEntry("☧", "基督组合符", "基督組合符", "Chi Rho", "chi rho"),
                SymbolEntry("☨", "洛林十字", "洛林十字", "Cross of Lorraine", "lorraine cross"),
                SymbolEntry("☩", "耶路撒冷十字", "耶路撒冷十字", "Cross of Jerusalem", "jerusalem cross"),
                SymbolEntry("⚚", "双蛇杖", "雙蛇杖", "Staff of Hermes", "hermes caduceus"),
                SymbolEntry("⚕️", "医疗蛇杖", "醫療蛇杖", "Medical symbol", "medical rod aesculapius"),
                SymbolEntry("🏛️", "古典建筑", "古典建築", "Classical building", "classical building"),
                SymbolEntry("🗽", "自由女神像", "自由女神像", "Statue of Liberty", "liberty"),
                SymbolEntry("💛💙", "黄蓝双色心", "黃藍雙色心", "Yellow and blue hearts", "ukraine yellow blue"),
                SymbolEntry("💙🤍", "蓝白双色心", "藍白雙色心", "Blue and white hearts", "israel blue white"),
                SymbolEntry("❤️🖤💚", "红黑绿三色心", "紅黑綠三色心", "Red, black, and green hearts", "palestine pan-african"),
            ),
        ),
        SymbolCategory(
            id = "crypto_promo",
            items = listOf(
                SymbolEntry("₿", "比特币符号", "比特幣符號", "Bitcoin sign", "btc bitcoin crypto"),
                SymbolEntry("Ξ", "以太坊符号", "以太坊符號", "Ethereum sign", "eth ethereum"),
                SymbolEntry("🪙", "硬币", "硬幣", "Coin", "coin token"),
                SymbolEntry("💎", "宝石", "寶石", "Gem stone", "diamond gem"),
                SymbolEntry("🚀", "火箭", "火箭", "Rocket", "rocket moon"),
                SymbolEntry("📈", "上升趋势", "上升趨勢", "Chart increasing", "chart stonks"),
                SymbolEntry("💰", "钱袋", "錢袋", "Money bag", "money bag"),
                SymbolEntry("💸", "带翅钞票", "帶翅鈔票", "Money with wings", "money"),
                SymbolEntry("🔥", "火焰", "火焰", "Fire", "fire hot"),
                SymbolEntry("⚡", "高压电", "高壓電", "High voltage", "lightning"),
                SymbolEntry("👑", "皇冠", "皇冠", "Crown", "crown king vip"),
                SymbolEntry("✅", "选中按钮", "選中按鈕", "Check mark button", "check verified"),
                SymbolEntry("☑️", "复选框", "核取方塊", "Check box with check", "check box"),
                SymbolEntry("✔️", "对号", "對號", "Check mark", "check"),
                SymbolEntry("💯", "一百分", "一百分", "Hundred points", "100 hundred"),
                SymbolEntry(".eth", ".eth", ".eth", ".eth", "ens ethereum"),
                SymbolEntry(".sol", ".sol", ".sol", ".sol", "solana"),
                SymbolEntry(".btc", ".btc", ".btc", ".btc", "bitcoin"),
                SymbolEntry("🔞", "18岁以上限制", "18歲以上限制", "No one under eighteen", "18 nsfw adult"),
                SymbolEntry("💋", "唇印", "唇印", "Kiss mark", "kiss lips"),
                SymbolEntry("🍑", "桃子", "桃子", "Peach", "peach"),
                SymbolEntry("🍆", "茄子", "茄子", "Eggplant", "eggplant"),
                SymbolEntry("💦", "汗滴", "汗滴", "Sweat droplets", "water sweat"),
                SymbolEntry("🥵", "燥热脸", "燥熱臉", "Hot face", "hot face"),
                SymbolEntry("😈", "微笑恶魔", "微笑惡魔", "Smiling face with horns", "devil"),
                SymbolEntry("👅", "舌头", "舌頭", "Tongue", "tongue"),
                SymbolEntry("🍒", "樱桃", "櫻桃", "Cherries", "cherry"),
                SymbolEntry("❤️‍🔥", "燃烧的心", "燃燒的心", "Heart on fire", "heart fire"),
            ),
        ),
        SymbolCategory(
            id = "weird_decorative",
            items = listOf(
                SymbolEntry("𝕏", "双线体 X", "雙線體 X", "Mathematical double-struck X", "x twitter"),
                SymbolEntry("★", "实心星号", "實心星號", "Black star", "star"),
                SymbolEntry("☆", "空心星号", "空心星號", "White star", "star"),
                SymbolEntry("✦", "四角星", "四角星", "Black four-pointed star", "star sparkle"),
                SymbolEntry("✧", "空心四角星", "空心四角星", "White four-pointed star", "star"),
                SymbolEntry("✨", "闪光", "閃光", "Sparkles", "sparkles"),
                SymbolEntry("❖", "菱形花饰", "菱形花飾", "Black diamond minus white X", "diamond"),
                SymbolEntry("◆", "实心菱形", "實心菱形", "Black diamond", "diamond"),
                SymbolEntry("◇", "空心菱形", "空心菱形", "White diamond", "diamond"),
                SymbolEntry("●", "实心圆点", "實心圓點", "Black circle", "circle dot"),
                SymbolEntry("◎", "同心圆", "同心圓", "Bullseye", "circle"),
                SymbolEntry("▲", "实心上三角", "實心上三角", "Black up-pointing triangle", "triangle"),
                SymbolEntry("▼", "实心下三角", "實心下三角", "Black down-pointing triangle", "triangle"),
                SymbolEntry("♠", "黑桃", "黑桃", "Spade suit", "spade"),
                SymbolEntry("♣", "梅花", "梅花", "Club suit", "club"),
                SymbolEntry("♦", "方块", "方塊", "Diamond suit", "diamond"),
                SymbolEntry("♥", "红心", "紅心", "Heart suit", "heart"),
                SymbolEntry("♡", "空心心形", "空心心形", "White heart suit", "heart"),
                SymbolEntry("❥", "旋转心形", "旋轉心形", "Rotated heavy black heart bullet", "heart"),
                SymbolEntry("ღ", "格鲁吉亚花饰符", "喬治亞花飾符", "Georgian letter ghan", "heart decorative"),
                SymbolEntry("†", "剑标", "劍標", "Dagger", "dagger cross"),
                SymbolEntry("‡", "双剑标", "雙劍標", "Double dagger", "dagger"),
                SymbolEntry("✞", "阴影拉丁十字", "陰影拉丁十字", "Shadowed white Latin cross", "cross"),
                SymbolEntry("✟", "空心拉丁十字", "空心拉丁十字", "Outlined Latin cross", "cross"),
                SymbolEntry("✠", "马耳他十字", "馬爾他十字", "Maltese cross", "cross"),
                SymbolEntry("§", "分节符", "分節符", "Section sign", "section"),
                SymbolEntry("※", "参照标记", "參照標記", "Reference mark", "kome"),
                SymbolEntry("☠️", "骷髅与交叉骨", "骷髏與交叉骨", "Skull and crossbones", "skull"),
                SymbolEntry("💀", "骷髅头", "骷髏頭", "Skull", "skull"),
                SymbolEntry("🤡", "小丑脸", "小丑臉", "Clown face", "clown"),
                SymbolEntry("💩", "大便符号", "大便符號", "Pile of poo", "poop"),
                SymbolEntry("🐸", "青蛙", "青蛙", "Frog", "frog pepe"),
                SymbolEntry("👁️", "眼睛", "眼睛", "Eye", "eye"),
                SymbolEntry("🧿", "邪眼护身符", "邪眼護身符", "Nazar amulet", "evil eye"),
                SymbolEntry("⚜️", "鸢尾花徽", "鳶尾花徽", "Fleur-de-lis", "fleur"),
                SymbolEntry("🔱", "三叉戟徽", "三叉戟徽", "Trident emblem", "trident"),
                SymbolEntry("⚔️", "交叉双剑", "交叉雙劍", "Crossed swords", "swords"),
                SymbolEntry("™", "商标符号", "商標符號", "Trade mark sign", "tm"),
                SymbolEntry("®", "注册商标符号", "註冊商標符號", "Registered sign", "registered"),
                SymbolEntry("꧁", "爪哇左装饰符", "爪哇左裝飾符", "Javanese left rerenggan", "decorative bracket"),
                SymbolEntry("꧂", "爪哇右装饰符", "爪哇右裝飾符", "Javanese right rerenggan", "decorative bracket"),
                SymbolEntry("༺", "藏文左装饰符", "藏文左裝飾符", "Tibetan mark gigu", "decorative"),
                SymbolEntry("༻", "藏文右装饰符", "藏文右裝飾符", "Tibetan mark ang", "decorative"),
                SymbolEntry("【", "左实心方括号", "左實心方括號", "Left black lenticular bracket", "bracket"),
                SymbolEntry("】", "右实心方括号", "右實心方括號", "Right black lenticular bracket", "bracket"),
                SymbolEntry("『", "左双直角引号", "左雙直角引號", "Left white corner bracket", "bracket"),
                SymbolEntry("』", "右双直角引号", "右雙直角引號", "Right white corner bracket", "bracket"),
                SymbolEntry("ツ", "片假名 Tu", "片假名 Tu", "Katakana letter tu", "shrug tsu"),
                SymbolEntry("㊙️", "圆圈秘字", "圓圈秘字", "Circled ideograph secret", "secret"),
                SymbolEntry("㊗️", "圆圈祝字", "圓圈祝字", "Circled ideograph congratulation", "congratulations"),
            ),
        ),
    )

    val allTokens: Set<String> = categories.flatMap { it.items }.map { it.token }.toSet()

    /**
     * Strips ONLY Unicode variation selectors (U+FE0E, U+FE0F) so emoji variants match
     * consistently, while preserving ZWJ (U+200D), Regional Indicators, tag characters,
     * and invisible format characters needed for dictionary and preset matching.
     */
    fun normalizeForSymbolMatch(text: String): String = buildString(text.length) {
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            offset += Character.charCount(cp)
            if (cp != 0xFE0E && cp != 0xFE0F) appendCodePoint(cp)
        }
    }

    /**
     * Boundary-safe literal search on already variation-selector-stripped, lowercased strings.
     * Prevents partial matches inside emoji ZWJ sequences, emoji tag sequences, or Regional Indicator pairs,
     * without letting stray joiners or tag characters suppress textual or standalone symbol tokens.
     */
    fun containsSymbol(haystack: String, needle: String): Boolean {
        if (needle.isEmpty() || haystack.length < needle.length) return false
        val needleFirstCp = needle.codePointAt(0)
        val needleLastCp = needle.codePointBefore(needle.length)
        val needleStartsWithRI = needleFirstCp in 0x1F1E6..0x1F1FF
        var fromIndex = 0
        while (fromIndex <= haystack.length - needle.length) {
            val idx = haystack.indexOf(needle, fromIndex)
            if (idx < 0) return false
            val end = idx + needle.length
            val precededByEmojiZwj = idx > 1 &&
                haystack.codePointBefore(idx) == 0x200D &&
                isRecognizedZwjJoin(haystack.codePointBefore(idx - 1), needleFirstCp)
            val followedByEmojiJoinerOrTag = if (end < haystack.length) {
                val nextCp = haystack.codePointAt(end)
                val afterNext = end + Character.charCount(nextCp)
                (nextCp == 0x200D && afterNext < haystack.length &&
                    isRecognizedZwjJoin(needleLastCp, haystack.codePointAt(afterNext))) ||
                    (needleLastCp == 0x1F3F4 && hasEmojiTagSequenceTail(haystack, end))
            } else false
            val oddLeadingRI = if (needleStartsWithRI) {
                var count = 0
                var pos = idx
                while (pos > 0) {
                    val prev = haystack.codePointBefore(pos)
                    if (prev in 0x1F1E6..0x1F1FF) {
                        count++
                        pos -= Character.charCount(prev)
                    } else break
                }
                (count and 1) == 1
            } else false
            if (!precededByEmojiZwj && !followedByEmojiJoinerOrTag && !oddLeadingRI) return true
            fromIndex = idx + 1
        }
        return false
    }

    private fun isRecognizedZwjJoin(leftCp: Int, rightCp: Int): Boolean = when (leftCp) {
        0x1F3F3 -> rightCp == 0x1F308 || rightCp == 0x26A7 // 🏳️‍🌈, 🏳️‍⚧️
        0x1F3F4 -> rightCp == 0x2620 // 🏴‍☠️
        0x2764 -> rightCp == 0x1F525 || rightCp == 0x1FA79 || rightCp == 0x1F48B || isZwjPersonOrSkinTone(rightCp)
        0x1F48B, 0x1F91D -> isZwjPersonOrSkinTone(rightCp)
        0x1F441 -> rightCp == 0x1F5E8 // 👁️‍🗨️
        0x1F43B -> rightCp == 0x2744 // 🐻‍❄️
        0x1F408 -> rightCp == 0x2B1B // 🐈‍⬛
        0x1F415 -> rightCp == 0x1F9BA // 🐕‍🦺
        0x1F426 -> rightCp == 0x2B1B || rightCp == 0x1F525 // 🐦‍⬛, 🐦‍🔥
        0x1F62E -> rightCp == 0x1F4A8 // 😮‍💨
        0x1F635 -> rightCp == 0x1F4AB // 😵‍💫
        0x1F636 -> rightCp == 0x1F32B // 😶‍🌫️
        0x1F642 -> rightCp == 0x2194 || rightCp == 0x2195 // 🙂‍↔️, 🙂‍↕️
        0x1F34B -> rightCp == 0x1F7E9 // 🍋‍🟩
        0x1F344 -> rightCp == 0x1F7EB // 🍄‍🟫
        0x26D3 -> rightCp == 0x1F4A5 // ⛓️‍💥
        0x2640, 0x2642, 0x1F9AF, 0x1F9BC, 0x1F9BD -> rightCp == 0x27A1
        else -> isZwjPersonOrSkinTone(leftCp) && isZwjPersonRight(rightCp)
    }

    private fun hasEmojiTagSequenceTail(text: String, start: Int): Boolean {
        var pos = start
        var hasTag = false
        while (pos < text.length) {
            val cp = text.codePointAt(pos)
            if (cp in 0xE0020..0xE007E) {
                hasTag = true
                pos += Character.charCount(cp)
            } else {
                return hasTag && cp == 0xE007F
            }
        }
        return false
    }

    private fun isZwjPersonOrSkinTone(cp: Int): Boolean =
        cp in 0x1F3FB..0x1F3FF ||
            cp in 0x1F466..0x1F471 ||
            cp == 0x1F473 || cp == 0x1F476 || cp == 0x1F477 ||
            cp == 0x1F481 || cp == 0x1F482 || cp == 0x1F486 || cp == 0x1F487 ||
            cp in 0x1F574..0x1F575 ||
            cp in 0x1F645..0x1F64E ||
            cp == 0x1F6A3 ||
            cp in 0x1F6B4..0x1F6B6 ||
            cp == 0x1F926 || cp == 0x1F935 ||
            cp in 0x1F937..0x1F93E ||
            cp in 0x1F9B8..0x1F9B9 ||
            cp in 0x1F9CD..0x1F9CF ||
            cp in 0x1F9D1..0x1F9DF ||
            cp in 0x1F3C3..0x1F3C4 ||
            cp in 0x1F3CA..0x1F3CC ||
            cp == 0x26F9

    private fun isZwjPersonRight(cp: Int): Boolean =
        cp == 0x2640 || cp == 0x2642 || cp == 0x27A1 ||
            cp == 0x2764 || cp == 0x1F48B || cp == 0x1F91D ||
            cp in 0x1F9B0..0x1F9B3 ||
            cp == 0x2695 || cp == 0x2696 || cp == 0x2708 ||
            cp == 0x1F33E || cp == 0x1F373 || cp == 0x1F37C || cp == 0x1F384 ||
            cp == 0x1F393 || cp == 0x1F3A4 || cp == 0x1F3A8 || cp == 0x1F3EB ||
            cp == 0x1F3ED || cp == 0x1F4BB || cp == 0x1F4BC || cp == 0x1F527 ||
            cp == 0x1F52C || cp == 0x1F680 || cp == 0x1F692 ||
            cp == 0x1F9AF || cp == 0x1F9BC || cp == 0x1F9BD ||
            cp in 0x1F466..0x1F469 || cp == 0x1F476 || cp in 0x1F9D1..0x1F9D2

    fun matchesPreset(presetId: String, text: String): Boolean {
        if (text.isEmpty()) return false
        if (presetId == PRESET_LGBTQ) {
            val stripped = normalizeForSymbolMatch(text)
            if (lgbtqFlagSequences.any { containsSymbol(stripped, it) }) return true
            var offset = 0
            while (offset < text.length) {
                val cp = text.codePointAt(offset)
                offset += Character.charCount(cp)
                if (cp in 0x26A2..0x26A9 || cp == 0x26B2) return true
            }
            return false
        }
        var offset = 0
        var prevRegionalIndicator = false
        var consecutiveMn = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            offset += Character.charCount(cp)
            when (presetId) {
                PRESET_ANY_FLAG -> {
                    val isRI = cp in 0x1F1E6..0x1F1FF
                    if (isRI && prevRegionalIndicator) return true
                    prevRegionalIndicator = isRI
                    if (cp == 0x1F3F3 || cp == 0x1F3F4 || cp == 0x1F6A9 || cp == 0x1F3C1 || cp == 0x1F38C) {
                        return true
                    }
                }
                PRESET_FANCY_FONT -> {
                    if (cp in 0x1D400..0x1D7FF || isMathLetterlike(cp)) return true
                }
                PRESET_ENCLOSED -> {
                    if (cp in 0x2460..0x24FF || cp in 0x1F100..0x1F1A9 || cp in 0x3200..0x32FF) return true
                }
                PRESET_ZALGO -> {
                    if (Character.getType(cp) == Character.NON_SPACING_MARK.toInt()) {
                        if (++consecutiveMn >= 3) return true
                    } else {
                        consecutiveMn = 0
                    }
                }
                PRESET_INVISIBLE -> {
                    if (isInvisibleOrBidiChar(cp)) return true
                }
                PRESET_DECORATIVE -> {
                    if (cp in 0x25A0..0x25FF || cp in 0x2600..0x26FF || cp in 0x2700..0x27BF ||
                        cp in 0x0F3A..0x0F3D || cp in 0x0FD5..0x0FD8 || cp in 0xA9C1..0xA9C2) {
                        return true
                    }
                }
            }
        }
        return false
    }

    fun findMatch(
        text: String,
        presets: List<String>,
        normalizedSymbols: List<Pair<String, String>>,
    ): String? {
        if (text.isEmpty()) return null
        for (preset in presets) {
            if (matchesPreset(preset, text)) return preset
        }
        if (normalizedSymbols.isEmpty()) return null
        val normalized = normalizeForSymbolMatch(text).lowercase(Locale.ROOT)
        for ((rawToken, needle) in normalizedSymbols) {
            if (containsSymbol(normalized, needle)) return rawToken
        }
        return null
    }

    private fun isMathLetterlike(cp: Int): Boolean = cp in 0x210A..0x2113 ||
        cp in 0x2119..0x211D || cp in 0x212C..0x212D || cp in 0x212F..0x2131 ||
        cp in 0x2133..0x2134 || cp == 0x2102 || cp == 0x2115 || cp == 0x2124 ||
        cp == 0x2128 || cp == 0x2139

    private fun isInvisibleOrBidiChar(cp: Int): Boolean = cp in 0x202A..0x202E ||
        cp in 0x2066..0x2069 ||
        cp == 0x200B || cp == 0x200C || cp == 0x200E || cp == 0x200F ||
        cp == 0x061C || cp == 0x2060 || cp == 0xFEFF || cp == 0x034F ||
        cp == 0x115F || cp == 0x1160 || cp == 0x3164 || cp == 0xFFA0 ||
        cp == 0x2800
}
