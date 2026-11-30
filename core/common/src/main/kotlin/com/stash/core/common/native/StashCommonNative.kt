package com.stash.core.common.native

/**
 * JNI bridge for core canonicalization & file-parsing primitives in `libstash_dsp.so`.
 */
object StashCommonNative {
    @Volatile
    var isLoaded: Boolean = try {
        System.loadLibrary("stash_dsp")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }
        private set

    internal fun loadFromPathForTest(absolutePath: String): Boolean {
        if (isLoaded) return true
        return try {
            System.load(absolutePath)
            isLoaded = true
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic external fun canonicalTitle(title: String): String?

    @JvmStatic external fun canonicalArtist(artist: String): String?

    @JvmStatic external fun flacReadFile(path: String): LongArray?
}
