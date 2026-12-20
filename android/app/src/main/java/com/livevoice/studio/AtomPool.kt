package com.livevoice.studio

import java.io.File
import java.security.MessageDigest
import kotlin.random.Random

/** Only generated speech under the app's own tts_* directories participates.
 * File names identify product, semantic revision, atom/voice, and content.
 * Last-used timestamps survive restarts and act as the no-repeat cursor. */
internal class AtomPool(
    private val files: File, private val scratch: File,
    private val draw: (Int) -> Int = { Random.nextInt(it) },
    private val reserve: Long = 32L * 1024 * 1024
) {
    data class Settings(val enabled: Boolean = false, val limit: Int = 10, val bytes: Long = 256L*1024*1024) {
        init { require(limit in 2..30 && bytes > 0) }
    }
    data class Usage(val count: Int, val bytes: Long, val takes: Int, val full: Int)
    private class Sheet(val dir: File, val version: Long, val revisions: Map<String,String>) {
        // Emergency fallback is stricter than regular cross-session rotation.
        // Only audio verified for this exact activation is eligible.
        val verified = mutableSetOf<File>()
    }
    private val sheets = mutableMapOf<String,Sheet>()
    private var config = Settings()
    private val owned = Regex("""tts_(?:cache_v5|store-[a-f0-9]{64})""")
    private val ordinary = Regex("""[a-f0-9]{32}\.mp3""")
    private val encoded = Regex("""[HC]_[a-f0-9]{24}_[a-f0-9]{32}_[a-f0-9]{40}_[a-f0-9]{64}\.mp3""")
    private val byAge = compareBy<File>({ it.lastModified() }, { it.name })
    private val directory get() = files.canonicalFile
    private fun isDir(d: File) = d.isDirectory && d.parentFile == files && owned.matches(d.name) &&
        d.canonicalFile == File(directory,d.name)
    private fun entries(dir: File): List<File> {
        if (!isDir(dir)) return emptyList()
        return dir.listFiles()?.filter { f ->
            (ordinary.matches(f.name) || encoded.matches(f.name)) && f.isFile &&
                f.canonicalFile == File(dir.canonicalFile,f.name)
        }.orEmpty()
    }
    private fun roots() = files.listFiles()?.filter { isDir(it) }.orEmpty()
    private fun all() = roots().flatMap { entries(it) }
    private fun group(f: File) = f.name.substringBeforeLast('_')
    private fun tag(mode: String,id: String) = mode + "_" + hash(id).take(24)
    private fun family(mode: String,id: String,revision: String) = tag(mode,id) + "_" + hash(revision).take(32)
    private fun trim(limit: Long): Boolean {
        val audio = all()
        var size = audio.sumOf { it.length() }
        if (size <= limit) return true
        for (old in audio.sortedWith(byAge)) {
            val n=old.length()
            if (old.delete()) size -= n
            if (size <= limit) return true
        }
        return false
    }

    @Synchronized fun configure(settings: Settings) {
        config=settings
        for (d in roots()) {
            for (a in entries(d).filter { encoded.matches(it.name) }.groupBy { group(it) }.values)
                a.sortedWith(byAge.reversed()).drop(settings.limit).forEach { it.delete() }
            d.listFiles()?.filter { it.name.startsWith("take-") && it.name.endsWith(".part") }?.forEach { it.delete() }
        }
        check(trim(settings.bytes)) { "缓存清理失败，请检查可用空间" }
    }
    @Synchronized fun clear(dir: File) {
        sheets.entries.removeAll { it.value.dir==dir }
        entries(dir).forEach { it.delete() }
    }
    @Synchronized fun usage(dir: File): Usage {
        val total=all()
        val local=total.filter { it.parentFile==dir && encoded.matches(it.name) }
        return Usage(total.size,total.sumOf { it.length() },local.size,local.groupBy { group(it) }.values.count { it.size>=config.limit })
    }
    @Synchronized fun invalidate(mode: String) { sheets.remove(mode) }

    // Version numbers are session fences. Only approved product content, not
    // the wall clock, determines cross-session identity. A -> B -> A purges A.
    @Synchronized fun activate(dir: File,mode: String,version: Long,products: Map<String,String>) {
        require(mode=="H" || mode=="C")
        require(isDir(dir))
        sheets.remove(mode)
        val revisions=products.mapValues { (id,rev) -> family(mode,id,rev) }
        val valid = revisions.values.toSet()
        for(f in entries(dir)) {
            if (!f.name.startsWith(mode+"_") || !encoded.matches(f.name)) continue
            if (group(f).substringBeforeLast('_') !in valid)
                check(f.delete() || !f.exists()) { "无法撤下旧版商品音频" }
        }
        sheets[mode]=Sheet(dir,version,revisions)
    }

    // Queue files live outside the permanent cache. Evicting an LRU entry can
    // never remove a pooled clip while the audio thread is decoding it.
    @Synchronized fun prepare(mode: String,dir: File,version: Long,product: String,atom: String,voiceText: String,text: String): Plan? {
        val sheet=sheets[mode] ?: return null
        if (!config.enabled || sheet.dir!=dir || sheet.version!=version) return null
        val revision=sheet.revisions[product] ?: return null
        val prefix=revision+"_"+hash(atom,voiceText).take(40)
        val minimum=SpeechReliability.minimumMs(text)
        fun candidates()=entries(dir).filter { group(it)==prefix }.sortedWith(byAge)
        fun pick(items: List<File>): File? {
            val choices=items.toMutableList()
            while (choices.isNotEmpty()) {
                val chosen=choices.removeAt(if(choices.size==1) 0 else draw(choices.size-1))
                if (chosen.length()>256 && chosen.name.endsWith("_"+sum(chosen)+".mp3")) return chosen
                chosen.delete()
                sheet.verified.remove(chosen)
            }
            return null
        }
        fun plan(hit: File?,emergency: (() -> Plan?)?=null): Plan {
            val copy=hit?.let { chosen ->
                val tmp=File.createTempFile("atom_",".mp3",scratch)
                try { chosen.copyTo(tmp,overwrite=true);tmp }
                catch(e:Exception){tmp.delete();throw e}
            }
            return Plan(copy,emergency) { clip,decodedMs ->
                synchronized(this) {
                    if (sheets[mode]===sheet && config.enabled) {
                        if (decodedMs < minimum) {
                            // An old, playable but truncated take must not be drawn again.
                            if (hit!=null) { sheet.verified.remove(hit);hit.delete() }
                        } else if (hit!=null) {
                            if (hit.isFile) { touch(hit,prefix);sheet.verified.add(hit) }
                        } else insert(dir,prefix,clip)?.let { sheet.verified.add(it) }
                    }
                }
            }
        }
        val members=candidates()
        if(members.size>=config.limit) pick(members)?.let { return plan(it) }
        return plan(null) {
            synchronized(this) {
                if (!config.enabled || sheets[mode]!==sheet || sheet.version!=version) null
                else pick(candidates().filter { it in sheet.verified })?.let { plan(it) }
            }
        }
    }
    class Plan(val ready: File?,private val fallback: (() -> Plan?)?,val finish: (File,Long)->Unit) {
        fun emergency(): Plan? = fallback?.invoke()
    }
    private fun touch(f: File,prefix: String) {
        val last=entries(f.parentFile!!).filter { it!=f && group(it)==prefix }.maxOfOrNull { it.lastModified() } ?: 0L
        check(f.setLastModified(maxOf(System.currentTimeMillis(),last+1000L))) { "无法记录播放顺序" }
    }
    private fun insert(dir: File,prefix: String,clip: File): File? {
        if (!clip.isFile || clip.length()<=256L) return null
        val target=File(dir,prefix+"_"+sum(clip)+".mp3")
        if (target.isFile) { touch(target,prefix);return target }
        if (entries(dir).count { group(it)==prefix }>=config.limit) return null
        if (!space(dir,clip.length())) return null
        val temp=File.createTempFile("take-",".part",dir)
        try {
            clip.inputStream().use { input -> temp.outputStream().use { out -> input.copyTo(out);out.fd.sync() } }
            check(temp.renameTo(target))
            touch(target,prefix)
            return target
        } finally { temp.delete() }
    }
    private fun space(dir: File,n: Long): Boolean {
        if (n>config.bytes || !isDir(dir)) return false
        val need=(reserve+n-dir.usableSpace).coerceAtLeast(0L)
        val limit=if(need==0L) config.bytes-n else minOf(config.bytes-n,all().sumOf { it.length() }-need)
        return limit>=0 && trim(limit) && dir.usableSpace>=reserve+n
    }
    // Existing non-atom narration shares the same global budget. If storage
    // is tight the caller keeps its disposable file for just this playback.
    @Synchronized fun publish(temp: File,target: File): Boolean {
        val d=target.parentFile ?: return false
        if (!ordinary.matches(target.name) || !isDir(d)) return false
        if (target.isFile && target.length()>256L) { target.setLastModified(System.currentTimeMillis());temp.delete();return true }
        if (!space(d,temp.length())) return false
        return temp.renameTo(target)
    }
    companion object {
        private fun hex(bytes: ByteArray)=bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        fun hash(vararg parts: String): String {
            val identity=parts.joinToString("") { it.length.toString()+":"+it }
            return hex(MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8)))
        }
        private fun sum(file: File): String {
            val md=MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val block=ByteArray(8192)
                while(true) {
                    val n=stream.read(block)
                    if(n<0) break
                    md.update(block,0,n)
                }
            }
            return hex(md.digest())
        }
    }
}
