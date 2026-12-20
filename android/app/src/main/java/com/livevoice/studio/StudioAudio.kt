package com.livevoice.studio

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

internal class BroadcastDenied(message:String):IllegalStateException(message)
// This adapter is used only for paid synthesis and requests to the account service.
internal interface StudioAudio {
    val scope: String
    val voices: Map<String,String>
    fun allowed(): Boolean
    fun access(id:String,action:String):JSONObject
    fun manuscript(msg:JSONObject):JSONObject
    var broadcastId:String
    fun changeSession(session: Long)
    fun voice(plan: StudioSound, text: String, session: Long, bindCancel:((()->Unit)->Unit)?=null): File
    fun answer(question: String, evidence: String, category:String, bindCancel:((()->Unit)->Unit)?=null): String
}

internal class AccountStudioAudio(private val cloud: CloudApiClient) : StudioAudio {
    companion object {
        // DNS or a platform socket may remain blocked even after Call.cancel().
        // No unbounded queue and no grace period waiting for a late worker.
        private val calls=ThreadPoolExecutor(0,8,30,TimeUnit.SECONDS,SynchronousQueue())
    }
    private val token = cloud.getSessionToken()
    override val scope = cloud.storeScope
    override val voices = listOf("anchor","assistant").mapNotNull { key ->
        val v=JSONObject(cloud.presetVoices()).optJSONObject(key)
        val ref=v?.optString("ref").orEmpty()
        if(ref.isEmpty()) null else ref to v!!.getString("name")
    }.toMap()

    override fun allowed() = token.isNotBlank() && token==cloud.getSessionToken() &&
        scope!="signed-out" && scope==cloud.storeScope
    @Volatile override var broadcastId=""
    override fun access(id:String,action:String)=cloud.airCheck(token,id,action)
    override fun manuscript(msg:JSONObject)=cloud.manuscript(token,msg)
    override fun changeSession(session: Long) = cloud.advanceLoopVersion(session)

    override fun voice(plan: StudioSound, text: String, session: Long, bindCancel:((()->Unit)->Unit)?): File {
        check(allowed()) { "登录状态已变更" }
        val cfg=JSONObject().put("provider","aliyun").put("model","cosyvoice-v3.5-flash").put("aliyunVoiceId",plan.voice)
            .put("text",text).put("rate",plan.pace).put("customPronunciation",plan.dictionary).put("cacheable",false)
        if(session>0) cfg.put("loopVersion",session).put("broadcastId",broadcastId)
        // Even a short narration must bypass the server's fast insert route.
        // One deadline includes scheduling, network, decryption and MP3 write.
        if(plan.paragraph)cfg.put("wholeParagraph",true)
        val budgetMs=SpeechReliability.callBudget(plan.paragraph)
        val deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(budgetMs)
        val result=CompletableFuture<File>()
        val http=AtomicReference<(() -> Unit)?>(null)
        fun cancel(){
            if(result.cancel(false))http.get()?.invoke()
        }
        bindCancel?.invoke(::cancel)
        try {
            calls.execute {
                if(result.isCancelled)return@execute
                try {
                    check(allowed()) { "登录状态已变更" }
                    val take=cloud.synthesizeToFile(cfg.toString(),priority=2,bindCancel={ abort ->
                        http.set(abort)
                        if(result.isCancelled)abort()
                    }).getOrThrow()
                    check(!take.fromCache && !take.isPermanentCache) { "实时语音不可复用" }
                    if(!result.complete(take.file))take.file.delete()
                }catch(e:Exception){result.completeExceptionally(e)}
            }
            return result.get((deadline-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS)
        }catch(e:ExecutionException){
            throw (e.cause as? Exception ?: e)
        }catch(e:RejectedExecutionException){
            throw LiveTtsUnavailable("语音连接繁忙",e)
        }catch(e:Exception){
            // A completion racing the timeout must not leak a temporary file.
            cancel()
            result.whenComplete { file,_ -> file?.delete() }
            if(e is TimeoutException)throw LiveTtsUnavailable("云端语音超过 "+(budgetMs/1000)+" 秒",e,transportFailure=true)
            throw e
        }
    }

    override fun answer(question: String, evidence: String, category:String, bindCancel:((()->Unit)->Unit)?): String {
        check(allowed())
        val now=SimpleDateFormat("HH:mm",Locale.CHINA).format(Date())
        val prompt="[EXAMPLE_PROMPT]"+now+StudioReply.style(category)+evidence
        // This is the server's restricted live Q&A endpoint, not a general prompt proxy.
        val request=JSONObject().put("maxTokens",110).put("prompt",prompt).put("broadcastId",broadcastId)
            .put("userText","[EXAMPLE_QUESTION]"+question)
        val raw=cloud.askLlm(request.toString(),bindCancel).getOrThrow()
        return StudioReply.spoken(question,raw,evidence,category)
    }
}

internal class ReplyPool(context: Context, val audio: StudioAudio) {
    private val root = File(context.noBackupFilesDir, "studio-replies/"+studioHash(audio.scope))
    fun path(plan:StudioSound,text:String)=plan.path(root,text)
    fun prepare(plan:StudioSound, text:String, player:AudioQueuePlayer, keep:Boolean,
                allowSynthesis:Boolean, session:Long=0, bindCancel:((()->Unit)->Unit)?=null, valid:()->Boolean):Boolean {
        val target=path(plan,text)
        check(root.isDirectory || root.mkdirs()) { "请检查手机可用存储空间" }
        if(target.isFile && player.verifyClip(target,text,keep)) return true
        check(valid())
        if(!allowSynthesis)return false
        check(root.usableSpace>32*1024*1024L) { "请先清理手机存储空间" }
        val tmp=audio.voice(plan,text,session,bindCancel)
        try {
            check(valid())
            check(player.verifyClip(tmp,text)) { "音频无声、过短或无法解码" }
            check(valid() && tmp.renameTo(target)) { "保存素材失败，请检查剩余空间" }
            if(keep) player.predecodeAsync(target,1f)
            return true
        } finally { tmp.delete() }
    }
}
