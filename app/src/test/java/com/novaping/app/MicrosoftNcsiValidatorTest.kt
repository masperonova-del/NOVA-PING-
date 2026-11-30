package com.novaping.app

import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicrosoftNcsiValidatorTest {
    @Test
    fun acceptsExpectedHttp200Body() {
        val result = MicrosoftNcsiValidator.assess(200, "Microsoft Connect Test")
        assertTrue(result.successful)
        assertNull(result.failure)
    }

    @Test
    fun acceptsExpectedBodyWithProtocolLineEnding() {
        val result = MicrosoftNcsiValidator.assess(200, "Microsoft Connect Test\r\n")
        assertTrue(result.successful)
    }

    @Test
    fun rejectsUnexpectedHttpStatusEvenWhenBodyMatches() {
        val result = MicrosoftNcsiValidator.assess(204, "Microsoft Connect Test")
        assertFalse(result.successful)
        assertEquals(NcsiHttpFailure.HTTP_STATUS, result.failure)
    }

    @Test
    fun rejectsWrongBodyWithHttp200() {
        val result = MicrosoftNcsiValidator.assess(200, "Captive portal login")
        assertFalse(result.successful)
        assertEquals(NcsiHttpFailure.CONTENT_MISMATCH, result.failure)
    }

    @Test
    fun doesNotAcceptExtraTextAroundExpectedBody() {
        val result = MicrosoftNcsiValidator.assess(200, "prefix Microsoft Connect Test suffix")
        assertFalse(result.successful)
        assertEquals(NcsiHttpFailure.CONTENT_MISMATCH, result.failure)
    }

    @Test
    fun rejectsUnexpectedLeadingOrTrailingSpaces() {
        val result = MicrosoftNcsiValidator.assess(200, " Microsoft Connect Test ")
        assertFalse(result.successful)
        assertEquals(NcsiHttpFailure.CONTENT_MISMATCH, result.failure)
    }

    @Test
    fun boundsOversizedResponseBodyBeforeValidation() {
        val oversizedBody = "Microsoft Connect Test\r\n" + "x".repeat(10_000)
        val boundedBody = NcsiResponseBodyReader.read(StringReader(oversizedBody))

        assertEquals("\u0000", boundedBody)
        val result = MicrosoftNcsiValidator.assess(200, boundedBody)
        assertFalse(result.successful)
        assertEquals(NcsiHttpFailure.CONTENT_MISMATCH, result.failure)
    }
}
