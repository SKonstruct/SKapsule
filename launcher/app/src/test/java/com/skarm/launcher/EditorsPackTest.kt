package com.skarm.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class EditorsPackTest {
    @get:Rule val tmp = TemporaryFolder()

    private val sha = "a".repeat(64)
    private val mobileSha = "b".repeat(64)

    @Test fun mobileJarIsPreferredWhenPublished() {
        val m = EditorsPack.parseManifest(
            """{"jar":{"name":"skradle-editors.jar","sha256":"$sha","size":10},
               "mobile_jar":{"name":"skradle-editors-mobile.jar","sha256":"$mobileSha","size":5},
               "game":{"code_sha256":"${"C".repeat(64)}"}}""",
        )!!
        assertEquals("skradle-editors-mobile.jar", m.jarName)
        assertEquals(mobileSha, m.jarSha256)
        assertEquals(5L, m.jarSize)
        assertEquals("c".repeat(64), m.gameCodeSha256)
    }

    @Test fun olderManifestFallsBackToTheFullJar() {
        val m = EditorsPack.parseManifest(
            """{"jar":{"name":"skradle-editors.jar","sha256":"$sha","size":10},"game":{"code_sha256":"$sha"}}""",
        )!!
        assertEquals("skradle-editors.jar", m.jarName)
        assertEquals(10L, m.jarSize)
    }

    @Test fun brokenManifestIsRefused() {
        assertNull(EditorsPack.parseManifest("not json"))
        assertNull(EditorsPack.parseManifest("""{"jar":{"name":"x.jar","sha256":"abc","size":1},"game":{"code_sha256":"$sha"}}"""))
        assertNull(EditorsPack.parseManifest("""{"jar":{"name":"../x.jar","sha256":"$sha","size":1},"game":{"code_sha256":"$sha"}}"""))
    }

    @Test fun desktopLwjglAndNativesAreDropped() {
        assertTrue(EditorsPack.isDesktopNative("org/lwjgl/opengl/GL.class"))
        assertTrue(EditorsPack.isDesktopNative("META-INF/native/liblwjgl.dylib"))
        assertTrue(EditorsPack.isDesktopNative("windows/x64/lwjgl.dll"))
        assertFalse(EditorsPack.isDesktopNative("com/lucasluqui/silverweave/SilverweaveTool.class"))
        assertFalse(EditorsPack.isDesktopNative("com/threerings/opengl/Foo.class"))
    }

    @Test fun stripKeepsEverythingElse() {
        val src = tmp.newFile("in.jar")
        ZipOutputStream(src.outputStream()).use { z ->
            for (n in listOf("org/lwjgl/GL.class", "lib/x.so", "com/a/B.class", "rsrc/c.txt")) {
                z.putNextEntry(ZipEntry(n)); z.write(1); z.closeEntry()
            }
        }
        val out = tmp.newFile("out.jar")
        EditorsPack.strip(src, out)
        val names = ZipFile(out).use { z -> z.entries().asSequence().map { it.name }.toList() }
        assertEquals(listOf("com/a/B.class", "rsrc/c.txt"), names)
    }
}
