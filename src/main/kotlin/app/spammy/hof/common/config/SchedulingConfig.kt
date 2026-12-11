package app.spammy.hof.common.config

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * 프로덕션·개발 환경에서 `@Scheduled` 작업을 활성화한다.
 * 테스트 프로파일에서는 `hof.scheduling.enabled=false`로 백그라운드 주기 실행을 차단한다.
 */
@Configuration
@ConditionalOnProperty(
    name = ["hof.scheduling.enabled"],
    havingValue = "true",
    matchIfMissing = true,
)
@EnableScheduling
class SchedulingConfig
