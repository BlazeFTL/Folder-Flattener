package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UntanglerEngineTest {

    private fun tmp(): File = Files.createTempDirectory("flatten_test").toFile()

    private fun File.touch(rel: String): File {
        val f = File(this, rel)
        f.parentFile!!.mkdirs()
        f.writeText("x")
        return f
    }

    private fun names(dir: File): List<String> = (dir.list() ?: emptyArray()).sorted()

    @Test
    fun flattensDeepNesting() {
        val root = tmp()
        try {
            root.touch("A/B/C/f1.txt")
            root.touch("A/B/f3.txt")
            root.touch("A/f2.txt")
            val s = UntanglerEngine.process(root.absolutePath, false)
            assertEquals(listOf("f1.txt", "f2.txt", "f3.txt"), names(File(root, "A")))
            assertEquals(2, s.foldersFlattened)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolvesNameCollisions() {
        val root = tmp()
        try {
            root.touch("A/x.txt")
            root.touch("A/sub/x.txt")
            UntanglerEngine.process(root.absolutePath, false)
            assertEquals(listOf("x.txt", "x_1.txt"), names(File(root, "A")))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun promotesSingleFileAndRemovesFolder() {
        val root = tmp()
        try {
            root.touch("Solo/only.mp4")
            val s = UntanglerEngine.process(root.absolutePath, false)
            assertEquals(listOf("only.mp4"), names(root))
            assertEquals(1, s.filesPromoted)
            assertEquals(1, s.foldersDeleted)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun previewMatchesLiveRun() {
        fun build(root: File) {
            root.touch("Solo/only.txt")
            root.touch("Deep/L1/L2/a.txt")
            root.touch("Deep/L1/b.txt")
            root.touch("Deep/c.txt")
            File(root, "Empty").mkdirs()
            root.touch("Dup1/x.txt")
            root.touch("Dup2/x.txt")
            root.touch("Hidden/h.txt")
            root.touch("Hidden/.keep")
            root.touch("Mixed/g.txt")
            root.touch("Mixed/s/f.txt")
            root.touch("Mixed/s/.nomedia")
        }

        val previewRoot = tmp()
        val liveRoot = tmp()
        try {
            build(previewRoot)
            build(liveRoot)
            val before = previewRoot.walkTopDown().map { it.relativeTo(previewRoot).path }.sorted().toList()
            val preview = UntanglerEngine.process(previewRoot.absolutePath, true)
            val after = previewRoot.walkTopDown().map { it.relativeTo(previewRoot).path }.sorted().toList()
            assertEquals(before, after)

            val live = UntanglerEngine.process(liveRoot.absolutePath, false)
            assertEquals(live.filesPromoted, preview.filesPromoted)
            assertEquals(live.foldersDeleted, preview.foldersDeleted)
            assertEquals(live.foldersFlattened, preview.foldersFlattened)
            assertEquals(listOf("Deep", "Hidden", "Mixed", "h.txt", "only.txt", "x.txt", "x_1.txt").sorted(), names(liveRoot).sorted())
            assertTrue(File(liveRoot, "Hidden/.keep").exists())
            assertTrue(File(liveRoot, "Mixed/s/.nomedia").exists())
        } finally {
            previewRoot.deleteRecursively()
            liveRoot.deleteRecursively()
        }
    }

    @Test
    fun ignoresSymlinkedFolders() {
        val root = tmp()
        val outside = tmp()
        try {
            outside.touch("keep/me.txt")
            root.touch("A/f.txt")
            root.touch("A/g.txt")
            try {
                Files.createSymbolicLink(File(root, "A/link").toPath(), File(outside, "keep").toPath())
            } catch (e: Exception) {
                return
            }
            UntanglerEngine.process(root.absolutePath, false)
            assertTrue(File(outside, "keep/me.txt").exists())
            assertTrue(File(root, "A/f.txt").exists())
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun refusesStorageRoots() {
        assertTrue(UntanglerEngine.isProtectedTarget(File("/")))
        assertTrue(UntanglerEngine.isProtectedTarget(File("/storage")))
        assertTrue(UntanglerEngine.isProtectedTarget(File("/storage/emulated/0")))
        assertTrue(UntanglerEngine.isProtectedTarget(File("/storage/1A2B-3C4D")))
        assertTrue(UntanglerEngine.isProtectedTarget(File("/storage/emulated/0/Android/data")))
        assertFalse(UntanglerEngine.isProtectedTarget(File("/storage/emulated/0/Download")))
    }

    @Test
    fun uniqueNamesHandleDotfilesAndMultiExtensions() {
        val root = tmp()
        try {
            root.touch(".hidden")
            root.touch("a.tar.gz")
            assertEquals("_1".let { ".hidden$it" }, UntanglerEngine.findUniqueFile(root, ".hidden").name)
            assertEquals("a.tar_1.gz", UntanglerEngine.findUniqueFile(root, "a.tar.gz").name)
        } finally {
            root.deleteRecursively()
        }
    }
}
