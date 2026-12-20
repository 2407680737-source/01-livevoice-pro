package com.livevoice.studio

/** Stateless interpretation of visible live-room rows. Never interpret a comment
 * containing an action ("小明：我来了") as a system-generated social event. */
internal object PublicChat {
    data class Row(val type:String,val user:String,val body:String="")
    private val spaces=Regex("""[\s\p{Z}]+""")
    private val hidden=Regex("""[\u200B-\u200F\uFEFF\u2060\u202A-\u202E]""")
    private val badge=Regex("""^(?:(?:等级|粉丝团|Lv\.?)?\s*\d{1,3}级?\s+|(?:主播|房管|管理员|粉丝牌|等级牌)\s+|\[[^\]]{1,10}]\s*)+""",RegexOption.IGNORE_CASE)
    private const val verbs="进来了|来了|进入了?直播间|加入了?直播间|来到直播间|加入了|关注了(?:主播|你|直播间)?|(?:为|给)(?:主播|你|直播间)点(?:了)?赞(?:了)?|点赞(?:了(?:主播)?)?|点了赞|点亮了小红心"
    private val action=Regex("""^(?:欢迎\s*)?([^：:\n]{1,48}?)\s*($verbs)[！!。~～]*$""")
    private val onlyAction=Regex("^(?:$verbs)[！!。~～]*$")
    private val entry=Regex("""^([^：:\n]{1,18}?)\s*(进来了|来了|进入了?直播间|加入了?直播间)[！!。~～]*$""")
    private val entryVerb=Regex("""^(?:进来了|来了|进入了?直播间|加入了?直播间)[！!。~～]*$""")
    private val badgePart=Regex("""^(?:等级牌|粉丝牌|粉丝团|勋章|标识|头像|主播|房管|管理员|(?:等级牌?|粉丝团|Lv\.?)?\s*\d{1,3}级?|\[(?:等级牌?|粉丝牌|勋章|粉丝团|Lv\.?)[^\]]{0,10}\])$""",RegexOption.IGNORE_CASE)
    private val junk=Regex("""^(?:系统|公告|直播公告|平台提示|直播间公告|欢迎来到直播间|当前在线|在线观众|本场点赞|人气榜|可用日期|可用时间|购买须知|优惠价|直播时长|观看人数|开播时长|抖音直播|商品讲解|理性消费|防网络诈骗|严禁违法违规|说点什么|发弹幕|输入评论|正在输入)|^[\d.:,¥￥万+人看点赞\s]+$""")
    private val controls=setOf("发送","更多","关闭","分享","关注","已关注","点赞","评论","直播间","推荐","商品","团购","领券","下单","粉丝团","在线","头像","管理员","房管","主播","粉丝","进入直播间")
    private val question=Regex("""[?？]|位置|在哪|哪里|地址|几点|营业|套餐|怎么买|多少钱|几块|规格|尺码|材质|发货|快递|退换|售后|流程|时长|报名|课程|适合|怎么选|辣不辣|能吃辣|预约|打包|外带|堂食|停车|几个人|够不够|周末|过期|能退|怎么用|核销|分量|还有吗|可以吗|有没有|怎么走|地铁""")
    fun clean(raw:String)=raw.replace('\uFFFC',' ').replace(hidden,"").replace(spaces," ").trim()
    private val joinedLevel=Regex("""^(?:等级|Lv\.?)?[0-9]{1,3}级?(?=[\u3400-\u9fff])""",RegexOption.IGNORE_CASE)
    // Use the full normalized nickname, never the shortened spoken alias.
    fun userKey(raw:String)=java.text.Normalizer.normalize(clean(raw),java.text.Normalizer.Form.NFKC)
        .replace(badge,"").replace(joinedLevel,"").replace(spaces,"").lowercase(java.util.Locale.ROOT)
    fun actionOnly(text:String)=onlyAction.matches(clean(text).replace(badge,"").replace(joinedLevel,""))
    fun isSocial(text:String)=parse(text)?.type in listOf("welcome","follow","like")
    private val direct=Regex("""^(?:请问|咱们|你们|店铺|门店|店里|这个店|这家店|店|店的|具体|地址|位置|定位|店铺地址|你家|在哪个区){0,4}(?:在哪[儿里]?|哪里|在什么地方|怎么走|几点开门|几点关门|需要预约吗|能打包吗|多少钱)(?:呀|呢|啊|嘛|吗)?[?？!！。]*$""")
    fun strongQuestion(s:String)=direct.matches(s)
    fun plausible(s:String)=s.length in 2..200 && s !in controls && !junk.containsMatchIn(s)
    private fun name(raw:String)=raw.trim().replace(badge,"").trim().takeIf {
        it.isNotBlank() && it.length<=48 && it !in controls && !junk.containsMatchIn(it)
    }
    // These labels belong to one physical line under a single parent. Keep
    // one-character names and never promote the body of a colon comment.
    fun entryStrip(labels:List<String>):String? {
        if(labels.isEmpty() || labels.any { ':' in it || '：' in it })return null
        val parts=labels.map(::clean).filter { it.isNotEmpty() && !badgePart.matches(it) }
        fun complete(raw:String):String? {
            val value=raw.replace(badge,"").replace(joinedLevel,"").trim()
            if(onlyAction.matches(value))return null
            val match=entry.matchEntire(value)?:return null
            val who=name(match.groupValues[1])?:return null
            return "$who "+match.groupValues[2]
        }
        for(v in parts)complete(v)?.let { return it }
        for(i in 1 until parts.size){
            var verb=""
            for(j in i until parts.size){
                verb+=parts[j]
                if(verb.length>9)break
                if(entryVerb.matches(verb))complete(parts[i-1]+" "+verb)?.let { return it }
            }
        }
        // Some custom views expose the verb as text and the name as description.
        if(parts.size==2 && entryVerb.matches(parts[0]))return complete(parts[1]+" "+parts[0])
        return null
    }
    fun parse(raw:String,allowBare:Boolean=false):Row? {
        val line=clean(raw)
        if(!plausible(line) || onlyAction.matches(line))return null
        val i=line.indexOfFirst{it=='：'||it==':'}
        if(i>=0){
            if(i !in 1..58)return null
            val user=name(line.take(i))?:return null
            val body=line.drop(i+1).trim()
            return if(body.length in 1..150) Row("comment",user,body) else null
        }
        val hit=action.matchEntire(line)
        if(hit!=null){
            val who=name(hit.groupValues[1].trim().replace(badge,"").replace(joinedLevel,""))?:return null
            val verb=hit.groupValues[2]
            return Row(when {
                verb.startsWith("关注")->"follow"
                verb.contains('赞') || verb.contains("红心")->"like"
                else->"welcome"
            },who)
        }
        val body=line.substringAfter(' ',"").trim()
        if(body.isNotEmpty() && question.containsMatchIn(body)) {
            name(line.substringBefore(' '))?.let { return Row("comment",it,body) }
        }
        return if(allowBare && line.length<=100 && question.containsMatchIn(line)) Row("comment","观众",line) else null
    }

    // Restrict joining to one container. Drop leading badges only; numbers,
    // "关注" and "主播" may be meaningful fragments of an action or comment.
    fun combine(parts:List<String>,isChatRow:Boolean):String? {
        if(parts.size !in 2..10)return null
        val p=parts.map(::clean).filter(String::isNotEmpty).dropWhile { badgePart.matches(it) }
        if(p.size !in 2..9 || p.any { it.length>150 } || p.sumOf { it.length }>200)return null
        val combined=p.joinToString("")
        val colon=combined.indexOfFirst { it=='：' || it==':' }
        if(colon>0){
            // Accept a fragmented, explicitly delimited comment, but never
            // concatenate two already complete messages from a list.
            val splitAtColon=p.first().endsWith('：') || p.first().endsWith(':') ||
                p.getOrNull(1) in listOf("：",":")
            if(p.drop(1).any { part -> parse(part)?.let { !splitAtColon || it.type=="comment" }==true })return null
            return combined.takeIf { parse(it)!=null }
        }
        if(p.any { parse(it)!=null })return null
        // A badge may be unlabeled. Only the adjacent nickname precedes the
        // complete action, which can itself be split ("关注" + "了" + "主播").
        for(i in 1..p.lastIndex){
            val suffix=p.drop(i).joinToString("")
            if(onlyAction.matches(suffix)){
                val who=name(p[i-1].replace(badge,"").replace(joinedLevel,""))?:continue
                return "$who $suffix"
            }
        }
        val who=name(p.first())?:return null
        val body=p.drop(1).joinToString("")
        if(body in controls || body.isBlank() || junk.containsMatchIn(body) && !body.all(Char::isDigit))return null
        return if((isChatRow || question.containsMatchIn(body)) && body.length<=150)
            "$who：$body" else null
    }
}
