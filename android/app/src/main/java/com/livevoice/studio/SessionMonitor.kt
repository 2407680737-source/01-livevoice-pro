package com.livevoice.studio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/** Called on the main thread. Only counters and route transitions are persisted. */
internal class SessionMonitor(context: Context, private val alert: (String) -> Unit) {
    private val folder = File(context.filesDir,"broadcast-sessions")
    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private var data: RouteLedger? = null
    private var tts = TtsStats()
    private var deviceId = -1
    private var transitions = ArrayDeque<JSONObject>()
    private var mode = ""
    private var startedAt = 0L
    private lateinit var log: File
    private val removed = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(devices: Array<out AudioDeviceInfo>) {
            if (data?.output == RouteLedger.Output.USB && devices.any { it.id == deviceId }) route(null)
        }
    }
    private val periodic = object : Runnable {
        override fun run() {
            if (data == null) return
            save(false)
            handler.postDelayed(this, 30000L)
        }
    }
    fun begin(engine: String): TtsStats {
        end()
        tts = TtsStats()
        startedAt = System.currentTimeMillis()
        mode = engine
        transitions.clear()
        deviceId = -1
        data = RouteLedger(SystemClock.elapsedRealtime())
        log = File(folder, startedAt.toString()+"-"+java.util.UUID.randomUUID()+".json")
        runCatching { manager.registerAudioDeviceCallback(removed,handler) }
        periodic.run()
        return tts
    }
    fun route(device: AudioDeviceInfo?) {
        val ledger = data ?: return
        val type = when (device?.type) {
            null -> RouteLedger.Output.UNKNOWN
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET -> RouteLedger.Output.USB
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> RouteLedger.Output.SPEAKER
            else -> RouteLedger.Output.OTHER
        }
        deviceId = device?.id ?: -1
        val now = SystemClock.elapsedRealtime()
        if (!ledger.route(now,type)) return
        if (transitions.size >= 128) transitions.removeFirst()
        transitions.addLast(JSONObject().put("atMs",now-ledger.started).put("output",type.name).put("warning",ledger.warning))
        alert(ledger.warning)
        save(false)
    }
    fun delivered(actor: String, cached: Boolean) {
        data?.delivered(actor,cached) ?: return
        save(false)
    }
    fun end() {
        if (data == null) return
        handler.removeCallbacks(periodic)
        runCatching { manager.unregisterAudioDeviceCallback(removed) }
        save(true)
        data = null
        alert("")
    }
    private fun save(done: Boolean) {
        val d = data ?: return
        val now = SystemClock.elapsedRealtime()
        d.tick(now)
        val elapsed = now-d.started
        val path = log
        val cloud=tts.snapshot()
        val text = JSONObject().put("startedAt",startedAt).put("elapsedMs",elapsed).put("ended",done)
            .put("ttsRequests",cloud.requests).put("ttsFailures",cloud.failures)
            .put("ttsFirstFrameMs",JSONObject().put("samples",cloud.samples)
                .put("avg",cloud.averageMs ?: JSONObject.NULL).put("max",cloud.maxMs ?: JSONObject.NULL))
            .put("engine",mode).put("usbMs",d.usbMs).put("unknownMs",d.unknownMs)
            .put("usbRatio",if (elapsed > 0) d.usbMs.toDouble()/elapsed else 0.0)
            .put("usbDropouts",d.warnings).put("routes",JSONArray(transitions.toList()))
            .put("mode",when {
                d.cache > 0 && d.synth > 0 -> "mixed"
                d.cache > 0 -> "cached"
                d.synth > 0 -> "synthesized"
                d.local > 0 -> "local"
                else -> "none"
            }).put("synthesized",d.synth).put("cached",d.cache).put("local",d.local)
            .put("completed",JSONObject().apply { d.counts.forEach { (actor,total) -> put(actor,total) } }).toString()
        writer.execute {
            runCatching {
                folder.mkdirs()
                val file = AtomicFile(path)
                val out = file.startWrite()
                try {
                    out.write(text.toByteArray(Charsets.UTF_8))
                    file.finishWrite(out)
                } catch (e: Exception) { file.failWrite(out); throw e }
                if (done) folder.listFiles()?.filter { it.isFile && it.extension == "json" }
                    ?.sortedByDescending { it.lastModified() }?.drop(90)?.forEach { it.delete() }
            }.onFailure { Log.w("BroadcastStats","Session file write failed",it) }
        }
    }
    companion object { private val writer = Executors.newSingleThreadExecutor() }
}
