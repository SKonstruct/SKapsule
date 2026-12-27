package com.skarm.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

/** The same cases run on iOS (Tests/SKNewsMotionTests.m). */
class NewsMotionTest {
    @Test fun `the wave needs shaders`() {
        assertEquals(NewsMotion.WAVE, NewsMotion.of(animations = true, batterySaver = false, shaders = true))
        assertEquals(NewsMotion.FADE, NewsMotion.of(animations = true, batterySaver = false, shaders = false))
    }

    @Test fun `battery saver keeps the plain slide`() {
        assertEquals(NewsMotion.SLIDE, NewsMotion.of(animations = true, batterySaver = true, shaders = true))
        assertEquals(NewsMotion.SLIDE, NewsMotion.of(animations = true, batterySaver = true, shaders = false))
    }

    @Test fun `without animations nothing moves by itself, battery saver or not`() {
        assertEquals(NewsMotion.STILL, NewsMotion.of(animations = false, batterySaver = false, shaders = true))
        assertEquals(NewsMotion.STILL, NewsMotion.of(animations = false, batterySaver = true, shaders = true))
    }
}
