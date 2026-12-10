package app.spammy.hof.common.error

import com.fasterxml.jackson.annotation.JsonInclude
import java.time.Instant

/**
 * 모든 API 에러가 공통으로 내려주는 응답 형식이다.
 */
data class ErrorResponse(
    val code: String,
    val message: String,
    val timestamp: Instant,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val details: ApiErrorDetails? = null,
)

/** 에러 코드에 필요한 구조화된 API 응답 세부 정보다. */
interface ApiErrorDetails
