package com.livevoice.studio

/** Monotonic accounting. Unknown time is never credited as USB time. */
internal class RouteLedger(val started: Long) {
    enum class Output { UNKNOWN, USB, SPEAKER, OTHER }
    var output = Output.UNKNOWN
        private set
    var usbMs = 0L
        private set
    var unknownMs = 0L
        private set
    var usbSeen = false
        private set
    var warning = ""
        private set
    var warnings = 0
        private set
    var cache = 0
    var synth = 0
    var local = 0
    val counts = mutableMapOf("chat" to 0, "enter" to 0, "clock" to 0)
    private var last = started

    fun tick(now: Long) {
        val delta = (now-last).coerceAtLeast(0)
        if (output == Output.USB) usbMs += delta
        if (output == Output.UNKNOWN) unknownMs += delta
        last = maxOf(now,last)
    }
    fun route(now: Long, to: Output): Boolean {
        tick(now)
        if (output == to) return false
        output = to
        if (to == Output.USB) usbSeen = true
        val old = warning
        warning = when {
            !usbSeen || to == Output.USB -> ""
            to == Output.SPEAKER -> "USB 声卡已断开，已切到手机外放"
            else -> "USB 声卡输出中断，请检查音频路由"
        }
        if (old.isEmpty() && warning.isNotEmpty()) warnings++
        return true
    }
    fun delivered(actor: String, cached: Boolean) {
        when {
            actor == "local" -> local++
            cached -> cache++
            else -> synth++
        }
        if (actor in counts) counts[actor] = counts.getValue(actor) + 1
    }
}
