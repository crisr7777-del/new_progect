package com.voiceclean.app

/** JNI bridge to the C engine (RNNoise + voice chain + loudness limiter). */
object NativeDsp {
    init {
        System.loadLibrary("voiceclean")
    }

    external fun engineCreate(inRate: Int, denoise: Float, dereverb: Float, eq: Float, compress: Float): Long
    external fun engineMaxOut(handle: Long, n: Int): Int
    external fun engineFlushMax(handle: Long): Int
    external fun engineProcess(handle: Long, input: FloatArray, n: Int, out: FloatArray): Int
    external fun engineFlush(handle: Long, out: FloatArray): Int
    external fun engineLoudness(handle: Long): Double
    external fun engineDestroy(handle: Long)

    external fun limiterCreate(gainDb: Float, ceilingDb: Float): Long
    external fun limiterProcess(handle: Long, input: FloatArray, n: Int, out: FloatArray): Int
    external fun limiterFlush(handle: Long, out: FloatArray): Int
    external fun limiterLoudness(handle: Long): Double
    external fun limiterDestroy(handle: Long)
}
