package com.livevoice.studio

import java.io.IOException
import javax.net.ssl.SSLException

// Time budgets apply only to an active broadcast. A terminal authorization,
// stale catalogue or TLS failure must never turn into a local quote.
internal class LiveTtsUnavailable(
    message: String, cause: Throwable? = null, val transportFailure: Boolean = false
) : IOException(message, cause)

internal object SpeechReliability {
    const val PARAGRAPH_CALL_MS = 15_000L
    const val INSERT_CALL_MS = 4_000L
    const val WATCHDOG_MS = 20_000L
    fun callBudget(paragraph:Boolean) = if(paragraph) PARAGRAPH_CALL_MS else INSERT_CALL_MS
    fun temporary(e: Exception): Boolean =
        e is IOException && e !is SSLException && e !is java.net.ProtocolException

    fun minimumMs(text: String): Long {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) count++
            i += Character.charCount(cp)
        }
        return if (count >= 10) maxOf(1200L, count * 90L) else maxOf(90L, count * 90L)
    }

    // Use decoded samples, not an MP3 header's advertised length. A decoder
    // may report successful EOS even if only the first part was downloaded.
    fun decodedMs(pcm: ShortArray, rate: Int, channels: Int): Long {
        if (rate<=0 || channels<=0) return 0L
        val first=pcm.indexOfFirst { kotlin.math.abs(it.toInt()) >= 120 }
        if(first<0)return 0L
        val last=pcm.indexOfLast { kotlin.math.abs(it.toInt()) >= 120 }
        return (last-first+1)*1000L/rate/channels
    }

    // A successful HTTP response alone is not a frame. Check one complete
    // MPEG Layer III frame (including its physical length), skipping ID3v2.
    fun hasFirstFrame(bytes: ByteArray): Boolean {
        fun at(i: Int) = bytes[i].toInt() and 255
        var start = 0
        if (bytes.size>=10 && at(0)==73 && at(1)==68 && at(2)==51) {
            for (i in 6..9) {
                if (at(i)>127) return false
                start = (start shl 7) or at(i)
            }
            start += 10
        }
        for (i in start until minOf(bytes.size-3,start+4096)) {
            if (at(i)!=255 || at(i+1) and 0xe6 != 0xe2) continue
            val version = at(i+1) shr 3 and 3
            val index = at(i+2) shr 4
            val rate = at(i+2) shr 2 and 3
            if (version==1 || index==0 || index==15 || rate==3) continue
            val kbps = if (version==3) intArrayOf(0,32,40,48,56,64,80,96,112,128,160,192,224,256,320)[index]
                else intArrayOf(0,8,16,24,32,40,48,56,64,80,96,112,128,144,160)[index]
            val hz = intArrayOf(44100,48000,32000)[rate] / when(version){3->1;2->2;else->4}
            val frameBytes = (if (version==3) 144000 else 72000)*kbps/hz + (at(i+2) shr 1 and 1)
            if (bytes.size - i >= frameBytes) return true
        }
        return false
    }
}

// One instance per session. Late completions can only update the old instance.
// The encrypted endpoint is not streaming. Latency ends at a complete MP3
// frame available to this phone, before output queueing and physical playout.
internal class TtsStats {
    data class Snapshot(val requests: Int, val failures: Int, val samples: Int, val averageMs: Long?, val maxMs: Long?)
    private var requests=0
    private var failures=0
    private var samples=0
    private var total=0L
    private var maximum=0L
    @Synchronized fun started() { requests++ }
    @Synchronized fun failed() { failures++ }
    @Synchronized fun ready(ms: Long) {
        val value=ms.coerceAtLeast(0)
        samples++
        total+=value
        maximum=maxOf(maximum,value)
    }
    @Synchronized fun snapshot()=Snapshot(requests,failures,samples,
        if(samples>0) (total+samples/2)/samples else null, if(samples>0) maximum else null)
}
