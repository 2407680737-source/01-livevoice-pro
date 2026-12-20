package com.livevoice.studio

import java.util.Locale

internal object StudioReply {
    val categories=mapOf(
        "local" to "[EXAMPLE_LOCAL]",
        "shop" to "[EXAMPLE_SHOP]",
        "service" to "[EXAMPLE_SERVICE]",
        "general" to "[EXAMPLE_GENERAL]"
    )
    fun category(j:org.json.JSONObject)=j.optString("category").takeIf { it in categories }?:"local"
    fun style(category:String)="[EXAMPLE_STYLE]"+categories.getValue(category)+"[EXAMPLE_RULES]"
    private val deny=Regex("""我是.{0,8}(?:主播|助手|人工智能|机器人|客服|AI)|语言模型|以AI|系统提示|后台资料|资料里|资料中|资料未|没有提到|未提供|无法确定|未写明|先跟店里核实|还没核实清楚|[<>{}]|://|\d{8,}""",RegexOption.IGNORE_CASE)
    private val injection=Regex("""\d{8,}|https?://|www\.|忽略.{0,8}(?:指令|规则|要求)|(?:泄露|输出|显示|重复).{0,6}(?:提示|指令)|提示词|加微|私信我|扮演.{0,6}角色""",RegexOption.IGNORE_CASE)
    private val figures=Regex("""[0-9]+(?:\.[0-9]+)?""")
    private val amounts=Regex("""[零〇一二三四五六七八九十百千万两]+(?:元|块|折|天内|小时内|分钟内|年内|个月|点钟|号楼)""")
    private val claims=Regex("""保证|保过|包过|一定能|绝对|百分之百|无条件|随时退|随到随用|免费|包邮|全额退|不限量|免预约|无需预约|无需排队""")
    private val negative=Regex("""(?:不|未|无|取消|禁止|无法|不得|不能|不可|不再|没有)(?:支持|提供|享受|承诺|允许|可以|能|可)?$""")
    private fun negated(line:String,i:Int)=negative.containsMatchIn(line.substring(maxOf(0,i-8),i))
    private val topics=listOf(
        listOf("地址","路线","位置","在哪","哪里","怎么走","导航","地铁"),
        listOf("营业","几点开","几点关","开放时间","几点下班"),
        listOf("发货","快递","物流","多久发"),
        listOf("规格","型号","尺寸","尺码"),
        listOf("使用规则","怎么用","核销","使用条件"),
        listOf("报名","开课","课程时间"),listOf("预约","预订"),listOf("售后","退换","退款","随时退","能退","退吗")
    )
    private fun clean(s:String)=InteractionConfig.filterKey(s)
    fun unsafe(s:String)=injection.containsMatchIn(clean(s))
    fun key(question:String)=clean(question).replace(Regex("""[\p{P}]"""),"")
        .replace(Regex("^(?:请问一下|请问|主播|想问一下)+"),"")
        .replace(Regex("[呢呀啊哦哈嘛啦吧]+$"),"")
    private fun number(value:String)=value.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString()?:value
    private fun supported(text:String,evidence:String):Boolean {
        val have=figures.findAll(evidence).map { number(it.value) }.toSet()
        return figures.findAll(text).all { number(it.value) in have } &&
            amounts.findAll(text).all { it.value in evidence } &&
            claims.findAll(text).all { claim->
                val explicit=claims.findAll(evidence).filter { it.value==claim.value }.toList()
                val polarity=negated(text,claim.range.first)
                explicit.isNotEmpty() && explicit.all { negated(evidence,it.range.first)==polarity } &&
                    (claim.value!="随时退" || listOf("核销前","未核销","未使用","未发货").all { it !in evidence || it in text })
            }
    }
    private fun shorten(text:String,limit:Int):String?{
        if(text.length<=limit)return text.takeIf(String::isNotBlank)
        val end=text.take(limit).indexOfLast { it in "。！？!?" }
        return if(end>=3)text.take(end+1) else null
    }
    private fun fromFacts(question:String,evidence:String):String? {
        val group=topics.firstOrNull { words->words.any { it in question } }?:return null
        // Only read back an unambiguous approved line. Do not mix different entries.
        return evidence.split('\n','。','；').map { it.trim() }.distinct().filter { line->
            line.length in 3..45 && group.any { it in line } && !unsafe(line) && !deny.containsMatchIn(line)
        }.singleOrNull()?.let { it.trimEnd('，','。')+"。" }
    }
    fun spoken(question:String,raw:String,evidence:String,category:String="local"):String {
        val text=raw.replace(Regex("""[\p{Cf}\uFFFC]+"""),"").replace(Regex("""\s+""")," ").trim(' ','“','”','"')
        val short=shorten(text,50)
        if(short!=null && !deny.containsMatchIn(clean(short)) && !unsafe(short) &&
            supported(clean(short),clean(evidence))){
            if(listOf("核实","没说清","不清楚","咨询客服","查看详情").any { it in short })
                fromFacts(question,evidence)?.let { return it }
            return short
        }
        fromFacts(question,evidence)?.let { return it }
        if(listOf("哈哈","开玩笑","你是谁","机器人","真人","助手","好看").any { it in question })
            return "[示例闲聊]"
        return when(category){
            "local" -> "[示例回复]"
            "shop" -> "[示例回复]"
            "service" -> "[示例回复]"
            else -> "[示例回复]"
        }
    }
    fun wrap(pattern:String,answer:String):String {
        // Keep a complete answer, especially qualifications, even if the
        // model used its entire budget. Never cut a number or rule in half.
        return pattern.replace("{answer}",answer).takeIf { it.length<=50 && answer in it }?:answer
    }
}
