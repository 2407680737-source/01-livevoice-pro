// 构建 108 的测试节选，仅包含分段、顺序、公屏、短答、音量及错误脱敏检查。
package com.livevoice.studio

fun main(){
    for(len in listOf(1,6,50,179,180,181,360,501,1200)){
        val paragraph=("开场。中间，其他说明！结尾？".repeat(120)).take(len)
        val parts=splitLiveText(paragraph)
        check(parts.all { it.length<=180 } && parts.joinToString("")==paragraph){parts}
        if(len<=180)check(parts.size==1)
    }
    val one="甲".repeat(99)+"。"
    val two="乙".repeat(90)+"。"
    check(splitLiveText(one+two)==listOf(one,two))
    check(splitLiveText("甲".repeat(178)+"123.4单位").last()=="123.4单位")

    check(StudioSpeech.render("解决方案","方案->房案\n解决方案->说法\n说法->另外")=="说法")
    check((1..120).map{StudioSpeech.chooseWords("{甲|乙|丙}与{一|二}")}.toSet().size==6)

    for(n in 1..5)for(r in listOf(false,true)) {
        val o=StudioOrder(n,r);o.firstPrepared()
        repeat(200){
            val a=(1..3).map{o.peek(it)}
            o.advance()
            check(o.current==a[0] && o.peek(1)==a[1] && o.peek(2)==a[2])
        }
    }
    check(PublicChat.parse("示例观众 来了")==PublicChat.Row("welcome","示例观众"))
    check(PublicChat.parse("示例观众：我来了")?.type=="comment")
    check(PublicChat.parse("示例观众：位置在哪儿")?.body=="位置在哪儿")
    check(PublicChat.strongQuestion("位置在哪儿") && !PublicChat.strongQuestion("导航"))
    check(PublicChat.parse("位置在哪儿",true)?.body=="位置在哪儿")
    check(PublicChat.parse("昵称 关注了主播")?.type=="follow")
    check(PublicChat.parse("昵称 点赞了")?.type=="like")
    check(PublicChat.parse("昵称：我给你点赞了")?.type=="comment")
    check(PublicChat.parse("12:23")==null)
    check(PublicChat.parse("系统公告：欢迎")==null)
    check(PublicChat.combine(listOf("Lv.9","示例观众","：","位置在","哪儿"),true)=="示例观众：位置在哪儿")
    check(PublicChat.combine(listOf("阿甲","来了"),true)=="阿甲 来了")
    check(PublicChat.combine(listOf("阿甲","位置在哪儿"),false)=="阿甲：位置在哪儿")
    check(StudioReply.key(" 请问位置在哪儿呀？")==StudioReply.key("位置在哪儿"))
    check(StudioReply.spoken("怎么走","从2号口出来。","路线：从 2 号口出来。")=="从2号口出来。")
    check(StudioReply.spoken("营业时间","每天10点开始。","营业时间 10:00 起")=="每天10点开始。")
    check(StudioReply.spoken("规格","有21个。","规格 121个","shop")=="规格 121个。")

    check("10:00" in StudioReply.spoken("几点开门","这个要先跟店里核实。","营业时间 10:00 起"))
    check(!StudioReply.spoken("你是谁","我是 AI 助手","").contains("助手"))
    check(StudioReply.wrap("前缀{answer}","长".repeat(50)).length==50)
    check("不支持" in StudioReply.spoken("能退吗","支持随时退。","不支持随时退。"))
    check("未核销" in StudioReply.spoken("能退吗","能随时退。","未核销时可以随时退。"))
    check(StudioReply.spoken("能退吗","未核销时可以随时退。","未核销时可以随时退。")=="未核销时可以随时退。")
    val x=ShortArray(32000){if(it%2==0)30000 else -30000}
    SpokenLevel.balance(x,16000,1,1f)
    check(x.first().toInt()==0 && x.last().toInt()==0 && x.max()<30000)

    val secret=playbackFailure("云端",IllegalStateException("HTTP 503 token=EXAMPLE_TOKEN https://example.invalid/account"))
    check("503" in secret && "EXAMPLE_TOKEN" !in secret && "example.invalid" !in secret)

}
