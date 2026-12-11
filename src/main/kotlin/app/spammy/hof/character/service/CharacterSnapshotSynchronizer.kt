package app.spammy.hof.character.service

import app.spammy.hof.account.entity.HofAccountEntity
import app.spammy.hof.account.repository.AccountQueryRepository
import app.spammy.hof.account.repository.CookieQueryRepository
import app.spammy.hof.character.dto.CharacterDetailResponse
import app.spammy.hof.character.dto.CharacterResponse
import app.spammy.hof.character.entity.CharacterLifecycle
import app.spammy.hof.character.entity.CharacterRecoveryStatus
import app.spammy.hof.character.entity.CharacterSection
import app.spammy.hof.character.entity.CharacterSectionSyncStatus
import app.spammy.hof.character.repository.CharacterQueryRepository
import app.spammy.hof.common.time.TimeProvider
import app.spammy.hof.external.client.AccountHofGateway
import app.spammy.hof.external.client.HofRequestFactory
import app.spammy.hof.external.model.HofCharacter
import app.spammy.hof.external.model.HofEquipmentCandidate
import app.spammy.hof.external.parser.CharacterDetailParser
import app.spammy.hof.external.parser.CharacterPageParseResult
import app.spammy.hof.external.parser.CharacterPageSection
import app.spammy.hof.external.parser.CharacterSectionParseResult
import app.spammy.hof.town.common.service.AccountHofMutationFence
import java.net.URI
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Service

/** 캐릭터 페이지 조회 정책과 구역별 snapshot 저장을 한 경계로 묶는다. */
@Service
class CharacterSnapshotSynchronizer(
    private val accountQueryRepository: AccountQueryRepository,
    private val cookieQueryRepository: CookieQueryRepository,
    private val characterQueryRepository: CharacterQueryRepository,
    private val characterService: CharacterService,
    private val snapshotWriter: CharacterSnapshotWriter,
    private val requestFactory: HofRequestFactory,
    private val gateway: AccountHofGateway,
    private val detailParser: CharacterDetailParser,
    private val timeProvider: TimeProvider,
    private val mutationFence: AccountHofMutationFence,
) {
    fun refresh(
        accountId: Long,
        characterId: Long,
        sections: Set<CharacterSection> = NORMAL_SECTIONS,
    ): CharacterDetailResponse = mutationFence.execute(accountId) {
        val account = accountQueryRepository.findById(accountId)
            ?: error("HOF 계정을 찾지 못했습니다.")
        val character = characterQueryRepository.findByAccountIdAndId(accountId, characterId)
            ?: error("캐릭터를 찾지 못했습니다: $characterId")
        check(character.lifecycle == CharacterLifecycle.ACTIVE) { "현재 HOF에서 사용 중인 캐릭터가 아닙니다." }
        val hofCharacterId = character.hofCharacterId
        val cookies = cookieQueryRepository.findValueMapByAccountId(accountId)
        check(cookies.isNotEmpty()) { "저장된 HOF 로그인 쿠키가 없습니다." }
        synchronize(
            account = account,
            cookies = cookies,
            rosterCharacter = HofCharacter(
                id = hofCharacterId,
                name = character.name,
                level = character.level,
                job = character.job,
            ),
            force = true,
            sections = sections,
        )
        characterService.findDetailById(accountId, characterId)
    }

    fun writeParsed(
        accountId: Long,
        hofCharacterId: String,
        parsed: CharacterPageParseResult,
        sections: Set<CharacterSection> = NORMAL_SECTIONS,
    ): CharacterDetailResponse = mutationFence.execute(accountId) {
        val character = characterQueryRepository.findByAccountIdAndHofCharacterId(accountId, hofCharacterId)
            ?: error("캐릭터를 찾지 못했습니다: $hofCharacterId")
        snapshotWriter.write(character, parsed, timeProvider.now(), sections)
        characterService.findDetail(accountId, hofCharacterId)
    }

    fun writeEquipmentCandidateSubset(
        accountId: Long,
        hofCharacterId: String,
        observed: List<HofEquipmentCandidate>,
        typeCodes: Set<String>,
    ): CharacterDetailResponse = mutationFence.execute(accountId) {
        val character = characterQueryRepository.findByAccountIdAndHofCharacterId(accountId, hofCharacterId)
            ?: error("캐릭터를 찾지 못했습니다: $hofCharacterId")
        snapshotWriter.writeEquipmentCandidateSubset(character, observed, typeCodes, timeProvider.now())
        characterService.findDetail(accountId, hofCharacterId)
    }

    /** 호출자가 보유한 계정 fence 안에서 명단의 안정 기록과 현재 HOF ID를 확인한다. */
    internal fun synchronizeObserved(
        accountId: Long,
        characterId: Long?,
        expectedHofCharacterId: String,
    ): CharacterResponse {
        fun currentTarget() = checkNotNull(
            characterId?.let { characterQueryRepository.findByAccountIdAndId(accountId, it) }
                ?.takeIf { it.hofCharacterId == expectedHofCharacterId && it.lifecycle == CharacterLifecycle.ACTIVE },
        ) { "동기화 대상 캐릭터가 변경되었습니다: $expectedHofCharacterId" }

        currentTarget()
        val cookies = cookieQueryRepository.findValueMapByAccountId(accountId)
        check(cookies.isNotEmpty()) { "저장된 HOF 로그인 쿠키가 없습니다." }
        val response = gateway.execute(accountId, requestFactory.characterPage(expectedHofCharacterId), cookies)
        // 원본 응답이 홈으로 이동하면 gateway의 명단 관측도 같은 잠금 안에서 실행된다.
        val character = currentTarget()
        val observedIds = URI(response.finalUrl).rawQuery.orEmpty().split('&')
            .filter { it.substringBefore('=') == "char" }
            .map { it.substringAfter('=', "") }
        check(observedIds == listOf(expectedHofCharacterId)) { "요청한 캐릭터의 상세 응답을 확인하지 못했습니다." }
        val parsed = detailParser.parsePage(expectedHofCharacterId, response.body)
        snapshotWriter.write(character, parsed, timeProvider.now(), NORMAL_SECTIONS)
        return currentResponse(accountId, expectedHofCharacterId)
    }

    fun synchronize(
        account: HofAccountEntity,
        cookies: Map<String, String>,
        rosterCharacter: HofCharacter,
        force: Boolean = false,
        sections: Set<CharacterSection> = NORMAL_SECTIONS,
    ): CharacterResponse = mutationFence.execute(account.id) {
        val before = characterQueryRepository.findByAccountIdAndHofCharacterId(account.id, rosterCharacter.id)
        val wasMissing = before?.lifecycle == CharacterLifecycle.MISSING

        // roster 관측은 상세 성공 여부와 무관하게 ACTIVE/lastSeenAt을 먼저 복원한다.
        characterService.upsertCharacterSnapshot(account, rosterCharacter, HofCharacter(id = rosterCharacter.id))
        val character = characterQueryRepository.findByAccountIdAndHofCharacterId(account.id, rosterCharacter.id)
            ?: error("캐릭터 기본 snapshot을 저장하지 못했습니다: ${rosterCharacter.id}")

        if (!force && !wasMissing && isFresh(character.id, sections, timeProvider.now())) {
            return@execute currentResponse(account.id, rosterCharacter.id)
        }

        val response = gateway.execute(account.id, requestFactory.characterPage(rosterCharacter.id), cookies)
        val parsed = detailParser.parsePage(rosterCharacter.id, response.body)
        snapshotWriter.write(character, parsed, timeProvider.now(), sections)
        currentResponse(account.id, rosterCharacter.id)
    }

    fun isFresh(
        characterId: Long,
        sections: Set<CharacterSection> = NORMAL_SECTIONS,
        now: Instant = timeProvider.now(),
    ): Boolean {
        if (sections.isEmpty()) return false
        val cutoff = now.minus(FRESHNESS)
        val states = characterQueryRepository.findSectionStates(characterId).associateBy { it.section }
        return sections.all { section ->
            val state = states[section]
            state?.status == CharacterSectionSyncStatus.SUCCESS &&
                state.lastSucceededAt?.isBefore(cutoff) == false
        }
    }

    private fun currentResponse(accountId: Long, hofCharacterId: String): CharacterResponse =
        characterService.findAll(accountId).single { it.hofCharacterId == hofCharacterId }

    companion object {
        val FRESHNESS: Duration = Duration.ofMinutes(30)
        val NORMAL_SECTIONS: Set<CharacterSection> = CharacterSection.entries
            .filterNotTo(linkedSetOf()) { it == CharacterSection.MANAGEMENT }
    }
}

/** 깊은 동기화가 HOF에서 수행해야 하는 상태 전환. Task 6의 typed 명령 실행기가 이 port를 구현한다. */
interface CharacterDeepSyncRemote {
    fun captureCurrent(): CharacterPageParseResult
    fun loadSavedPattern(slotCode: String, beforeChange: CharacterSyncBeforeChange): CharacterPageParseResult
    fun loadEquipmentPreset(slotNumber: Int, beforeChange: CharacterSyncBeforeChange): CharacterPageParseResult
    fun restoreCurrent(
        original: CharacterRestoreState,
        beforeChange: CharacterSyncBeforeChange,
        afterChange: (CharacterPageParseResult) -> Unit,
    ): CharacterPageParseResult
}

/** 깊은 동기화에서 관측한 현재/저장 설정을 영속화하는 port. */
interface CharacterDeepSyncStore {
    fun loadCheckpoint(): CharacterDeepSyncCheckpoint?
    fun saveCheckpoint(checkpoint: CharacterDeepSyncCheckpoint)
    fun saveCurrent(snapshot: CharacterPageParseResult)
    fun savePatternSlot(slotCode: String, snapshot: CharacterPageParseResult)
    fun saveEquipmentPreset(slotNumber: Int, snapshot: CharacterPageParseResult)
}

data class CharacterDeepSyncProgress(
    val phase: CharacterDeepSyncPhase,
    val completedSteps: Int,
    val totalSteps: Int,
    val patternSlotCode: String? = null,
    val equipmentSlotNumber: Int? = null,
)

enum class CharacterDeepSyncPhase { CURRENT, SAVED_PATTERN, EQUIPMENT_PRESET, RESTORE, COMPLETED }

/** 최초 원본은 첫 변경 전에 저장하고 재실행에서도 같은 작업의 원본만 사용한다. */
class CharacterDeepSyncOrchestrator {
    fun synchronize(
        remote: CharacterDeepSyncRemote,
        store: CharacterDeepSyncStore,
        report: (CharacterDeepSyncProgress) -> Unit = {},
    ) {
        val current = remote.captureCurrent()
        var checkpoint = store.loadCheckpoint() ?: CharacterDeepSyncCheckpoint(CharacterRestoreState.capture(current))
            .also(store::saveCheckpoint)
        checkpoint.requireExpected(CharacterRestoreState.capture(current))
        val beforeChange: CharacterSyncBeforeChange = { state, change ->
            checkpoint.requireExpected(state)
            checkpoint = checkpoint.copy(observed = CharacterSyncObservation.from(state), pendingChange = change)
            store.saveCheckpoint(checkpoint)
        }
        fun recordObservation(page: CharacterPageParseResult) {
            val state = CharacterRestoreState.capture(page)
            // 정상 명령 뒤 완전하게 읽은 서버 값은 예측하지 않는다. 미확정 재시작 검사는 별도로 유지한다.
            check(state.hofCharacterId == checkpoint.original.hofCharacterId) { "복원 원본과 현재 HOF 캐릭터가 다릅니다." }
            checkpoint = checkpoint.copy(observed = CharacterSyncObservation.from(state), pendingChange = null)
            store.saveCheckpoint(checkpoint)
        }
        val patternSlots = current.snapshot.patternSlots.filter { it.canLoad }
        val equipmentSlots = current.equipmentPresetSlots.sorted()
        val total = 1 + patternSlots.size + equipmentSlots.size + 1
        var completed = 0
        if (checkpoint.status == CharacterRecoveryStatus.RESTORED) {
            check(CharacterRestoreState.capture(current) == checkpoint.original) { "복원 완료 후 원본 서버의 설정이 변경되었습니다." }
            checkpoint.collectionError?.let { error(it) }
            check(checkpoint.collectionComplete) { "저장 설정 수집이 완료되지 않았습니다." }
            report(CharacterDeepSyncProgress(CharacterDeepSyncPhase.COMPLETED, total, total))
            return
        }
        check(checkpoint.status in setOf(
            CharacterRecoveryStatus.REQUIRED,
            CharacterRecoveryStatus.RESTORING,
        )) { "자동 복원을 진행할 수 없는 작업입니다." }
        // 새 원본 캡처와 일반 현재 snapshot 갱신은 서로 다른 책임이다.
        var collectionFailure: Exception? = null
        try {
            store.saveCurrent(current)
            report(CharacterDeepSyncProgress(CharacterDeepSyncPhase.CURRENT, ++completed, total))
            if (checkpoint.status == CharacterRecoveryStatus.REQUIRED && !checkpoint.collectionComplete && checkpoint.collectionError == null) {
                check(current.sections[CharacterPageSection.SAVED_PATTERNS] is CharacterSectionParseResult.Success) {
                    "원본 서버의 저장 패턴 구역을 완전히 확인하지 못했습니다."
                }
                // Stock은 장비 저장 폼 다음 구역이다. 뒤쪽까지 읽지 못한 화면에서 폼 부재를 확정하지 않는다.
                check(equipmentSlots.size == 2 || current.sections[CharacterPageSection.EQUIPMENT_CANDIDATES] is CharacterSectionParseResult.Success) {
                    "원본 서버의 장비 저장 구역을 완전히 확인하지 못했습니다."
                }
                patternSlots.forEach { slot ->
                    val observed = remote.loadSavedPattern(slot.slot, beforeChange)
                    recordObservation(observed)
                    store.savePatternSlot(slot.slot, observed)
                    report(CharacterDeepSyncProgress(CharacterDeepSyncPhase.SAVED_PATTERN, ++completed, total, patternSlotCode = slot.slot))
                }
                equipmentSlots.forEach { slot ->
                    val observed = remote.loadEquipmentPreset(slot, beforeChange)
                    recordObservation(observed)
                    store.saveEquipmentPreset(slot, observed)
                    report(CharacterDeepSyncProgress(CharacterDeepSyncPhase.EQUIPMENT_PRESET, ++completed, total, equipmentSlotNumber = slot))
                }
                checkpoint = checkpoint.copy(collectionComplete = true)
                store.saveCheckpoint(checkpoint)
            }
        } catch (error: Exception) {
            collectionFailure = error
            checkpoint = checkpoint.copy(collectionError = error.message ?: "저장 설정 수집에 실패했습니다.")
            try {
                store.saveCheckpoint(checkpoint)
            } catch (saveError: Exception) {
                error.addSuppressed(saveError)
            }
        }
        val beforeRestore = remote.captureCurrent()
        checkpoint.requireExpected(CharacterRestoreState.capture(beforeRestore))
        val restored = if (CharacterRestoreState.capture(beforeRestore) == checkpoint.original) beforeRestore else {
            check(checkpoint.restoreAttempts < checkpoint.restoreAttemptLimit) { "원본 복구 시도 한도를 넘었습니다. 현재 상태를 확인해 주세요." }
            checkpoint = checkpoint.copy(
                status = CharacterRecoveryStatus.RESTORING,
                restoreAttempts = checkpoint.restoreAttempts + 1,
            )
            store.saveCheckpoint(checkpoint)
            remote.restoreCurrent(checkpoint.original, beforeChange, ::recordObservation)
        }
        check(CharacterRestoreState.capture(restored) == checkpoint.original) { "시작 전 현재 캐릭터 설정으로 복원됐는지 확인하지 못했습니다." }
        checkpoint = checkpoint.copy(
            status = CharacterRecoveryStatus.RESTORED,
            observed = CharacterSyncObservation.from(checkpoint.original),
            pendingChange = null,
        )
        store.saveCheckpoint(checkpoint)
        store.saveCurrent(restored)
        report(CharacterDeepSyncProgress(CharacterDeepSyncPhase.RESTORE, ++completed, total))
        collectionFailure?.let { throw it }
        checkpoint.collectionError?.let { error(it) }
        check(checkpoint.collectionComplete) { "저장 설정 수집이 완료되지 않았습니다." }
        report(CharacterDeepSyncProgress(CharacterDeepSyncPhase.COMPLETED, total, total))
    }

}
