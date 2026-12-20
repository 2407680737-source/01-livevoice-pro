package com.livevoice.studio

import org.json.JSONObject
import java.util.Calendar

internal data class InteractionConfig(
    val follow:Boolean,val like:Boolean,val followMs:Long,val likeMs:Long,
    val gapMin:Long,val gapMax:Long,val blocked:Set<String>,val templates:Map<String,List<String>>
){
    fun reject(viewer:String,message:String):Boolean {
        if(blocked.isEmpty())return false
        val v=filterKey(viewer)
        val m=filterKey(message)
        return blocked.any { it in v || it in m }
    }
    companion object {
        fun filterKey(s:String)=java.text.Normalizer.normalize(s,java.text.Normalizer.Form.NFKC)
            .lowercase(java.util.Locale.ROOT).replace(Regex("""[\s\p{Z}\p{Cf}\uFFFC]+"""),"")
        private val welcome=mapOf(
            "local" to "示例一 {name}\n示例二 {name}\n示例三 {name}",
            "shop" to "示例一 {name}\n示例二 {name}\n示例三 {name}",
            "service" to "示例一 {name}\n示例二 {name}\n示例三 {name}",
            "general" to "示例一 {name}\n示例二 {name}\n示例三 {name}"
        )
        fun read(j:JSONObject):InteractionConfig {
            val lo=j.optLong("gapMin",800)
            val hi=j.optLong("gapMax",1500)
            require(lo in 0L..3000L && hi in lo..3000L){"段间停顿请填 0 到 3 秒，最短不能大于最长"}
            fun lines(id:String,default:String):List<String>{
                val list=j.optString(id).ifBlank { default }.lines().map(String::trim).filter { it.isNotEmpty() }
                require(list.size in 1..20 && list.all { it.length<=100 && it.any(Char::isLetterOrDigit) && !it.contains("://") }) {
                    "每类互动模板最多 20 行，每行请填 1 到 100 字，不含网址"
                }
                if(id=="clockText")require(list.all { "[时间]" in it || "{time}" in it }){"报时语每行请保留 {time}"}
                if(id=="answerText")require(list.all { it.split("{answer}").size==2 }){"答疑模板每行请保留一个 {answer}"}
                return list
            }
            val rules=j.optString("inbound").take(2000).split('、',',','，','\n')
                .map(::filterKey).filter { it.isNotEmpty() }.toSet()
            return InteractionConfig(j.optBoolean("follow",true),j.optBoolean("like",true),
                j.optLong("followSec",60).coerceIn(1,3600)*1000L,j.optLong("likeSec",60).coerceIn(1,3600)*1000L,
                lo,hi,rules,mapOf(
                    "迎新" to lines("welcomeText",welcome.getValue(StudioReply.category(j))),
                    "关注感谢" to lines("followText","示例关注 {name}"),
                    "点赞感谢" to lines("likeText","示例点赞"),
                    "报时" to lines("clockText","示例报时 {time}").distinct(),
                    "弹幕答疑" to lines("answerText","示例一 {answer}\n示例二 {answer}")))
        }
    }
}

internal class StudioInteraction(private val cfg:InteractionConfig){
    private val next=mutableMapOf<String,Int>()
    private val clocks=mutableListOf<Int>()
    private var lastClock=-1
    private fun nextClock(size:Int):Int {
        if(clocks.isEmpty()){
            clocks.addAll(0 until size)
            clocks.shuffle()
            if(size>1 && clocks.last()==lastClock)java.util.Collections.swap(clocks,0,clocks.lastIndex)
        }
        return clocks.removeAt(clocks.lastIndex).also { lastClock=it }
    }
    private val named=mutableMapOf<String,Long>()
    private val allowedAfter=mutableMapOf<String,Long>()
    fun remaining(kind:String,now:Long)=((allowedAfter[kind]?:0L)-now).coerceAtLeast(0L)
    fun commitWelcome(nick:String,now:Long){
        next["迎新"]=((next["迎新"]?:0)+1)%cfg.templates.getValue("迎新").size
        if(nick.isNotBlank())named[nick]=now
    }
    fun canThank(kind:String,now:Long)=now>=(allowedAfter[kind]?:0L)
    fun mark(kind:String,now:Long,ms:Long){allowedAfter[kind]=now+ms}
    fun make(kind:String,nick:String,now:Long,commit:Boolean=true):String{
        val choices=cfg.templates.getValue(kind)
        val n=if(kind=="报时")nextClock(choices.size) else next[kind]?:0
        if(commit && kind!="报时")next[kind]=(n+1)%choices.size
        val line=StudioSpeech.chooseWords(choices[n]).replace("[昵称]","{name}").replace("[时间]","{time}")
        named.entries.removeAll { now-it.value>=120_000L }
        val useName="{name}" in line && nick.isNotEmpty() && nick !in named
        if(commit && useName)named[nick]=now
        return line.replace("{name}",if(useName)nick else "朋友").replace("朋友朋友","朋友")
    }
    companion object {
        fun nickname(viewer:String):String{
            val clean=PublicChat.clean(viewer).filter { it.isLetterOrDigit() || it=='·' || it=='_' }
            if(clean.startsWith("用户") && clean.length>=7 && clean.drop(2).all(Char::isDigit))return clean.take(4)
            return clean.take(12)
        }
        fun atTime(pattern:String,t:Calendar):String{
            val m=t.get(Calendar.MINUTE)
            val time=t.get(Calendar.HOUR_OF_DAY).toString()+"点"+when {
                m==0 ->"整"
                m<10 ->"零"+m+"分"
                else ->m.toString()+"分"
            }
            val normalized=pattern.replace("[时间]","{time}")
                .replace("{time}整左右","{time}左右")
            return normalized.replace("{time}整",time).replace("{time}",time)
        }
    }
}
