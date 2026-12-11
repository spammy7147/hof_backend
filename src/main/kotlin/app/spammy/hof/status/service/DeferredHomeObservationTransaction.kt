package app.spammy.hof.status.service

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.auth.repository.AccountAuthExecutionStateQueryRepository
import java.time.Instant
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/** A separate transaction per projection keeps failed writes isolated and skips a busy account row. */
@Service
class DeferredHomeObservationTransaction(
    private val accounts: AccountQueryRepository,
    private val authStates: AccountAuthExecutionStateQueryRepository,
) {
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun record(accountId: Long, lastHofLoginAt: Instant?, write: (HofAccountEntity) -> Boolean): Boolean? {
        val account = accounts.findByIdForUpdate(accountId, skipLocked = true) ?: return null
        if (account.lastLoginAt != lastHofLoginAt || authStates.findByAccountId(accountId)?.suspended == true) return false
        return write(account)
    }
}
