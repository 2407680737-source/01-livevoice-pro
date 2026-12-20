package com.livevoice.studio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class AudioQueuePlayer {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var playExecutor = Executors.newSingleThreadExecutor()
    private val predecodeExecutor = Executors.newSingleThreadExecutor()
    private val playGen = AtomicInteger(0)
    private val stopRequested = AtomicBoolean(false)

    private data class ReadyPcm(val pcm: ShortArray, val sampleRate: Int, val channels: Int)
    private val predecodedMap = ConcurrentHashMap<String, ReadyPcm>()

    // Persistent AudioTrack reused across consecutive segments (eliminates hardware init pop!)
    @Volatile private var persistentTrack: AudioTrack? = null
    private val decodeGeneration = AtomicInteger()
    var onRoute: (AudioDeviceInfo?) -> Unit = {}
    private fun activeRoute(route: AudioRouting) {
        if (route !== (fallbackPlayer ?: persistentTrack) || stopRequested.get()) return
        runCatching { route.routedDevice }.getOrNull()?.let(onRoute)
    }
    private val routeListener = AudioRouting.OnRoutingChangedListener { activeRoute(it) }
    private fun attachRoute(route: AudioRouting) {
        runCatching { route.addOnRoutingChangedListener(routeListener, mainHandler) }
    }
    private fun sampleRoute(route: AudioRouting) {
        val gen = playGen.get()
        mainHandler.post { if (isCurrent(gen)) activeRoute(route) }
        mainHandler.postDelayed({ if (isCurrent(gen)) activeRoute(route) }, 160L)
    }
    private var trackSampleRate = 0
    private var trackChannels = 0
    // Same wrapping 32-bit frame counter as AudioTrack.playbackHeadPosition.
    private var submittedFrames = 0
    @Volatile private var held = false
    @Volatile internal var lastOutputMs = 0L
        private set

    // An explicit user pause is resumable. A live interruption uses cutOutput.
    @Synchronized fun holdOutput(): Int {
        if (!held) {
            persistentTrack?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause() }
            fallbackPlayer?.let { if (it.isPlaying) it.pause() }
            held = true
        }
        return persistentTrack?.playbackHeadPosition ?: 0
    }

    // Per-track gain only. Pause/resume still use the existing writer and
    // hardware playback head; never change the device's system volume.
    @Synchronized internal fun transitionGain(value:Float) {
        val gain=value.coerceIn(0f,1f)
        persistentTrack?.let { if(it.state==AudioTrack.STATE_INITIALIZED)it.setVolume(gain) }
    }

    @Synchronized fun frame(): Int = persistentTrack?.playbackHeadPosition ?: 0

    @Synchronized fun continueOutput(): Int {
        val head = persistentTrack?.playbackHeadPosition ?: 0
        if (held) {
            if (!stopRequested.get()) {
                persistentTrack?.play()
                fallbackPlayer?.start()
            }
            held = false
        }
        return head
    }

    // Run on the prep worker. MP3 size alone cannot detect a silent or cut-off take.
    fun verifyClip(file:File,text:String,keep:Boolean=false):Boolean =
        runCatching { requireClip(file,text,keep) }.isSuccess

    // A missing offline reply is a cache miss, while a failed live take needs
    // a useful diagnosis. Use the same checks without dropping the cause.
    internal fun requireClip(file:File,text:String,keep:Boolean) {
        val generation=decodeGeneration.get()
        try {
            if(!file.isFile || file.length()==0L)throw LiveTtsUnavailable("MP3 文件缺失或为空")
            val decoded=decodeToPcm16(file)?:throw LiveTtsUnavailable("MediaCodec 解码已取消")
            val pcm=trimSilenceAndRamp(decoded.pcm,decoded.sampleRate,decoded.channels,1.0f)
            val ms=SpeechReliability.decodedMs(pcm,decoded.sampleRate,decoded.channels)
            val min=SpeechReliability.minimumMs(text)
            if(ms<min)throw LiveTtsUnavailable("可听时长 "+ms+" ms，最低 "+min+" ms，"+decoded.sampleRate+" Hz")
            synchronized(this){
                if(generation!=decodeGeneration.get())throw LiveTtsUnavailable("音轨已重置")
                if(keep)predecodedMap[file.absolutePath]=ReadyPcm(pcm,decoded.sampleRate,decoded.channels)
            }
        } catch(e:LiveTtsUnavailable){
            throw e
        } catch(e:Exception){
            throw LiveTtsUnavailable("MP3 转 PCM 失败",e)
        }
    }

    // Fallback MediaPlayer for any exotic local file format
    @Volatile private var fallbackPlayer: MediaPlayer? = null
    private var fallbackTempFile: File? = null

    private fun isCurrent(gen: Int) = playGen.get() == gen && !stopRequested.get()

    /**
     * Pre-decodes, trims silence, and ramps PCM in background WHILE the current clip is playing,
     * so the next clip starts in < 5ms (true prepareGaplessNext!).
     */
    fun forget(file: File) { predecodedMap.remove(file.absolutePath) }

    fun predecodeAsync(file: File, volume: Float) {
        val generation = decodeGeneration.get()
        val key = file.absolutePath
        if (predecodedMap.containsKey(key) || !file.exists()) return
        predecodeExecutor.execute {
            if (decodeGeneration.get() != generation || predecodedMap.containsKey(key) || !file.exists()) return@execute
            try {
                // Keep RAM cache bounded (max 6 clips)
                if (predecodedMap.size >= 6) {
                    val firstKey = predecodedMap.keys().nextElement()
                    predecodedMap.remove(firstKey)
                }
                val decoded = decodeToPcm16(file) ?: return@execute
                if (decoded.pcm.isEmpty()) return@execute
                val trimmed = trimSilenceAndRamp(decoded.pcm, decoded.sampleRate, decoded.channels, volume)
                synchronized(this) {
                    if (decodeGeneration.get() == generation) predecodedMap[key] = ReadyPcm(trimmed, decoded.sampleRate, decoded.channels)
                }
            } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun playFile(
        file: File,
        deleteAfterPlay: Boolean,
        volume: Float,
        overlapMs: Long = 0L,
        waitForDrain: Boolean = false,
        onDrained: ((Long) -> Unit)? = null,
        onAdvancing: (() -> Unit)? = null,
        onComplete: (Boolean, String) -> Unit
    ) {
        val gen = playGen.incrementAndGet()
        stopRequested.set(false)
        stopFallbackPlayer()

        playExecutor.execute {
            var handedOff = false
            try {
                if (!isCurrent(gen)) return@execute
                // Fast path: use pre-decoded PCM from RAM (< 5ms handoff!)
                var ready = predecodedMap.remove(file.absolutePath)
                if (ready == null) {
                    val decoded = try { decodeToPcm16(file, gen) } catch(e:Exception) {
                        if(onAdvancing!=null)throw e
                        null // Legacy local audio still has the MediaPlayer fallback.
                    }
                    if (decoded != null && decoded.pcm.isNotEmpty()) {
                        val trimmed = trimSilenceAndRamp(decoded.pcm, decoded.sampleRate, decoded.channels, volume)
                        ready = ReadyPcm(trimmed, decoded.sampleRate, decoded.channels)
                    }
                }
                if (!isCurrent(gen)) return@execute
                if (ready != null && ready.pcm.isNotEmpty()) {
                    writeToPersistentTrack(ready.pcm, ready.sampleRate, ready.channels, gen, waitForDrain, onAdvancing)
                    if (isCurrent(gen) && onDrained!=null) runCatching {
                        onDrained(SpeechReliability.decodedMs(ready.pcm,ready.sampleRate,ready.channels))
                    }
                    mainHandler.post { if (isCurrent(gen)) onComplete(true, "") }
                } else {
                    check(onAdvancing == null) { "MediaCodec 未返回有效 PCM 帧" }
                    handedOff = mainHandler.post {
                        playWithFallbackMediaPlayer(file, deleteAfterPlay, volume, gen, onDrained, onComplete)
                    }
                }
            } catch (e: Exception) {
                synchronized(this) {
                    if (isCurrent(gen)) releaseTrack()
                }
                val message=playbackFailure(if(e is MediaCodec.CodecException)"MediaCodec "+e.errorCode else "音频输出",e)
                mainHandler.post { if (isCurrent(gen)) onComplete(false, message) }
            } finally {
                if (deleteAfterPlay && !handedOff) runCatching { file.delete() }
            }
        }
    }

    @Synchronized
    internal fun cutOutput() {
        playGen.incrementAndGet()
        stopRequested.set(true)
        held = false
        stopFallbackPlayer()
        flushTrack()
    }

    @Synchronized
    fun stop() {
        cutOutput()
        decodeGeneration.incrementAndGet()
        predecodedMap.clear()
    }

    // Invalidate late callbacks before replacing both the output and its
    // writer. The next clip recreates AudioTrack with its own decoded format.
    @Synchronized
    internal fun rebuildOutput() {
        stop()
        releaseTrack()
        val old=playExecutor
        playExecutor=Executors.newSingleThreadExecutor()
        old.shutdownNow()
    }

    private fun flushTrack() {
        val track = persistentTrack ?: return
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
            track.flush()
            submittedFrames = 0
        } catch (_: Exception) {
            releaseTrack()
        }
    }

    @Synchronized
    fun releaseAll() {
        stop()
        releaseTrack()
        playExecutor.shutdownNow()
        predecodeExecutor.shutdownNow()
    }

    private fun releaseTrack() {
        runCatching { (persistentTrack as? AudioRouting)?.removeOnRoutingChangedListener(routeListener) }
        try { persistentTrack?.release() } catch (_: Exception) {}
        persistentTrack = null
        submittedFrames = 0
        trackSampleRate = 0
        trackChannels = 0
    }

    private data class DecodedPcm(val pcm: ShortArray, val sampleRate: Int, val channels: Int)

    private fun decodeToPcm16(file: File, gen: Int? = null): DecodedPcm? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    format = f
                    break
                }
            }
            check(audioTrackIdx >= 0 && format != null) { "MediaExtractor 未找到音轨，文件大小 "+file.length()+" 字节" }
            extractor.selectTrack(audioTrackIdx)
            val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME)) { "MediaExtractor 缺少音频 MIME" }
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val outBytes = ByteArrayOutputStream(262144)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if ((gen != null && !isCurrent(gen)) || Thread.currentThread().isInterrupted) return null
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(4000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 4000)
                when {
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)!!
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)
                            outBytes.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                }
            }
            val raw = outBytes.toByteArray()
            check(raw.size >= 4) { "MediaCodec 输出仅 "+raw.size+" 字节，格式 "+mime }
            val shorts = ShortArray(raw.size / 2)
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
            DecodedPcm(shorts, sampleRate, channels.coerceIn(1, 2))
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun trimSilenceAndRamp(pcm: ShortArray, sampleRate: Int, channels: Int, volume: Float): ShortArray {
        val frameSize = (sampleRate / 100).coerceAtLeast(1) * channels
        val threshold = 360
        val total = pcm.size
        var startIdx = 0
        while (startIdx + frameSize < total) {
            var peak = 0
            for (i in startIdx until startIdx + frameSize) {
                val a = abs(pcm[i].toInt())
                if (a > peak) peak = a
            }
            if (peak >= threshold) break
            startIdx += frameSize
        }
        var endIdx = total
        while (endIdx - frameSize > startIdx) {
            var peak = 0
            for (i in (endIdx - frameSize) until endIdx) {
                val a = abs(pcm[i].toInt())
                if (a > peak) peak = a
            }
            if (peak >= threshold) break
            endIdx -= frameSize
        }

        val leadPad = (sampleRate * 25 / 1000) * channels
        val tailPad = (sampleRate * 75 / 1000) * channels
        val s = (startIdx - leadPad).coerceAtLeast(0)
        val e = (endIdx + tailPad).coerceAtMost(total)
        val out = if (e - s >= frameSize * 2) pcm.copyOfRange(s, e) else pcm.copyOf()

        SpokenLevel.balance(out,sampleRate,channels,volume)
        return out
    }

    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack {
        val existing = persistentTrack
        if (existing != null && trackSampleRate == sampleRate && trackChannels == channels && existing.state == AudioTrack.STATE_INITIALIZED) {
            if (!held && existing.playState != AudioTrack.PLAYSTATE_PLAYING) existing.play()
            return existing
        }
        try { existing?.stop() } catch (_: Exception) {}
        releaseTrack()
        val channelMask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minimum = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val minBuf = minimum.coerceAtLeast(8192)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        persistentTrack = track
        check(track.state==AudioTrack.STATE_INITIALIZED){
            "AudioTrack 初始化失败，state="+track.state+"，minBuffer="+minimum+"，"+sampleRate+" Hz，"+channels+" 声道"
        }
        attachRoute(track)
        if (!held) track.play()
        trackSampleRate = sampleRate
        trackChannels = channels
        return track
    }

    private fun writeToPersistentTrack(
        pcm: ShortArray, sampleRate: Int, channels: Int, gen: Int, waitForDrain: Boolean,
        onAdvancing: (() -> Unit)?
    ) {
        val track = synchronized(this) {
            if (!isCurrent(gen)) return
            try {
                ensureTrack(sampleRate, channels).also { sampleRoute(it) }
            } catch(e:Exception) {
                throw IllegalStateException("AudioTrack 初始化 · PCM16 "+sampleRate+" Hz / "+channels+" 声道",e)
            }
        }
        val chunk = (sampleRate / 20).coerceAtLeast(1) * channels
        val pad = ShortArray((sampleRate * 20 / 1000) * channels)
        var lastProgress = System.nanoTime()
        val audibleSample = if (onAdvancing == null) 0 else pcm.indexOfFirst { abs(it.toInt()) >= 120 }
        if (onAdvancing != null) check(audibleSample >= 0) { "当前音频无可听内容" }
        val firstFrame = submittedFrames + audibleSample / channels
        var waitingForHead = onAdvancing != null
        var observedHead = firstFrame
        var sampleAfter = 0L
        fun progress() {
            if (held || !isCurrent(gen)) return
            val ms=SystemClock.elapsedRealtime()
            if(!waitingForHead && ms<sampleAfter)return
            val head=track.playbackHeadPosition
            sampleAfter=ms+100L
            // Queued bytes and successful writes do not prove actual playout.
            if(head-observedHead>0 && isCurrent(gen)){
                lastOutputMs=ms
                observedHead=head
            }
            if (waitingForHead && head - firstFrame > 0) {
                waitingForHead = false
                if (BuildConfig.DEBUG) android.util.Log.i("DuoPlayback",
                    "audio_head=" + track.playbackHeadPosition + " voice_frame=" + firstFrame +
                        " route=" + track.routedDevice?.type + " rate=" + sampleRate)
                mainHandler.post { if (isCurrent(gen)) onAdvancing?.invoke() }
            }
        }
        fun waitForProgress() {
            if (held) lastProgress = System.nanoTime()
            progress()
            check(System.nanoTime() - lastProgress < 3_000_000_000L) { "AudioTrack 3 秒无进展，state="+track.state+"，playState="+track.playState }
            Thread.sleep(5)
        }

        fun writeAll(samples: ShortArray): Boolean {
            var offset = 0
            while (offset < samples.size) {
                val count = minOf(chunk, samples.size - offset)
                // Stop/flush cannot race a write. Never block the caller of stop() on a full buffer.
                val written = synchronized(this) {
                    if (!isCurrent(gen)) return false
                    if (held) return@synchronized 0
                    val n = track.write(samples, offset, count, AudioTrack.WRITE_NON_BLOCKING)
                    check(n in 0..count && n % channels == 0) { "AudioTrack.write 返回 $n，期望最多 $count 个采样" }
                    submittedFrames += n / channels
                    n
                }
                if (written == 0) {
                    waitForProgress()
                } else {
                    offset += written
                    lastProgress = System.nanoTime()
                    progress()
                }
            }
            return true
        }
        if (!writeAll(pcm) || !writeAll(pad) || !waitForDrain) return

        val target = synchronized(this) {
            if (!isCurrent(gen)) return
            submittedFrames
        }
        // Short utterances may not reach the device's streaming start threshold.
        // Prime with silence beyond the target, then discard it as soon as the clip ends.
        val extraFrames = synchronized(this) {
            if (!isCurrent(gen)) return
            track.bufferSizeInFrames - pcm.size / channels - pad.size / channels
        }
        if (extraFrames > 0 && !writeAll(ShortArray(extraFrames * channels))) return
        var lastHead: Int? = null
        while (true) {
            val head = synchronized(this) {
                if (!isCurrent(gen)) return
                progress()
                val position = track.playbackHeadPosition
                // Signed difference is valid across wrap because queued frames fit in the buffer.
                if (target - position <= 0) {
                    if (extraFrames > 0) flushTrack()
                    return
                }
                position
            }
            if (head != lastHead) {
                lastHead = head
                lastProgress = System.nanoTime()
            }
            waitForProgress()
        }
    }

    @Synchronized
    private fun playWithFallbackMediaPlayer(
        file: File,
        deleteAfterPlay: Boolean,
        volume: Float,
        gen: Int,
        onDrained: ((Long) -> Unit)?,
        onComplete: (Boolean, String) -> Unit
    ) {
        if (!isCurrent(gen)) {
            if (deleteAfterPlay) runCatching { file.delete() }
            return
        }
        stopFallbackPlayer()
        if (deleteAfterPlay) fallbackTempFile = file
        try {
            MediaPlayer().apply {
                fallbackPlayer = this
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                val v = volume.coerceIn(0.05f, 1.0f)
                setVolume(v, v)
                setOnCompletionListener { player ->
                    // MediaPlayer completion alone cannot attest to decoded frame count.
                    if (isCurrent(gen) && fallbackPlayer===player && onDrained!=null) runCatching { onDrained(0L) }
                    if (finishFallback(player, gen)) onComplete(true, "")
                }
                setOnErrorListener { player, w, e ->
                    if (finishFallback(player, gen)) onComplete(false, "MediaPlayer · what=$w，extra=$e")
                    true
                }
                prepare()
                if (android.os.Build.VERSION.SDK_INT >= 28) attachRoute(this)
                if (!held) start()
                if (android.os.Build.VERSION.SDK_INT >= 28) sampleRoute(this)
            }
        } catch (e: Exception) {
            stopFallbackPlayer()
            if (isCurrent(gen)) onComplete(false, playbackFailure("MediaPlayer",e))
        }
    }

    @Synchronized
    private fun finishFallback(player: MediaPlayer, gen: Int): Boolean {
        if (!isCurrent(gen) || fallbackPlayer !== player) return false
        stopFallbackPlayer()
        return true
    }

    private fun stopFallbackPlayer() {
        fallbackPlayer?.let {
            try { if (it.isPlaying) it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        fallbackPlayer = null
        runCatching { fallbackTempFile?.delete() }
        fallbackTempFile = null
    }
}
