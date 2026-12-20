package com.livevoice.studio

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Account-private, persistent emergency recordings. A normal round always
 * synthesizes fresh speech. Only the serial narrator accesses this store.
 */
internal class ParagraphReserve(context: Context, private val scope: String) {
    private val cache=context.cacheDir
    private val root=File(context.noBackupFilesDir,"studio-standby/"+studioHash(scope))
    private companion object { const val LIMIT=300 }
    data class Key(val group:String,val index:Int,val words:String,val previous:String)
    data class Backup(val file:File,val words:String)

    fun key(plan:StudioPlan,part:Int,chunks:List<String>,index:Int):Key {
        val speaker=plan.main
        val expanded=chunks.joinToString("\u0000")
        // One approved template may draw several wordings. Store the actual
        // words with its audio. Never splice two different multi-part takes.
        val content=if(chunks.size==1)"whole:"+plan.texts[part] else "split:"+expanded
        val group=studioHash(listOf("cosyvoice-v3.5-flash",scope,speaker.voice,
            plan.minRate.toString(),plan.maxRate.toString(),studioHash(plan.texts[part]),speaker.dictionary,content).joinToString("") { it.length.toString()+":"+it })
        // An exact 109 cache hit remains usable on the first offline launch.
        val previous=studioHash(listOf("cosyvoice-v3.5-flash",scope,speaker.voice,
            plan.minRate.toString(),plan.maxRate.toString(),speaker.dictionary,
            expanded,index.toString()).joinToString("") { it.length.toString()+":"+it })
        return Key(group,index,chunks[index],previous)
    }

    fun clear():Boolean = !root.exists() || root.deleteRecursively()
    private fun path(key:Key)=File(root,key.group+"-"+key.index+".take")

    // Commit wording and MP3 as a single file. A failed write leaves the
    // previous verified copy intact and does not interrupt live playback.
    fun remember(key:Key,source:File,current:()->Boolean):Boolean=runCatching {
        if(!current())return false
        check(root.isDirectory || root.mkdirs() || root.isDirectory)
        val size=source.length()
        check(size>0L)
        val temp=File.createTempFile("write-", ".part",root)
        try {
            DataOutputStream(temp.outputStream().buffered()).use { out ->
                out.writeUTF(key.words)
                out.writeLong(size)
                source.inputStream().use { check(it.copyTo(out)==size) }
            }
            check(current() && temp.renameTo(path(key)))
        } finally { temp.delete() }
        // Count paragraphs, not files: a long paragraph may need several
        // natural splits. Keep every split of each retained paragraph together.
        val groups=root.listFiles().orEmpty().filter { it.extension=="take" }
            .groupBy { it.name.substringBefore('-') }
        if(groups.size>LIMIT){
            groups.entries.filterNot { it.key==key.group }
                .sortedBy { entry->entry.value.maxOf { it.lastModified() } }
                .take(groups.size-LIMIT).forEach { entry->entry.value.forEach { it.delete() } }
        }
        true
    }.getOrDefault(false)

    // Never hand the persistent copy to a player that deletes its input.
    fun take(key:Key,player:AudioQueuePlayer,current:()->Boolean):Backup? {
        val source=path(key)
        val legacy=File(cache,"studio-standby/"+key.previous+".mp3")
        val old=!source.isFile
        if(!current() || (old && !legacy.isFile))return null
        val copy=runCatching { File.createTempFile("rescue-", ".mp3",cache) }.getOrNull()?:return null
        return try {
            val words=if(old){
                legacy.inputStream().use { input->copy.outputStream().use { input.copyTo(it) } }
                key.words
            }else DataInputStream(source.inputStream().buffered()).use { input->
                val text=input.readUTF()
                val size=input.readLong()
                check(size>0L && text.isNotBlank())
                copy.outputStream().use { check(input.copyTo(it)==size) }
                text
            }
            check(current())
            player.requireClip(copy,words,true)
            if(old)remember(key,copy,current)
            Backup(copy,words)
        }catch(_:Exception){
            player.forget(copy)
            copy.delete()
            null
        }
    }
}
