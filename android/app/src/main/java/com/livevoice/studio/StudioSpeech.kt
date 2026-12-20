package com.livevoice.studio

// Expand variables before measuring. Prefer a whole sentence boundary and
// retain every punctuation mark. Only hard-wrap a single overlong sentence.
internal fun splitLiveText(text:String):List<String> {
    val out=mutableListOf<String>()
    var start=0
    while(start<text.length){
        if(text.length-start<=360 && text.codePointCount(start,text.length)<=180){
            text.substring(start).trim().takeIf { it.isNotEmpty() }?.let(out::add)
            break
        }
        val limit=text.offsetByCodePoints(start,180)
        var sentence=0
        var clause=0
        var i=start
        while(i<limit){
            val ch=text[i]
            val end=ch in "。！？!?…\n" || (ch=='.' && !(text.getOrNull(i-1)?.isDigit()==true && text.getOrNull(i+1)?.isDigit()==true))
            if(end){
                var j=i+1
                while(j<limit && text[j] in "。！？!?…’”」』】）)]\"'")j++
                sentence=j
                i=j
            }else{
                if(ch in "，、；：,; " && !(text.getOrNull(i-1)?.isDigit()==true && text.getOrNull(i+1)?.isDigit()==true))clause=i+1
                i++
            }
        }
        var cut=when {
            sentence>start && text.substring(start,sentence).any(Char::isLetterOrDigit)->sentence
            clause>start && text.substring(start,clause).any(Char::isLetterOrDigit)->clause
            else->limit
        }
        if(cut==limit){
            var edge=cut
            while(edge>start && (text[edge-1].isDigit() || text[edge-1] in ".:："))edge--
            if(edge>start)cut=edge
        }
        cut=StudioSpeech.keepAmountTogether(text,start,cut)
        val chunk=text.substring(start,cut).trim()
        if(chunk.isNotEmpty())out.add(chunk)
        start=cut
    }
    return out.filter { s->s.any(Char::isLetterOrDigit) }.ifEmpty { listOf(text) }
}

internal object StudioSpeech {
    const val defaults=""
    // Only a currency sign or an explicit amount unit qualifies. Never parse a
    // suffix of a longer decimal, version, percentage or multiplier as money.
    private val amount=Regex(
        """(人民币|[¥￥])\s*([0-9]+(?:,[0-9]{3})*)\.([0-9]{1,2})(?![0-9]|[.][0-9]|\s*[%％倍折xX×])(?:\s*(?:元钱?|块钱?))?|(?<![0-9A-Za-z_.])([0-9]+(?:,[0-9]{3})*)\.([0-9]{1,2})\s*(?:元钱?|块钱?)(?!素|件|组|旦|宵)"""
    )
    fun keepAmountTogether(text:String,start:Int,cut:Int):Int {
        // Check just the neighbourhood of this boundary. Scanning the
        // remaining manuscript again at each cut is quadratic on long input.
        val from=maxOf(start,cut-48)
        val sample=text.substring(from,minOf(text.length,cut+48))
        if('.' !in sample)return cut
        val match=amount.findAll(sample).firstOrNull { from+it.range.last>=cut }?:return cut
        return (from+match.range.first).takeIf { it>start && it<cut }?:cut
    }
    fun spokenPrices(text:String):String {
        if('.' !in text)return text
        return amount.replace(text) { match ->
            val g=match.groupValues
            val whole=g[2].ifEmpty { g[4] }.replace(",","")
            val fraction=g[3].ifEmpty { g[5] }.trimEnd('0')
            whole+"块"+when {
                fraction.length<2 -> fraction
                fraction[0]=='0' -> "零"+fraction[1]+"分"
                else -> fraction[0]+"毛"+fraction[1]+"分"
            }
        }
    }
    // Literal delimiters only. Do not compile a template expression on the
    // startup path: Android ICU rejects a bare closing brace accepted on JDK.
    fun chooseWords(template:String,combination:Int?=null):String = buildString {
        var cursor=combination?:0
        var start=0
        while(start<template.length){
            val open=template.indexOf('{',start)
            val close=if(open<0)-1 else template.indexOf('}',open+1)
            if(close<0){append(template.substring(start));break}
            append(template.substring(start,open))
            val group=template.substring(open+1,close)
            val choices=group.split('|').map { it.trim() }.distinct()
            if('{' !in group && '|' in group && choices.none { it.isEmpty() }){
                append(if(combination==null)choices.random() else choices[cursor%choices.size])
                cursor/=choices.size
            }
            else append(template.substring(open,close+1))
            start=close+1
        }
    }
    private val spaces=Regex("""(?<=[\u3400-\u9fff])[\s\p{Z}]+(?=\p{Nd})|(?<=\p{Nd})[\s\p{Z}]+(?=[\u3400-\u9fff])""")
    private val sep=Regex("""->|→|=|：""")
    fun render(text:String, dictionary:String=defaults):String {
        val pairs=linkedMapOf<String,String>()
        dictionary.lineSequence().map { it.trim() }.filterNot { it.startsWith("#") }.forEach {
            val p=it.split(sep,limit=2).map(String::trim)
            if(p.size==2 && p.all(String::isNotEmpty)) pairs[p[0]]=p[1]
        }
        // Longest literal match first. Never pass replacement text through the dictionary again.
        val cleaned=spaces.replace(text,"")
        if(pairs.isEmpty())return spokenPrices(cleaned)
        val pattern=Regex(pairs.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) })
        return spokenPrices(pattern.replace(cleaned) { pairs.getValue(it.value) }.replace(spaces,""))
    }
}
