package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.transfer.FileNamePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNamePolicyTest {
    @Test
    fun sanitizeStripsPathsAndUnsafeCharacters() {
        assertEquals("evil.txt", FileNamePolicy.sanitize("../../etc/evil.txt"))
        assertEquals("passwd", FileNamePolicy.sanitize("C:\\Users\\alice\\passwd"))
        assertEquals("a_b_c_.txt", FileNamePolicy.sanitize("a:b*c?.txt"))
        assertEquals("line break.txt", FileNamePolicy.sanitize("line\nbreak.txt"))
        assertEquals("未命名文件", FileNamePolicy.sanitize("   "))
        assertEquals("未命名文件", FileNamePolicy.sanitize(".."))
        assertEquals("未命名文件", FileNamePolicy.sanitize("/"))
        assertEquals("已隐藏", FileNamePolicy.sanitize("已隐藏\u0000"))
    }

    @Test
    fun sanitizeRefusesNamesThatLookLikeInternalParts() {
        assertTrue(FileNamePolicy.isPartName(".lanxfer-1234abcd-5678.part"))
        assertFalse(FileNamePolicy.isPartName("report.part"))
        assertFalse(FileNamePolicy.isPartName(".lanxfer-..part"))
        assertEquals("未命名文件", FileNamePolicy.sanitize(".lanxfer-1234abcd.part"))
    }

    @Test
    fun newPartNameMatchesRecognizer() {
        val name = FileNamePolicy.newPartName()
        assertTrue(name.startsWith(".lanxfer-"))
        assertTrue(name.endsWith(".part"))
        assertTrue(FileNamePolicy.isPartName(name))
    }

    @Test
    fun conflictResolutionMatchesPlanningStyle() {
        assertEquals("报告.pdf", FileNamePolicy.resolveConflict("报告.pdf", emptyList()))
        assertEquals("报告 (1).pdf", FileNamePolicy.resolveConflict("报告.pdf", listOf("报告.pdf")))
        assertEquals(
            "报告 (3).pdf",
            FileNamePolicy.resolveConflict("报告.pdf", listOf("报告.pdf", "报告 (1).pdf", "报告 (2).pdf"))
        )
        assertEquals("README (1)", FileNamePolicy.resolveConflict("README", listOf("README")))
        assertEquals("photo (1).jpg", FileNamePolicy.resolveConflict("photo.jpg", listOf("Photo.JPG")))
        assertEquals(".env (1)", FileNamePolicy.resolveConflict(".env", listOf(".env")))
        assertEquals("archive.tar (1).gz", FileNamePolicy.resolveConflict("archive.tar.gz", listOf("archive.tar.gz")))
        assertEquals("未命名文件 (1)", FileNamePolicy.resolveConflict("..", listOf("未命名文件")))
    }

    @Test
    fun conflictResolutionSanitizesBeforeChecking() {
        assertEquals("报告 (1).pdf", FileNamePolicy.resolveConflict("../../报告.pdf", listOf("报告.pdf")))
    }

    @Test
    fun longNamesKeepExtensionWithinLimit() {
        val longName = "a".repeat(400) + ".pdf"
        val resolved = FileNamePolicy.resolveConflict(longName, emptyList())
        assertTrue(resolved.length <= 180)
        assertTrue(resolved.endsWith(".pdf"))
    }
}
