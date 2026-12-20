package com.livevoice.studio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors
import java.util.concurrent.CancellationException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** All state transitions, including capture callbacks, are serialized on the main looper. */
internal class DualStudio(
    context: Context, private val audio: StudioAudio,
    private val bed: AudioQueuePlayer, private val spot: AudioQueuePlayer,
    private val notify: (JSONObject)->Unit, private val begin: (AirOptions)->Unit,
    private val finish: ()->Unit, private val delivered: (String,Boolean)->Unit
) {
    private val ui=Handler(Looper.getMainLooper())
    private val prep=Executors.newSingleThreadExecutor()
    private val author=Executors.newSingleThreadExecutor()
    private val remote=Executors.newFixedThreadPool(3)
    // Lower-priority social speech must not occupy both insert slots or
    // prevent a question from reaching the language model immediately.
    private val answers=ThreadPoolExecutor(2,2,0L,TimeUnit.MILLISECONDS,ArrayBlockingQueue(1),
        ThreadPoolExecutor.DiscardOldestPolicy())
    // Submit at most ONE worker. Arrivals replace a slot on the UI thread,
    // never enqueue tasks or recordings behind each other.
    private val greeter=Executors.newSingleThreadExecutor()
    private var welcomeBusy=false
    private var latestWelcome:Welcome?=null
    private val welcomedUsers=LinkedHashMap<String,Long>(256,0.75f,true)
    private var lastArrivalMs=0L
    private var startedWall=0L
    private val notices=java.util.concurrent.Semaphore(1,true)
    private val replies=ReplyPool(context,audio)
    private val reserve=ParagraphReserve(context,audio.scope)
    private val pool=NarrationPool(context,audio.scope)
    private var localTakes=0
    // One serial narration lane, independent of live interactions.
    private var narrator=Executors.newSingleThreadExecutor()
    private val insertSlots=java.util.concurrent.Semaphore(2,true)
    @Volatile private var revision=0L
    @Volatile private var session=0L
    private var tag=0
    private var plan:StudioPlan?=null
    private var checking=false
    private var disposed=false
    private lateinit var order:StudioOrder
    private lateinit var options:AirOptions
    val running get()=session>0
    @Volatile private var paused=false
    private val guard=ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy=true }
    private var checks:ScheduledFuture<*>?=null
    private val recoveryPosted=AtomicBoolean(false)
    @Volatile private var healthyUntil=0L
    private var firstMs=-1L
    private var started=0L
    private var mainPlaying=false
    @Volatile private var mainSerial=0L
    private var nextAt=0L
    private val advance=Runnable { dispatch() }
    private var welcomed=0
    private var answered=0
    private var seen=0
    @Volatile private var liveWelcome=false
    @Volatile private var liveChat=false
    @Volatile private var liveClock=false
    private var count=0
    private var inserts=0
    private var pauseStart=0L
    private var loopTime=0L
    @Volatile private var latestQuestion:Question?=null
    private var newestQuestionMs=0L
    private val jobs=mutableSetOf<String>()
    private lateinit var social:StudioInteraction
    private var mainAudible=false
    private var fade:Runnable?=null
    private var fadeOut=false
    private var gain=1f
    private val openReviews=mutableSetOf<String>()
    private var reviewSequence=0L
    private val recent=linkedMapOf<String,Long>()
    private val pending=mutableListOf<Insert>()
    private var playing:Insert?=null
    private var mainText=""
    private var lineIndex=0
    private var linesPlayed=0
    // A request belongs to one occurrence of a line. Even identical neighbouring
    // lines and one-line loops receive distinct requests and temporary files.
    private class NextLine(val part:Int,val index:Int,private val original:List<String>,private val voice:StudioSound,
                           @Volatile var take:NarrationPool.Take?=null){
        val chunks get()=take?.chunks?:original
        val sound get()=take?.sound?:voice
        val text get()=chunks[index]
        val last get()=index==chunks.lastIndex
        @Volatile var cancelled=false
        private var abort:(()->Unit)?=null
        @Synchronized fun bind(cancel:()->Unit){
            if(cancelled)cancel() else abort=cancel
        }
        @Synchronized fun cancel(){
            cancelled=true
            abort?.invoke()
            abort=null
        }
        var file:File?=null
        var error:String?=null
        var temporary=false
        var backup=false
        var fromPool=false
        var missingBackup=false
        var backupWriteFailed=false
        var backupText:String?=null
        var requestedAt=0L
    }
    // Only the UI looper owns this slot. During playout it holds exactly
    // one successor. At handoff that same object becomes the current head.
    private var upcoming:NextLine?=null
    private data class Insert(val kind:String,val rank:Int,val text:String,val file:File,
                              val at:Long,val personal:Boolean,val minute:Long=0L,val pattern:String="",val reviewId:String="",
                              val question:Question?=null)
    // Capture age survives queueing, the model call, synthesis and the fade.
    // A late worker cannot publish after a newer eligible question replaces it.
    private class Question(val id:String,val capturedAtMs:Long,val enqueuedAt:Long,val initialAge:Long) {
        val capturedTick=enqueuedAt-initialAge
        private var cancelled=false
        private var abort:(()->Unit)?=null
        fun expired()=SystemClock.elapsedRealtime()-capturedTick>QUESTION_TTL ||
            System.currentTimeMillis()-capturedAtMs !in 0L..QUESTION_TTL
        @Synchronized fun bind(stop:()->Unit){
            if(cancelled || expired())stop() else abort=stop
        }
        @Synchronized fun cancel(){
            cancelled=true
            abort?.invoke()
            abort=null
        }
    }
    private companion object { const val QUESTION_TTL=20_000L }
    private val questionDeadline=Runnable {
        pruneQuestion()
        if(running && !paused)dispatch()
    }
    private fun current(q:Question)=latestQuestion===q && running && liveChat && !paused && !q.expired()
    private fun dropQuestion(reason:String){
        val old=latestQuestion?:return
        latestQuestion=null
        ui.removeCallbacks(questionDeadline)
        old.cancel()
        reviewed(old.id,"跳过 · "+reason)
        val iterator=pending.iterator()
        while(iterator.hasNext()){
            val item=iterator.next()
            if(item.question===old){iterator.remove();discard(item)}
        }
    }
    private fun pruneQuestion(){
        if(latestQuestion?.expired()==true)dropQuestion("问题已超过 20 秒")
    }
    private fun stale(x:Insert):Boolean = if(x.rank==0)x.question?.let { !current(it) }?:true
        else now()-x.at>120_000L
    private class Welcome(val key:String,val nick:String,val capturedAtMs:Long,val capturedTick:Long){
        var ready:Insert?=null
        @Volatile var cancelled=false
        private var abort:(()->Unit)?=null
        @Synchronized fun bind(cancel:()->Unit){
            if(cancelled)cancel() else abort=cancel
        }
        @Synchronized fun cancel(){
            cancelled=true
            abort?.invoke()
            abort=null
        }
        fun expired():Boolean {
            val age=System.currentTimeMillis()-capturedAtMs
            return age>15_000L || age<0 || SystemClock.elapsedRealtime()-capturedTick>15_000L
        }
    }
    private fun now()=SystemClock.elapsedRealtime()
    private fun event(name:String, message:String="", extra:JSONObject=JSONObject()) {
        if(disposed)return
        notify(extra.put("event",name).put("message",message).put("tag",tag))
    }
    private fun trace(s:String){ if(BuildConfig.DEBUG) Log.i("DuoPlayback",s) }
    private fun describe() = JSONObject().put("playing",running).put("paused",paused)
        .put("segment",if(running)(order.current)+1 else 0).put("round",if(running)order.round else 0)
        .put("main",mainText).put("insert",playing?.text?:"").put("channel",playing?.kind?:"主讲")
        .put("elapsed",if(running)(if(paused)pauseStart else now())-started-loopTime else 0)
        .put("played",count).put("interrupts",inserts).put("first",firstMs)
        .put("localTakes",localTakes)
        .put("line",lineIndex+1).put("spokenLines",linesPlayed)
        .put("waiting",running && !mainPlaying && nextAt<=now() && playing==null)
        .put("welcomed",welcomed).put("answered",answered).put("arrivals",seen)
    private fun show(message:String="")=event("air",message,describe())
    fun command(raw:String) {
        if(disposed)return
        var stage="读取播报命令"
        try {
            val msg=JSONObject(raw)
            val cmd=msg.getString("op")
            stage=when(cmd){
                "start"->"开播配置"
                "skip"->"切换主讲"
                "pause","resume"->"暂停或继续"
                "stop"->"结束播报"
                "restore","prepare"->"固定短答"
                else->"播报控制"
            }
            when(cmd) {
                "manuscript" -> {
                    val request=msg.getJSONObject("request")
                    val id=request.getString("id")
                    val action=request.getString("action")
                    author.execute {
                        val response=runCatching {
                            check(audio.allowed()){"账号已变更，请重新登录"}
                            audio.manuscript(request)
                        }.getOrElse { e->JSONObject().put("ok",false)
                            .put("error",e.message?.take(120)?:"生稿服务暂不可用") }
                        ui.post { event("manuscript","",response.put("id",id).put("action",action)) }
                    }
                }
                "clearPool" -> {
                    if(running || checking)return event("pool","请先结束播报")
                    narrator.execute {
                        val done=pool.clear() and reserve.clear()
                        ui.post { event("pool",if(done)"已清理本账号的主讲缓存和兜底备份，固定短答已保留" else "部分缓存未清理，请稍后再试") }
                    }
                }
                "init" -> {
                    event("init","",JSONObject().put("scope",studioHash(audio.scope)).put("voices",JSONObject(audio.voices)))
                    if(running)show()
                }
                "reset" -> if(!running){cancelPrep();tag=msg.getInt("tag")}
                "prepare","restore" -> if(!running) {
                    cancelPrep()
                    tag=msg.getInt("tag")
                    val plan=StudioPlan.read(msg,audio.voices.keys)
                    prepare(plan,cmd=="prepare")
                }
                "start" -> if(!running && lease.isEmpty()) {
                    tag=msg.getInt("tag")
                    val fresh=StudioPlan.read(msg,audio.voices.keys)
                    val config=AirOptions.read(msg)
                    if(config.chat && fresh.answers.isNotEmpty()) {
                        check(fresh.reply==plan?.reply && fresh.answers==plan?.answers &&
                            fresh.answers.all{ replies.path(fresh.reply,it).isFile }) { "请在素材页准备固定短答语音" }
                    }
                    revision++
                    checking=false
                    ui.removeCallbacks(beat)
                    plan=fresh
                    checkAccount(config)
                }
                "skip" -> if(running && !paused && playing==null && firstMs>=0) {
                    nextParagraph()
                    dispatch()
                }
                "switches" -> if(running) {
                    liveChat=msg.optBoolean("chat")
                    if(!liveChat)dropQuestion("答疑关闭")
                    liveWelcome=msg.optBoolean("welcome")
                    if(!liveWelcome)dropWelcome()
                    val range=ClockRange.read(msg)
                    liveClock=range!=null
                    if(range!=options.clock){
                        options=options.copy(clock=range)
                        scheduleClock()
                    }
                    dispatch()
                    show()
                }
                "quick" -> if(running && !paused && !busy("快捷插话")) {
                    val line=StudioSpeech.chooseWords(msg.optString("text").trim())
                    if(line.length in 1..80 && !options.blocked(line))cloudInsert("快捷插话",1,line)
                }
                "pause" -> pause()
                "resume" -> resume()
                "stop" -> stop()
                "comment" -> if(running) receive("comment",msg.optString("viewer","本机"),msg.optString("text"),real=false)
            }
        } catch(e:Exception) {
            val reason=playbackFailure(stage,e)
            if(running)stop(reason) else event("error",reason)
        }
    }
    private fun cancelPrep(){
        if(!running && lease.isNotEmpty())releaseLease()
        revision++
        plan=null
        checking=false
        ui.removeCallbacks(beat)
        bed.stop()
        spot.stop()
    }
    private fun prepare(p:StudioPlan,generate:Boolean) {
        val ticket=revision
        val valid={ticket==revision && audio.allowed() && !Thread.currentThread().isInterrupted}
        val total=p.answers.size
        event("progress",if(generate)"正在预合成" else "正在核对固定短答",JSONObject().put("done",0).put("total",total))
        prep.execute {
            var done=0
            try {
                check(valid()) { "请先登录" }
                for((i,t) in p.answers.withIndex()){
                    if(!valid())throw CancellationException()
                    // Keep all verified files, but only a small hot set of PCM.
                    val ready=replies.prepare(p.reply,t,spot,i<6,generate,valid=valid)
                    if(!ready) {
                        ui.post{ if(ticket==revision)event("missing","请先准备本机固定短答") }
                        return@execute
                    }
                    done=i+1
                    val n=done
                    ui.post{ if(ticket==revision)event("progress",if(generate)"正在预合成" else "核对固定短答",
                        JSONObject().put("done",n).put("total",total)) }
                }
                check(valid())
                ui.post {
                    if(ticket!=revision)return@post
                    if(!audio.allowed()){event("error","账号已变更，请重新登录");return@post}
                    plan=p
                    event("ready","",JSONObject().put("count",p.texts.size).put("answers",p.rules.size))
                }
            } catch(e:Exception){
                val prefix=if(done<total)"第 "+(done+1)+" 条未就绪。" else ""
                val why=when(e) {
                    is IllegalStateException,is IllegalArgumentException -> e.message?.take(64)
                    else -> null
                } ?: "请检查网络和剩余空间后重试"
                ui.post { if(ticket==revision)event("error",prefix+why) }
            }
        }
    }

    // Authorization is independent of the narrator generation. A watchdog
    // rebuild never creates a second charge or resets the five-minute timer.
    private val accounts=Executors.newSingleThreadExecutor()
    private var lease=""
    private var ending=false
    private var leaseUntil=0L
    private var dueReason=""
    private val deadline=Runnable { if(running)endSoft(dueReason) }
    private val beat=Runnable { if(running && !ending && !checking)checkAccount(null) }
    private fun releaseLease(){
        val id=lease
        lease=""
        audio.broadcastId=""
        checking=false
        ending=false
        ui.removeCallbacks(beat)
        ui.removeCallbacks(deadline)
        if(id.isNotEmpty())accounts.execute { runCatching { audio.access(id,"end") } }
    }
    private fun endSoft(reason:String) {
        if(ending || !running)return
        ending=true
        cancelRamp()
        ui.removeCallbacks(advance)
        ui.removeCallbacks(beat)
        ui.removeCallbacks(clock)
        dropPending()
        val id=lease
        var step=0
        val from=gain
        val task=object:Runnable {
            override fun run(){
                if(!running || id!=lease)return
                val factor=(1f-(++step)/10f).coerceAtLeast(0f)
                runCatching { bed.transitionGain(from*factor);spot.transitionGain(factor) }
                if(step<10)ui.postDelayed(this,20) else stop(reason)
            }
        }
        task.run()
    }
    private fun checkAccount(open:AirOptions?){
        if(disposed || checking || ending)return
        if(open!=null)lease=java.util.UUID.randomUUID().toString().replace("-","")
        val id=lease
        val ticket=revision
        checking=true
        accounts.execute {
            val sent=now()
            val reply=runCatching { audio.access(id,if(open==null)"beat" else "start") }.getOrNull()
            ui.post {
                if(disposed || lease!=id || ticket!=revision || ending)return@post
                checking=false
                fun refuse(reason:String){
                    if(running)endSoft(reason) else {releaseLease();event("error",reason)}
                }
                if(!audio.allowed())return@post refuse("登录状态已变更，请重新登录")
                if(reply==null){
                    if(open==null && now()+1000L<leaseUntil){
                        ui.postDelayed(beat,4_000L)
                        return@post
                    }
                    return@post refuse("无法校验播报授权，请检查网络")
                }
                if(!reply.optBoolean("ok") || reply.optBoolean("shouldStop"))
                    return@post refuse(reply.optString("error","账号校验未通过"))
                val account=reply.optJSONObject("account")?:return@post refuse("未收到账号状态")
                val serverNow=reply.optLong("serverNow")
                val balance=account.optLong("availableMs")
                val effective=minOf(balance,account.optLong("expiresAt")-serverNow)
                if(serverNow<=0 || effective<=0)return@post refuse("账号已到期或可用播报时长不足，请先续费")
                leaseUntil=sent+minOf(effective,reply.optLong("until")-serverNow,330_000L)
                val remaining=leaseUntil-now()
                if(remaining<=0)return@post refuse("本次播报授权已过期，请重新开播")
                dueReason=if(effective<=330_000L)"可用播报时长已用完或账号已到期，请续费"
                    else "网络中断，播报授权未能续期"
                audio.broadcastId=id
                ui.removeCallbacks(deadline)
                ui.postDelayed(deadline,remaining)
                ui.removeCallbacks(beat)
                ui.postDelayed(beat,(sent+300_000L-now()).coerceAtLeast(1))
                event("balance","",JSONObject().put("account",account).put("meta",reply.optJSONObject("meta")))
                if(open!=null){
                    var stage="启动播报"
                    try{start(open){ stage=it }}
                    catch(e:Exception){refuse(playbackFailure(stage,e))}
                }
            }
        }
    }
    private fun start(cfg:AirOptions,phase:(String)->Unit) {
        val p=checkNotNull(plan)
        val at=now()
        check(audio.allowed()) { "账号已变更，请重新登录" }
        lineIndex=0;linesPlayed=0;localTakes=0
        options=cfg
        nextAt=0L;seen=0;welcomed=0;answered=0
        liveChat=cfg.chat;liveWelcome=cfg.welcome;liveClock=cfg.clock!=null
        order=StudioOrder(p.texts.size,cfg.shuffle)
        if(cfg.shuffle && order.current!=0) {
            // Start with the opening passage even with shuffled playback.
            // Each following round is an independent permutation.
            order.firstPrepared()
        }
        startedWall=System.currentTimeMillis()
        newestQuestionMs=0L
        lastArrivalMs=0L
        welcomedUsers.clear()
        dropWelcome()
        started=at;loopTime=0;firstMs=-1;count=0;inserts=0
        phase("准备互动")
        social=StudioInteraction(cfg.interaction)
        phase("切换语音会话")
        session=SystemClock.elapsedRealtimeNanos().coerceAtLeast(1)
        audio.changeSession(session)
        paused=false;recent.clear()
        phase("启动后台播报")
        begin(cfg)
        startWatchdog()
        phase("申请首段")
        trace("start elapsed=$started segments="+p.texts.size)
        playMain()
        phase("设置直播计时")
        ui.postDelayed(firstWait,3_000)
        scheduleClock()
    }

    private val firstWait=Runnable {
        if(running && !paused && firstMs<0 && !mainPlaying)show("正在合成主讲，完成后自动开播")
    }
    private fun stalled(at:Long):Boolean = running && !paused &&
        at-maxOf(healthyUntil,bed.lastOutputMs,spot.lastOutputMs)>SpeechReliability.WATCHDOG_MS

    private fun startWatchdog(){
        checks?.cancel(false)
        healthyUntil=now()
        checks=guard.scheduleAtFixedRate({
            val epoch=session
            val observed=mainSerial
            if(epoch!=0L && stalled(now()) && recoveryPosted.compareAndSet(false,true)){
                // Sample outside the WebView and UI looper. Recheck the live
                // generation and the physical heads before changing any state.
                ui.postAtFrontOfQueue {
                    try {
                        if(session==epoch && mainSerial==observed && stalled(now()))recoverPlayback()
                    } catch(e:Exception){
                        stop(playbackFailure("恢复播报",e))
                    } finally { recoveryPosted.set(false) }
                }
            }
        },5L,5L,TimeUnit.SECONDS)
    }
    private fun normalGap(){
        nextAt=now()+options.drawGap()
        healthyUntil=nextAt
    }
    private fun recoverPlayback(){
        if(!audio.allowed())return stop("账号已变更")
        healthyUntil=now()
        // During an insert the order already points at the next untouched
        // paragraph. A lost insert completion must not skip a second one.
        val advanceOrder=playing==null
        val headAlreadyConsumed=mainPlaying
        ++mainSerial
        session=SystemClock.elapsedRealtimeNanos().coerceAtLeast(1)
        ui.removeCallbacks(advance)
        finishWelcomeWait()
        dropWelcome()
        welcomeBusy=false
        cancelRamp()
        dropQuestion("正在恢复播报")
        audio.changeSession(session)
        narrator.shutdownNow()
        narrator=Executors.newSingleThreadExecutor()
        bed.rebuildOutput()
        spot.rebuildOutput()
        mainPlaying=false
        resetTransition()
        discard(playing)
        playing=null
        pending.forEach(::discard)
        pending.clear()
        openReviews.toList().forEach { reviewed(it,"跳过 · 正在恢复播报") }
        jobs.clear()
        if(advanceOrder){
            if(!headAlreadyConsumed)dropPending()
            order.advance()
        }
        trimToOpening()
        // Only a verified file survives the epoch change. Any in-flight
        // requests and continuations of the old passage must be abandoned.
        if(upcoming?.file?.isFile!=true)dropPending()
        lineIndex=0
        mainText=""
        nextAt=0L
        show("音频未推进，已重建播放器，从第 "+(order.current+1)+" 段开头继续")
        playMain()
    }

    // Invalidate the unfinished occurrence, including later chunks of a
    // split passage. Keep any prepared opening of the *next* occurrence.
    private fun nextParagraph(){
        ui.removeCallbacks(advance)
        ++mainSerial
        if(mainPlaying)bed.cutOutput() else dropPending()
        mainPlaying=false
        resetTransition()
        lineIndex=0
        nextAt=0L
        // Give the new head its own deadline even after a previous timeout.
        // Polling or repeated dispatches must never extend this timestamp.
        healthyUntil=now()
        mainText=""
        order.advance()
        trimToOpening()
        if(upcoming==null)plan?.let { requestLine(opening(it,order.current)) }
    }
    private fun trimToOpening(){
        val head=upcoming?:return
        if(head.part!=order.current || head.index!=0)dropPending()
    }
    private fun forget(file:File?){
        if(file!=null){bed.forget(file);file.delete()}
    }
    private fun dropPending(){
        val ticket=upcoming?:return
        upcoming=null
        ticket.cancel()
        forget(ticket.file)
    }

    private fun opening(p:StudioPlan,part:Int):NextLine {
        val passage=StudioSpeech.chooseWords(p.texts[part])
        return NextLine(part,0,splitLiveText(passage),p.sound())
    }
    private fun prefetchOne(p:StudioPlan,current:NextLine) {
        if(upcoming!=null || !mainPlaying)return
        val next=if(current.last)opening(p,order.peek(1))
            else NextLine(current.part,current.index+1,current.chunks,current.sound,current.take)
        requestLine(next)
    }
    private fun requestLine(ticket:NextLine) {
        if(!running || ending || upcoming!=null)return
        val p=plan?:return
        upcoming=ticket
        val epoch=session
        fun valid()=session==epoch && !ticket.cancelled && audio.allowed()
        narrator.execute {
            if(ticket.cancelled || session!=epoch)return@execute
            val requestStart=now()
            var output:File?=null
            var error:String?=null
            var temporary=false
            var offline=false
            var saved=true
            var backupText:String?=null
            if(p.pool && ticket.index==0)ticket.take=runCatching { pool.choose(p,ticket.part) }.getOrNull()
            val key=reserve.key(p,ticket.part,ticket.chunks,ticket.index)
            val take=ticket.take
            var local=false
            try{
                check(valid()) { "账号已变更" }
                if(take?.cached==true){
                    output=pool.copy(take,ticket.index,bed)
                    local=output!=null
                }
                if(!local){
                    if(!valid())throw CancellationException()
                    val file=audio.voice(ticket.sound,ticket.text,epoch,ticket::bind)
                    output=file
                    if(!valid())throw CancellationException()
                    bed.requireClip(file,ticket.text,true)
                    saved=if(take!=null && !take.cached)pool.store(take,ticket.index,file,::valid)
                        else reserve.remember(key,file,::valid)
                }
            }catch(e:Exception){
                val stage=if(output!=null)"音频解码" else "云端合成或写入"
                forget(output)
                if(e is BroadcastDenied){
                    ui.post { if(session==epoch)endSoft(e.message?:"授权失效") }
                    return@execute
                }
                output=null
                // Temporary does not necessarily mean disconnected. Only the
                // total deadline or a transport failure permits a local copy.
                temporary=SpeechReliability.temporary(e)
                offline=e is LiveTtsUnavailable && e.transportFailure
                if(offline && valid()){
                    if(p.pool && ticket.index==0){
                        val prior=runCatching { pool.choose(p,ticket.part,true) }.getOrNull()
                        if(prior!=null){
                            output=pool.copy(prior,0,bed)
                            if(output!=null){ticket.take=prior;backupText=ticket.text;local=true}
                        }
                    }
                    if(output==null){
                        val backup=reserve.take(key,bed,::valid)
                        output=backup?.file
                        backupText=backup?.words
                    }
                }
                if(output==null)error=playbackFailure(stage,e)
            }
            ui.post {
                if(session!=epoch || ticket.cancelled || upcoming!==ticket){forget(output);return@post}
                if(!audio.allowed()){forget(output);stop("账号已变更");return@post}
                ticket.file=output
                ticket.fromPool=local
                ticket.error=error
                ticket.temporary=temporary
                ticket.backup=backupText!=null
                ticket.backupText=backupText
                ticket.backupWriteFailed=!saved
                ticket.missingBackup=offline && output==null
                ticket.requestedAt=requestStart
                if(!mainPlaying)dispatch()
            }
        }
    }

    // A pending prefetch is joined, never resubmitted. Only the UI looper
    // may consume a ticket, advance the order, or react to its failure.
    private fun playMain(){
        if(!running || ending || paused || playing!=null || mainPlaying)return
        if(now()>=leaseUntil)return endSoft(dueReason)
        ui.removeCallbacks(advance)
        if(!audio.allowed())return stop("账号已变更")
        val p=plan?:return stop("请重新载入主讲稿")
        val part=order.current
        if(upcoming==null)requestLine(opening(p,part))
        val item=upcoming?:return
        if(item.part!=part || item.index!=lineIndex)return stop("主讲顺序发生变化，请重新开播")
        mainText=item.backupText?:item.text
        if(nextAt>now()){ui.postDelayed(advance,(nextAt-now()).coerceAtLeast(1));return}
        item.error?.let {
            if(!item.temporary)return stop("第 "+(part+1)+" 段第 "+(lineIndex+1)+" 部分 · "+it)
            val reason=if(item.missingBackup)"没有匹配的本机备份" else "合成或解码未完成"
            show("第 "+(part+1)+" 段"+reason+"，已跳过 · "+it)
            nextParagraph()
            // Bound fast failures on a disconnected device. A request which
            // already spent its budget never waits for a second attempt.
            nextAt=item.requestedAt+350L
            ui.post(advance)
            return
        }
        val file=item.file
        if(file==null){
            show()
            return
        }
        upcoming=null
        val epoch=session
        val serial=++mainSerial
        val last=item.last
        mainAudible=false
        mainPlaying=true
        bed.playFile(file,true,1f,waitForDrain=true,onAdvancing={
            if(session==epoch && mainSerial==serial){
                if(firstMs<0) {
                    firstMs=now()-started
                    ui.removeCallbacks(firstWait)
                    trace("main_head_advanced ms=$firstMs")
                }
                mainAudible=true
                if(item.fromPool && item.index==0)localTakes++
                show(when {
                    item.backup -> "合成超时或断网，正在播放本段本机备份"
                    item.backupWriteFailed -> "本段正常播出，备份未写入，请检查手机存储空间"
                    else -> ""
                })
                if(pending.isNotEmpty() || latestWelcome!=null)dispatch()
            }
        }) { ok,err ->
            if(session==epoch && mainSerial==serial) {
                if(!ok){
                    show("主讲输出异常，跳到下一段 · "+err.ifBlank { "播放器未返回错误码" })
                    nextParagraph()
                    dispatch()
                }
                else {
                    ++mainSerial
                    mainPlaying=false
                    resetTransition()
                    delivered("main",item.backup || item.fromPool);linesPlayed++
                    if(last){
                        count++;lineIndex=0
                        order.advance()
                    }else lineIndex++
                    // The writer confirmed that the playback head passed the final frame.
                    normalGap()
                    dispatch()
                }
            }
        }
        prefetchOne(p,item)
        show()
    }
    private fun scheduleClock(){
        ui.removeCallbacks(clock)
        if(running&&!paused)options.clock?.let{ui.postDelayed(clock,it.drawMs())}
    }
    private val clock=object:Runnable {
        override fun run(){
            if(!running||paused||!liveClock)return
            queueClock()
            scheduleClock()
        }
    }
    private fun busy(kind:String)=kind in jobs || pending.any { it.kind==kind } || playing?.kind==kind
    private fun queueClock(){
        if(!liveClock || busy("报时"))return
        cloudInsert("报时",4,social.make("报时","",now()))
    }

    // Only real comments get history IDs. Both capture paths arrive on the
    // main looper. Update the original row instead of appending a second one.
    private fun reviewed(id:String,status:String,reply:String="",latency:Long=-1L){
        if(id.isEmpty() || !openReviews.remove(id))return
        event("review",status,JSONObject().put("id",id).put("reply",reply).put("latency",latency))
    }
    fun receive(type:String,viewer:String,raw:String,real:Boolean=true,capturedAtMs:Long=System.currentTimeMillis()) {
        // Also guard messages from a web capture attached before this broadcast.
        if(real && running && (capturedAtMs<startedWall || now()-started<2000L))return
        val comment=type=="comment" || type=="chat"
        val q=raw.trim().take(150)
        val id=if(real && comment)"${System.currentTimeMillis()}-${++reviewSequence}" else ""
        val blocked=running && options.interaction.reject(viewer,q)
        if(id.isNotEmpty()){
            openReviews.add(id)
            event("review","处理中",JSONObject().put("id",id).put("user",viewer.take(48))
                .put("body",if(blocked)"已过滤" else q).put("new",true))
        }
        fun skip(reason:String)=reviewed(id,"跳过 · "+reason)
        if(!running)return skip("未开播")
        if(paused)return skip("已暂停")
        if(!audio.allowed())return skip("账号状态已变更")
        val p=plan?:return skip("未加载素材")
        val cfg=options.interaction
        if(options.ignores(viewer))return skip("忽略昵称")
        if(blocked)return skip("弹幕违禁词")
        val at=now()
        val kind=when(type){
            "welcome","enter"->"迎新"
            "follow"->"关注感谢"
            "like"->"点赞感谢"
            else->null
        }
        recent.entries.removeAll { at-it.value>=30_000L }
        val nick=StudioInteraction.nickname(viewer).takeUnless {
            options.blocked(it) || cfg.reject(it,"") || StudioReply.unsafe(it) ||
                Regex("\\d{6}|微信|加群|客服|官方|刷单|价格|打折|\\d+[元块]|管理员|VX",RegexOption.IGNORE_CASE).containsMatchIn(it)
        }.orEmpty()
        if(kind=="迎新"){
            arrive(viewer,nick,capturedAtMs)
            return
        }
        if(kind!=null){
            val key=kind+"|"+viewer.trim()
            if(key in recent)return
            recent[key]=at
            val rank=if(kind=="关注感谢")2 else 3
            if(!enabled(kind,rank) || busy(kind) || !social.canThank(kind,at))return
            val pattern=social.make(kind,nick,at)
            if(options.blocked(pattern))return
            markSocial(kind,at)
            cloudInsert(kind,rank,pattern)
            return
        }
        if(!comment)return
        if(!liveChat)return skip("答疑关闭")
        if(q.isBlank() || StudioReply.unsafe(q))return skip("空白或诱导信息")
        val local=p.match(q)
        val normalized=StudioReply.key(q)
        if(normalized.isEmpty())return skip("无有效内容")
        val key=if(local!=null)"fixed|"+local else "question|"+normalized
        if(key in recent)return skip("重复问题已合并")
        val words=local?.let(StudioSpeech::chooseWords)
        if(words!=null && options.blocked(words))return skip("话术拦截")
        val file=words?.let { replies.path(p.reply,it) }
        if(file!=null && !file.isFile && local in p.answers)return skip("短答文件缺失")
        val age=System.currentTimeMillis()-capturedAtMs
        if(age !in 0L..QUESTION_TTL)return skip("问题已超过 20 秒")
        // Both capture paths emit the bottom row first for a single snapshot.
        // Only a valid row can displace a prior answer or win a timestamp tie.
        if(real && capturedAtMs<=newestQuestionMs)return skip("已有更新提问")
        if(real)newestQuestionMs=capturedAtMs
        dropQuestion("已有更新提问")
        val question=Question(id,capturedAtMs,now(),age)
        latestQuestion=question
        ui.postDelayed(questionDeadline,QUESTION_TTL-age+1)
        recent[key]=at
        if(file!=null && file.isFile){
            offer(Insert("固定短答",0,words,file,question.capturedTick,false,reviewId=id,question=question))
        }else{
            if(words!=null)cloudInsert("固定短答",0,words,id,question=question)
            else cloudInsert("弹幕答疑",0,q,id,social.make("弹幕答疑",nick,at),question)
            if(mainPlaying && fadeOut && fade!=null)dispatch()
        }
    }
    // A continuous stream of superseding arrivals must not keep the
    // narrator muted forever. This timer is not extended by replacements.
    private var welcomeWaiting=false
    private var waitForReady=false
    private val releaseWelcomeHold=Runnable {
        welcomeWaiting=false
        if(latestWelcome!=null && latestWelcome?.ready==null){
            waitForReady=true
            dispatch()
        }
    }
    private fun finishWelcomeWait(){
        ui.removeCallbacks(releaseWelcomeHold)
        welcomeWaiting=false
        waitForReady=false
    }
    private val welcomeWake=Runnable { prepareWelcome();dispatch() }
    private val welcomeDeadline=Runnable { pruneWelcome();dispatch() }

    private fun dropWelcome(){
        ui.removeCallbacks(welcomeWake)
        ui.removeCallbacks(welcomeDeadline)
        val old=latestWelcome?:return
        latestWelcome=null
        old.cancel()
        discard(old.ready)
        old.ready=null
    }
    fun resetWelcome(){
        if(latestWelcome==null && latestQuestion==null)return
        dropQuestion("公屏已切换")
        dropWelcome()
        if(running && !paused)dispatch()
    }
    private fun pruneWelcome(){
        val w=latestWelcome?:return
        if(!running || !liveWelcome || paused || w.expired() || welcomedUsers[w.key]!=null)dropWelcome()
    }
    private fun arrive(viewer:String,nick:String,capturedAtMs:Long){
        val age=System.currentTimeMillis()-capturedAtMs
        if(age !in 0L..15_000L || capturedAtMs<lastArrivalMs)return
        val key=PublicChat.userKey(viewer)
        if(key.isEmpty() || welcomedUsers[key]!=null || latestWelcome?.key==key)return
        seen++
        if(!liveWelcome)return
        lastArrivalMs=capturedAtMs
        dropWelcome()
        val at=now()
        val ttl=15_000L-age
        // A slot which cannot possibly survive the cooldown is never synthesized.
        if(social.remaining("迎新",at)>ttl)return
        latestWelcome=Welcome(key,nick,capturedAtMs,at-age)
        ui.postDelayed(welcomeDeadline,ttl+1)
        prepareWelcome()
        dispatch()
    }
    private fun prepareWelcome(){
        pruneWelcome()
        val w=latestWelcome?:return
        if(w.ready!=null || welcomeBusy)return
        val delay=social.remaining("迎新",now())
        ui.removeCallbacks(welcomeWake)
        if(delay>0L){ui.postDelayed(welcomeWake,delay);return}
        val epoch=session
        val sound=plan?.assistant?:return
        val pattern=social.make("迎新",w.nick,now(),commit=false)
        val words=StudioInteraction.atTime(pattern,Calendar.getInstance())
        if(options.blocked(words)){dropWelcome();return}
        welcomeBusy=true
        greeter.execute {
            fun valid()=session==epoch && !w.cancelled && !w.expired() && liveWelcome && audio.allowed()
            val result=runCatching {
                if(!valid())throw CancellationException()
                insertSlots.acquire()
                val file=try{
                    if(!valid())throw CancellationException()
                    audio.voice(sound,words,epoch,w::bind)
                } finally { insertSlots.release() }
                try {
                    if(!valid())throw CancellationException()
                    spot.requireClip(file,words,true)
                    if(!valid())throw CancellationException()
                    Insert("迎新",1,words,file,w.capturedTick,true)
                }catch(e:Exception){
                    spot.forget(file)
                    file.delete()
                    throw e
                }
            }
            ui.post {
                val item=result.getOrNull()
                if(epoch!=session){discard(item);return@post}
                welcomeBusy=false
                val denial=result.exceptionOrNull()
                if(denial is BroadcastDenied){endSoft(denial.message?:"授权失效");return@post}
                if(latestWelcome!==w || !valid() || paused || item==null){
                    discard(item)
                    if(latestWelcome===w){
                        if(valid() && !paused)result.exceptionOrNull()?.let { show(playbackFailure("迎新",it)) }
                        dropWelcome()
                    }
                    // Only the latest slot may be started after cancellation.
                    prepareWelcome()
                }else w.ready=item
                if(running && !paused)dispatch()
            }
        }
    }

    private fun markSocial(kind:String,at:Long){
        val ms=when(kind){
            "迎新"->options.cooldown
            "关注感谢"->options.interaction.followMs
            "点赞感谢"->options.interaction.likeMs
            else->return
        }
        social.mark(kind,at,ms)
    }
    private fun cloudInsert(kind:String,rank:Int,input:String,reviewId:String="",wrapper:String="{answer}",
                            question:Question?=null){
        val epoch=session
        val p=plan?:return
        val cfg=options
        val at=question?.capturedTick?:now()
        if(rank==0){
            if(question==null || !current(question)){pruneQuestion();return}
        }else if(!jobs.add(kind))return
        fun valid()=session==epoch && audio.allowed() && enabled(kind,rank) &&
            (question==null || current(question))
        val cancelHook:((()->Unit)->Unit)?=question?.let { it::bind }
        val executor=if(rank==0)answers else remote
        executor.execute {
            val result=runCatching {
                if(!valid())throw CancellationException()
                val time=Calendar.getInstance()
                val timed=rank>0 && ("{time}" in input || "[时间]" in input)
                val words=when {
                    kind=="弹幕答疑"->{
                        if(!valid())throw CancellationException()
                        StudioReply.wrap(StudioInteraction.atTime(wrapper,time),
                            audio.answer(input,cfg.facts,cfg.category,cancelHook))
                    }
                    timed->StudioInteraction.atTime(input,time)
                    else->input
                }
                check(valid() && words.isNotBlank() && !cfg.blocked(words))
                val sound=when(rank){0->p.reply;4->p.main;else->p.assistant}
                if(rank>0)notices.acquire()
                val file=try{
                    insertSlots.acquire()
                    try{
                        if(!valid())throw CancellationException()
                        if(kind=="固定短答"){
                            // Lazily cache just this selected wording.
                            replies.prepare(sound,words,spot,true,true,session=epoch,bindCancel=cancelHook,valid=::valid)
                            replies.path(sound,words)
                        }else audio.voice(sound,words,epoch,cancelHook)
                    } finally { insertSlots.release() }
                } finally { if(rank>0)notices.release() }
                try {
                    if(!valid())throw CancellationException()
                    if(kind!="固定短答")spot.requireClip(file,words,true)
                    if(!valid())throw CancellationException()
                } catch(e:Exception){
                    if(kind!="固定短答"){spot.forget(file);file.delete()}
                    throw e
                }
                Insert(kind,rank,words,file,at,kind!="固定短答",if(timed)time.timeInMillis/60_000L else 0L,if(timed)input else "",reviewId,question)
            }
            ui.post {
                if(session!=epoch){discard(result.getOrNull());return@post}
                val denial=result.exceptionOrNull()
                if(denial is BroadcastDenied){endSoft(denial.message?:"授权失效");return@post}
                if(question!=null && !current(question)){
                    pruneQuestion()
                    discard(result.getOrNull())
                    return@post
                }
                if(rank!=0)jobs.remove(kind)
                result.onSuccess {
                    if(paused || !audio.allowed() || !enabled(kind,rank)){
                        if(question!=null)dropQuestion("播报状态已变更")
                        discard(it)
                    }
                    else offer(it)
                }.onFailure{
                    reviewed(reviewId,when {
                        paused->"跳过 · 已暂停"
                        !enabled(kind,rank)->"跳过 · 答疑关闭"
                        it is IllegalStateException->"跳过 · 话术拦截或状态已变更"
                        else->"跳过 · "+kind+"请求失败"
                    })
                    if(question!=null)dropQuestion("请求未完成")
                    if(!paused && enabled(kind,rank))show(playbackFailure(kind,it))
                    if(pending.isNotEmpty())dispatch()
                }
            }
        }
    }

    private fun discard(x:Insert?) {
        if(x!=null)reviewed(x.reviewId,"跳过 · "+when {
            paused->"已暂停"
            !running->"播报已结束"
            !liveChat->"答疑关闭"
            x.question?.expired()==true->"问题已超过 20 秒"
            stale(x)->"回复已失效"
            !x.file.isFile->"语音文件缺失"
            else->"播报状态已变更"
        })
        if(x?.personal==true){spot.forget(x.file);x.file.delete()}
    }
    private fun offer(x:Insert){
        if(!running || paused || stale(x)){pruneQuestion();discard(x);return}
        pending.add(x)
        dispatch()
    }
    private fun enabled(kind:String,rank:Int)=when(rank) {
        0->liveChat
        1->liveWelcome || kind=="快捷插话"
        2->options.interaction.follow
        3->options.interaction.like
        else->liveClock
    }
    private fun setGain(value:Float){
        gain=value
        bed.transitionGain(value)
    }
    private fun cancelRamp(){
        fade?.let { ui.removeCallbacks(it) }
        fade=null
    }
    private fun resetTransition(){
        cancelRamp()
        mainAudible=false
        if(gain!=1f)setGain(1f)
    }
    // A fresh arrival starts the 200 ms ramp in parallel with synthesis.
    // Only the current slot can play after the ramp, even if replaced mid-fade.
    private fun ramp(out:Boolean){
        if(fade!=null && fadeOut==out)return
        cancelRamp()
        fadeOut=out
        val from=gain
        val serial=mainSerial
        val task=object:Runnable {
            var step=0
            override fun run(){
                if(fade!==this || serial!=mainSerial || !running || paused || !mainPlaying)return
                try {
                    val t=(++step)/10f
                    val eased=t*t*(3f-2f*t)
                    setGain(if(out)from*(1f-eased) else from+(1f-from)*eased)
                    if(step<10){ui.postDelayed(this,20);return}
                    fade=null
                    if(out){
                        nextParagraph()
                        dispatch()
                    }
                } catch(e:Exception){stop(playbackFailure("主讲切段",e))}
            }
        }
        fade=task
        ui.postDelayed(task,20)
    }
    private fun dispatch(){
        if(!running || ending || paused || playing!=null)return
        if(now()>=leaseUntil)return endSoft(dueReason)
        pruneQuestion()
        pruneWelcome()
        if(latestWelcome==null || latestWelcome?.ready!=null)finishWelcomeWait()
        val greeting=latestWelcome?.takeIf { !waitForReady && social.canThank("迎新",now()) }
        val answerReady=pending.any { it.rank==0 && !stale(it) && it.file.isFile }
        if(mainPlaying){
            if(mainAudible && (greeting!=null || answerReady))ramp(true)
            else if(fade!=null && fadeOut)ramp(false)
            return
        }
        if(firstMs<0)return playMain()
        ui.removeCallbacks(advance)
        if(!audio.allowed())return stop("账号已变更")
        val delay=nextAt-now()
        if(delay>0 && !answerReady && greeting==null){ui.postDelayed(advance,delay);return}
        while(pending.isNotEmpty() || greeting!=null){
            val other=pending.minWithOrNull(compareBy<Insert> { it.rank }.thenBy{ it.at })
            // Ready Q&A still has highest priority. A slow network request
            // cannot hold up an already eligible greeting.
            val item=if(greeting!=null && other?.rank!=0){
                if(greeting.ready==null && !welcomeWaiting){
                    welcomeWaiting=true
                    ui.postDelayed(releaseWelcomeHold,SpeechReliability.INSERT_CALL_MS)
                }
                greeting.ready?:return
            }else{
                val queued=other?:break
                if(!enabled(queued.kind,queued.rank) || stale(queued)){
                    pending.remove(queued);pruneQuestion();discard(queued);continue
                }
                if(queued.rank>0 && liveChat && latestQuestion!=null)break
                pending.remove(queued)
                queued
            }
            if(!item.file.isFile){
                if(item===greeting?.ready){dropWelcome();return dispatch()}
                if(item.question!=null && item.question===latestQuestion)dropQuestion("语音文件缺失")
                discard(item)
                continue
            }
            // Resolve the local clock again if a long sentence crossed a minute.
            if(item.minute!=0L && item.minute!=System.currentTimeMillis()/60_000L){
                discard(item)
                cloudInsert(item.kind,item.rank,item.pattern)
                continue
            }
            val epoch=session
            var firstFrameMs=-1L
            if(item.kind=="迎新"){
                // Last gate before the actual handoff. No resetting the age
                // after synthesis, manual pause, another insert or a fade.
                if(greeting==null || latestWelcome!==greeting || item!==greeting.ready ||
                    System.currentTimeMillis()-greeting.capturedAtMs>15_000L || greeting.expired() ||
                    welcomedUsers[greeting.key]!=null || !liveWelcome){
                    dropWelcome()
                    return dispatch()
                }
                ui.removeCallbacks(welcomeDeadline)
                ui.removeCallbacks(welcomeWake)
                latestWelcome=null
                val at=now()
                welcomedUsers[greeting.key]=at
                // Session lifetime, with a generous LRU limit and a hard
                // 30-minute minimum even in an exceptionally busy room.
                if(welcomedUsers.size>32768){
                    val eldest=welcomedUsers.entries.first()
                    if(at-eldest.value>=1_800_000L)welcomedUsers.remove(eldest.key)
                }
                social.commitWelcome(greeting.nick,at)
            }else if(stale(item)){pruneQuestion();discard(item);continue}
            markSocial(item.kind,now())
            // A gap between two chunks of an overlong passage is still
            // inside the same paragraph. Never resume its remaining chunks.
            if(lineIndex>0)nextParagraph()
            if(item.question!=null){
                // Last check at the actual handoff, after the fade and any
                // other insert. An answer already on air may finish naturally.
                if(!current(item.question)){pruneQuestion();discard(item);continue}
                latestQuestion=null
                ui.removeCallbacks(questionDeadline)
            }
            playing=item
            spot.playFile(item.file,false,1f,waitForDrain=true,onAdvancing={
                if(session==epoch && playing===item){
                    firstFrameMs=now()-item.at
                    trace("insert_head_advanced kind="+item.kind+" ms="+firstFrameMs)
                }
            }) { ok,reason ->
                if(session==epoch && playing===item){
                    if(ok){
                        if(item.kind=="迎新")welcomed++
                        if(item.rank==0)answered++
                        inserts++
                        delivered(when(item.kind) {
                            "迎新"->"welcome"
                            "关注感谢"->"follow"
                            "点赞感谢"->"like"
                            "报时"->"clock"
                            else->"chat"
                        },!item.personal)
                    }
                    if(ok)reviewed(item.reviewId,if(item.kind=="固定短答")"命中固定问答" else "千问回复",item.text,firstFrameMs)
                    else reviewed(item.reviewId,"跳过 · 语音输出失败")
                    playing=null
                    discard(item)
                    if(!item.personal)spot.predecodeAsync(item.file,1f)
                    if(!ok)show(item.kind+" · "+reason.ifBlank { "播放器未返回错误码" })
                    if(ok)normalGap() else nextAt=0L
                    dispatch()
                }
            }
            show()
            return
        }
        playMain()
    }

    private fun pause(){
        if(!running || paused)return
        pauseStart=now()
        paused=true
        dropQuestion("已暂停")
        finishWelcomeWait()
        dropWelcome()
        cancelRamp()
        ui.removeCallbacks(clock)
        bed.holdOutput()
        spot.holdOutput()
        show()
    }
    private fun resume(){
        if(!running || !paused || ending)return
        if(now()>=leaseUntil)return endSoft(dueReason)
        loopTime+=now()-pauseStart
        healthyUntil=now()
        paused=false
        scheduleClock()
        spot.continueOutput()
        bed.continueOutput()
        if(mainPlaying && gain<1f)ramp(false)
        dispatch()
        show()
    }
    fun stop(message:String=""){
        if(!running){if(lease.isNotEmpty())releaseLease();return}
        val state=describe()
        session=0;mainSerial++
        releaseLease()
        checks?.cancel(false);checks=null
        try {
            clearSession()
        } finally {
            finish()
        }
        event("stopped",message,state.put("playing",false))
    }
    private fun clearSession(){
        finishWelcomeWait()
        dropWelcome()
        dropQuestion("播报已结束")
        welcomeBusy=false
        welcomedUsers.clear()
        resetTransition()
        ++revision;checking=false
        ui.removeCallbacks(beat);ui.removeCallbacks(firstWait)
        dropPending()
        ui.removeCallbacks(advance);mainPlaying=false
        ui.removeCallbacks(clock)
        bed.stop();spot.stop()
        bed.transitionGain(1f);spot.transitionGain(1f)
        audio.changeSession(0)
        pending.forEach(::discard);pending.clear()
        discard(playing);playing=null
        openReviews.toList().forEach { reviewed(it,"跳过 · 播报已结束") }
        jobs.clear()
        paused=false;mainText=""
        trace("end played=$count inserts=$inserts firstMs=$firstMs")
    }
    fun close(){
        disposed=true
        stop()
        cancelPrep()
        accounts.shutdown()
        author.shutdownNow()
        guard.shutdownNow()
        prep.shutdownNow();narrator.shutdownNow();remote.shutdownNow();answers.shutdownNow();greeter.shutdownNow()
    }
}
