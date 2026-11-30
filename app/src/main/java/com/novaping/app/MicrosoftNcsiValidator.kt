package com.novaping.app

/**
 * Protocol-level validation for Microsoft's Network Connectivity Status Indicator
 * HTTP probe. This result is deliberately separate from HTTPS latency metrics.
 */
enum class NcsiHttpFailure(val label: String) {
    HTTP_STATUS("Code HTTP inattendu"),
    CONTENT_MISMATCH("Contenu inattendu")
}

data class NcsiHttpAssessment(
    val successful: Boolean,
    val httpStatus: Int,
    val failure: NcsiHttpFailure? = null
)

object MicrosoftNcsiValidator {
    const val EXPECTED_BODY = "Microsoft Connect Test"

    /**
     * Accepts only HTTP 200 and the documented response body.
     * Surrounding protocol whitespace (CR/LF) is ignored; other content is not.
     */
    fun assess(httpStatus: Int, responseBody: String): NcsiHttpAssessment {
        if (httpStatus != 200) {
            return NcsiHttpAssessment(
                successful = false,
                httpStatus = httpStatus,
                failure = NcsiHttpFailure.HTTP_STATUS
            )
        }

        val normalizedBody = responseBody.trim('\r', '\n')
        if (normalizedBody != EXPECTED_BODY) {
            return NcsiHttpAssessment(
                successful = false,
                httpStatus = httpStatus,
                failure = NcsiHttpFailure.CONTENT_MISMATCH
            )
        }

        return NcsiHttpAssessment(successful = true, httpStatus = httpStatus)
    }
}
