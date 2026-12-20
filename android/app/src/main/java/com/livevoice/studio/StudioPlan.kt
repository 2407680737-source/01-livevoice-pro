package com.livevoice.studio

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

internal fun studioHash(s: String): String = MessageDigest.getInstance("SHA-256")
    .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

internal data class StudioRule(val keys: List<String>, val answer: String)
// Persistent keys are exclusive to prepared keyword replies.
internal data class StudioSound(val voice:String, val pace:Double, val dictionary:String, val paragraph:Boolean=false) {
    fun path(root: File, text: String):File {
        // Key fixed replies by the words actually sent. Keep unchanged 103 replies usable.
        val spoken=StudioSpeech.render(text,dictionary)
        val key=if(spoken==text) "1\u0000$voice\u0000$pace\u0000$text"
            else "3\u0000$voice\u0000$pace\u0000$text\u0000$spoken"
        return File(root,studioHash(key)+".mp3")
    }
}
internal data class StudioPlan(
    val main: StudioSound, val maxRate:Double, val assistant:StudioSound, val assistantAnswers:Boolean,
    val texts: List<String>, val rules: List<StudioRule>, val minRate:Double, val pool:Boolean=true
) {
    fun sound():StudioSound {
        if(maxRate==minRate)return main.copy(paragraph=true)
        val low=kotlin.math.round(minRate*100).toInt()
        val high=kotlin.math.round(maxRate*100).toInt()
        // Prefer the baseline. Keep both endpoints available, even on an
        // asymmetric range, and draw only once for each paragraph.
        val center=kotlin.math.round(main.pace*100).toInt().coerceIn(low,high)
        val edge=kotlin.random.Random.nextInt(low,high+1)
        val rate=kotlin.random.Random.nextInt(minOf(edge,center),maxOf(edge,center)+1)
        return main.copy(paragraph=true,pace=rate/100.0)
    }
    val reply get()=if(assistantAnswers) assistant else main
    // Fixed recordings stay local. Variable replies only synthesize the
    // actual choice on first use, never a cartesian product of alternatives.
    val answers=rules.map { it.answer }.filterNot { '{' in it && '|' in it }.distinct()

    fun match(question: String): String? {
        val q = normalize(question)
        return rules.flatMap { rule -> rule.keys.map { it to rule.answer } }
            .filter { it.first in q }.maxByOrNull { it.first.length }?.second
    }

    companion object {
        fun normalize(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(Regex("[\\s\\p{P}\\p{Z}]"), "")
        fun read(j: JSONObject, voices: Set<String>): StudioPlan {
            val voice = j.getString("voice")
            val assistant=j.optString("assistant").ifBlank { voice }
            // Presets come from the signed-in account. Personal voice IDs remain subject to server ownership checks.
            fun voiceOk(id:String) = id in voices || Regex("cosyvoice-v3\\.5-flash-[a-zA-Z0-9_-]{1,180}").matches(id)
            require(voiceOk(voice) && voiceOk(assistant)) { "请先在音色页选择可用的主播和助播" }
            val pace = j.optDouble("rate",0.96)
            val upper=j.optDouble("maxRate",if(j.optString("rate").isBlank())1.02 else pace)
            val other=j.optDouble("assistantRate",0.98)
            val dictionary=j.optString("dictionary",StudioSpeech.defaults).trim()
            require(dictionary.length<=3000){"发音词典过长"}
            require(pace in 0.8..1.3 && upper in pace..1.3 && other in 0.8..1.3) { "语速需在 0.8 到 1.3 之间" }
            val data = j.getJSONArray("texts")
            require(data.length() in 1..500) { "请加入 1 到 500 段主讲素材" }
            val texts = (0 until data.length()).map { i ->
                val s = data.getString(i).trim()
                require(s.any { it.isLetterOrDigit() }) { "第 ${i + 1} 段需含文字" }
                require(!Regex("https?://|www\\.", RegexOption.IGNORE_CASE).containsMatchIn(s)) { "请移除第 ${i + 1} 段中的网址" }
                s
            }
            require(texts.sumOf { it.codePointCount(0,it.length) } <= 100_000) { "主讲总字数请控制在 10 万字内" }
            val pairs = j.getJSONArray("rules")
            require(pairs.length() <= 100) { "短答最多 100 条" }
            val seen = HashSet<String>()
            val rules = (0 until pairs.length()).map { i ->
                val item = pairs.getJSONObject(i)
                val keys = item.getString("words").split('|','、','，',',').map { normalize(it) }
                val answer = item.getString("answer").trim()
                require(keys.size in 1..10 && keys.all { it.length in 1..28 && seen.add(it) } &&
                    answer.length in 1..60 && answer.any { it.isLetterOrDigit() } && !answer.contains("://")) {
                    "第 ${i + 1} 条短答有空项、关键词重复或超长，请核对"
                }
                StudioRule(keys, answer)
            }
            val base=when {
                pace==upper -> pace
                pace==0.96 && upper==1.02 -> 0.98
                else -> kotlin.math.round((pace+upper)*50.0)/100.0
            }
            return StudioPlan(StudioSound(voice,base,dictionary),upper,StudioSound(assistant,other,dictionary),
                j.optBoolean("assistantAnswers",false),texts,rules,pace,j.optString("speechMode")!="live")
        }
    }
}

internal data class AirOptions(val shuffle: Boolean, val chat: Boolean, val welcome: Boolean,
    val cooldown: Long, val clock:ClockRange?, val room: String,
    val interaction:InteractionConfig, val stopMinutes:Int, val facts:String, val ignored:Set<String>,val banned:Set<String>,val category:String) {
    val needsChat get()=chat || welcome || interaction.follow || interaction.like
    fun drawGap()=kotlin.random.Random.nextLong(interaction.gapMin,interaction.gapMax+1)
    fun blocked(s:String)=banned.any { s.contains(it,true) }
    fun ignores(viewer:String)=InteractionConfig.filterKey(viewer) in ignored
    companion object {
        fun read(j: JSONObject): AirOptions {
            val room = j.optString("room").trim()
            require(room.isEmpty() || Regex("https://room\\.example\\.invalid/[0-9]{5,25}(?:\\?[^\\s]*)?").matches(room)) {
                "直播间地址请填示例直播间完整网址，也可以留空使用公屏同步"
            }
            return AirOptions(j.optBoolean("shuffle"), j.optBoolean("chat"), j.optBoolean("welcome"),
                j.optLong("cooldown",35).coerceIn(1,3600)*1000L,
                ClockRange.read(j),
                room.substringBefore('?'),InteractionConfig.read(j),j.optInt("stop",0).coerceIn(0,720),
                j.optString("facts").trim().take(12000),
                j.optString("ignored").take(2000).split('|','\n','｜').map(InteractionConfig::filterKey).filter { it.isNotBlank() }.toSet(),
                j.optString("banned").take(2000).split('、',',','，','\n').map{it.trim()}.filter { it.isNotBlank() }.toSet(),
                StudioReply.category(j))
        }
    }
}

internal data class ClockRange(val minSec:Int,val maxSec:Int){
    fun drawMs()=kotlin.random.Random.nextLong(minSec*1000L,maxSec*1000L+1)
    companion object {
        fun read(j:JSONObject):ClockRange? {
            if(!j.optBoolean("clock",true))return null
            val lo=j.optInt("clockMin",95)
            require(lo in 10..3600) { "报时间隔请填 10 到 3600 秒" }
            return ClockRange(lo,lo+30)
        }
    }
}

internal class StudioOrder(private val count: Int, private val random: Boolean) {
    private var order = (0 until count).toMutableList()
    var round = 1
        private set
    private var index = 0
    val current get() = order[index]
    private val future=java.util.ArrayDeque<MutableList<Int>>()
    init { if (random) order.shuffle() }
    fun firstPrepared() { java.util.Collections.swap(order,0,order.indexOf(0)) }
    // Reserve shuffled rounds exactly once, even with a one-paragraph script.
    fun peek(offset:Int):Int {
        val absolute=index+offset
        if(absolute<count)return order[absolute]
        val ahead=absolute/count
        while(future.size<ahead){
            val candidate=(0 until count).toMutableList()
            if(random){
                candidate.shuffle()
                val previous=(future.peekLast()?:order).last()
                if(count>1 && candidate.first()==previous)java.util.Collections.swap(candidate,0,1)
            }
            future.addLast(candidate)
        }
        return future.elementAt(ahead-1)[absolute%count]
    }
    fun advance(){
        if(index+1<count)index++ else {
            peek(1)
            order=future.removeFirst()
            index=0
            round++
        }
    }
}
