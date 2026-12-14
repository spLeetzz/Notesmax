package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConflictHelperTest {
    @Test
    fun buildGitConflictTextUsesPhoneAndDesktopMarkersWithNoTrailingNewline() {
        val result = ConflictHelper.buildGitConflictText("mine", "theirs")
        assertEquals(
            "<<<<<<< Phone (This Device)\nmine\n=======\ntheirs\n>>>>>>> Desktop",
            result,
        )
        assertFalse(result.endsWith("\n"))
    }

    @Test
    fun buildGitConflictTextTrimsTrailingWhitespaceFromBothSides() {
        // trimEnd() on each side collapses any trailing blank lines/spaces
        // to the single separator newline added by appendLine.
        assertEquals(
            "<<<<<<< Phone (This Device)\nmine\n=======\ntheirs\n>>>>>>> Desktop",
            ConflictHelper.buildGitConflictText("mine\n\n\n", "theirs\n"),
        )
        assertEquals(
            "<<<<<<< Phone (This Device)\nmine\n=======\ntheirs\n>>>>>>> Desktop",
            ConflictHelper.buildGitConflictText("mine  \t \n  ", "theirs   "),
        )
        // A single trailing newline does not leave a blank line behind.
        assertEquals(
            "<<<<<<< Phone (This Device)\nmine\n=======\ntheirs\n>>>>>>> Desktop",
            ConflictHelper.buildGitConflictText("mine\n", "theirs"),
        )
    }

    @Test
    fun buildGitConflictTextKeepsInteriorNewlinesAndBlankLines() {
        assertEquals(
            "<<<<<<< Phone (This Device)\n" +
                "mine one\nmine two\n\nmine four\n" +
                "=======\n" +
                "theirs one\ntheirs two\n" +
                ">>>>>>> Desktop",
            ConflictHelper.buildGitConflictText(
                "mine one\nmine two\n\nmine four",
                "theirs one\ntheirs two",
            ),
        )
    }

    @Test
    fun buildGitConflictTextEmptyAndWhitespaceOnlySidesBecomeEmptyLines() {
        assertEquals(
            "<<<<<<< Phone (This Device)\n\n=======\n\n>>>>>>> Desktop",
            ConflictHelper.buildGitConflictText("", ""),
        )
        assertEquals(
            "<<<<<<< Phone (This Device)\n\n=======\ntheirs\n>>>>>>> Desktop",
            ConflictHelper.buildGitConflictText("   \n\t  ", "theirs"),
        )
    }

    @Test
    fun buildGitConflictTextPreservesLeadingWhitespaceAndInteriorTrailingSpaces() {
        // trimEnd() only: leading whitespace and spaces before an interior
        // newline survive; spaces at the very end of each side do not.
        assertEquals(
            "<<<<<<< Phone (This Device)\n" +
                "  mine  \n  next line\n" +
                "=======\n" +
                "\ttheirs\t\nsecond\n" +
                ">>>>>>> Desktop",
            ConflictHelper.buildGitConflictText(
                "  mine  \n  next line  ",
                "\ttheirs\t\nsecond\t",
            ),
        )
    }
}
