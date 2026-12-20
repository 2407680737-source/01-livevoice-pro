package com.livevoice.studio

// Only a short local diagnostic is sent to the dashboard. Never include
// account tokens, query strings, private files or the complete stack trace.
internal fun playbackFailure(stage:String,error:Throwable):String {
    val cause=error.cause?.takeIf { it!==error }
    fun detail(t:Throwable):String {
        val type=when(t){
            is LiveTtsUnavailable->"实时语音"
            else->t.javaClass.simpleName.ifBlank { "Exception" }
        }
        val message=t.message.orEmpty()
            .replace(Regex("""(?i)https?://\S+|/(?:data|storage|sdcard)/\S+"""),"[路径]")
            .replace(Regex("""(?i)(?:bearer|authorization|token|deviceid|api[_-]?key|password)\s*[:=]?\s*\S+|sk-[a-zA-Z0-9_-]+"""),"[已隐藏]")
            .replace(Regex("""[\r\n\t]+""")," ").trim().take(118)
        return if(message.isEmpty())type else "$type · $message"
    }
    val reason=if(cause==null)detail(error) else detail(error)+" / "+detail(cause)
    return "$stage · $reason"
}
