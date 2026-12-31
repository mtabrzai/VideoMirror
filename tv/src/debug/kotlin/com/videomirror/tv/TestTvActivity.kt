package com.videomirror.tv

/**
 * The TV app with a room code that a test chooses. With "stay" it keeps going behind other apps, so
 * that one test device can be TV and phone at once. Only in debug builds.
 */
class TestTvActivity : TvActivity() {
    private val stay get() = intent.getBooleanExtra("stay", false) && !isFinishing

    override fun firstCode() = intent.getStringExtra("code").orEmpty()

    override fun close() {
        if (!stay) super.close()
    }
}
