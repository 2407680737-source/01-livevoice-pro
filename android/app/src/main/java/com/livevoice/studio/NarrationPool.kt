package com.livevoice.studio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Accessed on the serial narration worker. A variant includes all natural
 * chunks of one expansion. Files handed to the player are disposable copies. */
internal class NarrationPool(context:Context,scope:String) {
    private val base=File(context.noBackupFilesDir,"narration-v1")
    private val root=File(base,studioHash(scope))
    private val scratch=context.cacheDir
    private val last=HashMap<String,Int>()
    private companion object {
        const val LIMIT=600
        const val BYTES=200L*1024*1024
        val lock=Any()
    }
    class Take(val group:String,val slot:Int,val chunks:List<String>,val sound:StudioSound,
               val sums:MutableList<String>,val cached:Boolean) {
        var writable=true
        val id get()="$group-$slot"
    }
    private fun hash(file:File):String {
        val h=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf=ByteArray(16384)
            while(true){val n=input.read(buf);if(n<0)break;h.update(buf,0,n)}
        }
        return android.util.Base64.encodeToString(h.digest(),android.util.Base64.NO_WRAP)
    }
    private fun load(group:String,n:Int,p:StudioPlan):Take? {
        val dir=File(root,"$group-$n")
        if(!dir.isDirectory)return null
        return try {
            val data=JSONObject(File(dir,"index").readText())
            check(data.getString("id")==dir.name)
            val words=data.getJSONArray("chunks")
            val sums=data.getJSONArray("sha")
            val pace=data.getDouble("pace")
            check(pace in p.minRate..p.maxRate && words.length()>0 && words.length()==sums.length())
            val chunks=List(words.length()){i->
                check(File(dir,"$i.mp3").length()>0L)
                words.getString(i)
            }
            Take(group,n,chunks,p.main.copy(paragraph=true,pace=pace),MutableList(sums.length()){sums.getString(it)},true)
        }catch(_:Exception){dir.deleteRecursively();null}
    }
    private fun select(p:StudioPlan,part:Int,onlyReady:Boolean):Take? {
        val source=p.texts[part]
        val group=studioHash(JSONArray(listOf("cosyvoice-v3.5-flash",p.main.voice,
            p.minRate,p.maxRate,studioHash(p.main.dictionary),studioHash(source))).toString())
        val ready=(1..3).mapNotNull { load(group,it,p) }
        val previous=last[group]?:ready.maxByOrNull { File(root,it.id).lastModified() }?.slot
        val t=if(ready.size<3 && !onlyReady){
            val n=(1..3).first { i->ready.none { it.slot==i } }
            val used=ready.map { it.chunks }.toSet()
            // For a two-way variable allow a third independent recording.
            // With three combinations, always exhaust distinct wordings first.
            val alt=if('{' !in source)splitLiveText(source) else {
                val variants=(0..2).map { splitLiveText(StudioSpeech.chooseWords(source,it)) }
                val random=(1..3).asSequence().map { splitLiveText(StudioSpeech.chooseWords(source)) }
                random.firstOrNull { it !in used }?:variants.filter { it !in used }.ifEmpty {
                    val prior=ready.find { it.slot==previous }?.chunks
                    variants.filter { it!=prior }.ifEmpty { variants }
                }.random()
            }
            Take(group,n,alt,p.sound(),mutableListOf(),false)
        }else{
            ready.filter { it.slot!=previous }.ifEmpty { ready }.randomOrNull()?:return null
        }
        last[group]=t.slot
        if(t.cached)File(root,t.id).setLastModified(System.currentTimeMillis())
        return t
    }
    fun choose(p:StudioPlan,part:Int,onlyReady:Boolean=false)=synchronized(lock){select(p,part,onlyReady)}
    fun copy(t:Take,i:Int,player:AudioQueuePlayer):File?=synchronized(lock){
        val dir=File(root,t.id)
        var output:File?=null
        try{
            val tmp=File.createTempFile("narration-",".mp3",scratch)
            output=tmp
            File(dir,"$i.mp3").inputStream().use { src -> tmp.outputStream().use { src.copyTo(it) } }
            check(hash(tmp)==t.sums[i])
            player.requireClip(tmp,t.chunks[i],true)
            dir.setLastModified(System.currentTimeMillis())
            tmp
        }catch(_:Exception){
            output?.let { player.forget(it);it.delete() }
            dir.deleteRecursively()
            null
        }
    }
    private fun trim() {
        val dirs=base.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().asList() }
            .filter { it.isDirectory }.map { it to it.lastModified() }.sortedByDescending { it.second }
        var bytes=0L
        var count=0
        dirs.forEach { (d,_)->
            val size=d.listFiles().orEmpty().sumOf { it.length() }
            if(count>=LIMIT || bytes+size>BYTES)d.deleteRecursively() else {bytes+=size;count++}
        }
    }
    fun store(t:Take,i:Int,source:File,valid:()->Boolean):Boolean=synchronized(lock){
        if(!t.writable || t.cached || !valid())return false
        val dir=File(root,t.id)
        try {
            if(i==0){
                // Only one incomplete take is possible in the narration lane.
                root.listFiles().orEmpty().filter { it.isDirectory && !File(it,"index").exists() }.forEach { it.deleteRecursively() }
                check(dir.mkdirs())
            }
            check(i==t.sums.size && root.usableSpace>source.length()+8*1024*1024L)
            val dest=File(dir,"$i.mp3")
            source.inputStream().use { src -> dest.outputStream().use { check(src.copyTo(it)==source.length()) } }
            t.sums.add(hash(dest))
            check(valid())
            if(i==t.chunks.lastIndex){
                val tmp=File(dir,"index.tmp")
                tmp.writeText(JSONObject().put("id",t.id).put("pace",t.sound.pace)
                    .put("chunks",JSONArray(t.chunks)).put("sha",JSONArray(t.sums)).toString())
                check(valid() && tmp.renameTo(File(dir,"index")))
            }
            dir.setLastModified(System.currentTimeMillis())
            trim()
            check(dir.exists())
            true
        } catch(_:Exception) {
            t.writable=false
            dir.deleteRecursively()
            false
        }
    }
    fun clear():Boolean=synchronized(lock){
        last.clear()
        !root.exists() || root.deleteRecursively()
    }
}
