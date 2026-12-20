package com.livevoice.studio

import kotlin.math.abs
import kotlin.math.sqrt

// Measure only voiced 10 ms frames. Keep a single conservative gain through
// the whole sentence, so syllables and breaths never pump against each other.
internal object SpokenLevel {
    fun balance(out:ShortArray,rate:Int,channels:Int,volume:Float) {
        val block=(rate/100).coerceAtLeast(1)*channels
        var peak=0
        var energy=0.0
        var voiced=0
        for(start in out.indices step block){
            val end=minOf(start+block,out.size)
            var sum=0.0
            for(i in start until end) {
                val a=abs(out[i].toInt())
                peak=maxOf(peak,a)
                sum+=a.toDouble()*a
            }
            if(sum>400.0*400*(end-start)){
                energy+=sum
                voiced+=end-start
            }
        }
        if(peak==0)return
        val correction=if(voiced>0) (3900.0/sqrt(energy/voiced)).coerceIn(.60,1.50) else 1.0
        val gain=volume.coerceIn(.05f,1f)*minOf(correction,31000.0/peak)
        val frames=out.size/channels
        val fadeIn=minOf(rate*18/1000,frames/4).coerceAtLeast(1)
        val fadeOut=minOf(rate*28/1000,frames/4).coerceAtLeast(1)
        for(i in out.indices){
            val frame=i/channels
            val edge=when {
                frame<fadeIn->frame.toDouble()/fadeIn
                frame>=frames-fadeOut->(frames-1-frame).toDouble()/fadeOut
                else->1.0
            }
            out[i]=(out[i]*gain*edge*edge*(3-2*edge)).toInt().toShort()
        }
    }
}
