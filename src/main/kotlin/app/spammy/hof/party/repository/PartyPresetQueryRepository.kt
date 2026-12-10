package app.spammy.hof.party.repository

import app.spammy.hof.character.entity.QCharacterEntity.characterEntity
import app.spammy.hof.character.entity.QCharacterPatternSlotEntity.characterPatternSlotEntity
import app.spammy.hof.party.entity.PartyPresetEntity
import app.spammy.hof.party.entity.PartyPresetMemberEntity
import app.spammy.hof.party.entity.QPartyPresetEntity.partyPresetEntity
import app.spammy.hof.party.entity.QPartyPresetMemberEntity.partyPresetMemberEntity
import com.querydsl.jpa.impl.JPAQueryFactory
import jakarta.persistence.LockModeType
import org.springframework.stereotype.Repository

/**
 * 파티 프리셋 부모와 슬롯의 모든 SELECT·COUNT를 QueryDSL로 수행한다.
 *
 * 서비스의 목록 경로는 부모 한 번, 전체 부모 ID의 슬롯 한 번으로 제한된다. 슬롯 조회에서 nullable
 * 캐릭터와 패턴을 fetch join하여 응답 DTO 조립 중 lazy loading으로 추가 SQL이 발생하지 않게 한다.
 */
@Repository
class PartyPresetQueryRepository(
    private val queryFactory: JPAQueryFactory,
) {
    fun hasCharacterReference(characterId: Long): Boolean = queryFactory.selectOne().from(partyPresetMemberEntity)
        .where(partyPresetMemberEntity.character.id.eq(characterId)).fetchFirst() != null

    fun findReferencingCharacter(accountId: Long, characterId: Long): List<PartyPresetEntity> =
        queryFactory
            .select(partyPresetEntity)
            .distinct()
            .from(partyPresetMemberEntity)
            .join(partyPresetMemberEntity.preset, partyPresetEntity)
            .where(
                partyPresetEntity.account.id.eq(accountId),
                partyPresetMemberEntity.character.id.eq(characterId),
            )
            .orderBy(partyPresetEntity.id.asc())
            .fetch()

    /** 미분류 프리셋을 먼저 두고 폴더 ID, 표시 순서, ID 순으로 안정적으로 반환한다. */
    fun findAllByAccountId(accountId: Long): List<PartyPresetEntity> =
        queryFactory
            .selectFrom(partyPresetEntity)
            .where(partyPresetEntity.account.id.eq(accountId))
            .orderBy(
                partyPresetEntity.folder.id.asc().nullsFirst(),
                partyPresetEntity.displayOrder.asc(),
                partyPresetEntity.id.asc(),
            )
            .fetch()

    /** nullable 폴더 조건에 속한 계정 프리셋을 표시 순서와 ID 순으로 반환한다. */
    fun findAllByAccountIdAndFolderId(
        accountId: Long,
        folderId: Long?,
    ): List<PartyPresetEntity> =
        queryFactory
            .selectFrom(partyPresetEntity)
            .where(
                partyPresetEntity.account.id.eq(accountId),
                if (folderId == null) {
                    partyPresetEntity.folder.isNull
                } else {
                    partyPresetEntity.folder.id.eq(folderId)
                },
            )
            .orderBy(
                partyPresetEntity.displayOrder.asc(),
                partyPresetEntity.id.asc(),
            )
            .fetch()

    /**
     * PK와 계정 FK를 한 조건에서 비교해 다른 계정의 프리셋도 존재하지 않는 것처럼 처리한다.
     */
    fun findOwnedByAccountIdAndId(
        accountId: Long,
        presetId: Long,
    ): PartyPresetEntity? =
        queryFactory
            .selectFrom(partyPresetEntity)
            .where(
                partyPresetEntity.id.eq(presetId),
                partyPresetEntity.account.id.eq(accountId),
            )
            .fetchOne()

    /** 계정에 지정된 기본 프리셋을 조회한다. */
    fun findPrimaryByAccountId(accountId: Long): PartyPresetEntity? =
        queryFactory
            .selectFrom(partyPresetEntity)
            .where(
                partyPresetEntity.account.id.eq(accountId),
                partyPresetEntity.isPrimary.isTrue,
            )
            .fetchOne()

    /** 기본 프리셋을 교체하는 동안 기존 기본 row에 비관적 쓰기 잠금을 건다. */
    fun findPrimaryByAccountIdForUpdate(accountId: Long): PartyPresetEntity? =
        queryFactory
            .selectFrom(partyPresetEntity)
            .where(
                partyPresetEntity.account.id.eq(accountId),
                partyPresetEntity.isPrimary.isTrue,
            )
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .fetchOne()

    /** 계정과 요청 PK 집합이 모두 일치하는 프리셋을 ID 순서로 한 번에 조회한다. */
    fun findOwnedByAccountIdAndIds(
        accountId: Long,
        presetIds: Collection<Long>,
    ): List<PartyPresetEntity> {
        if (presetIds.isEmpty()) return emptyList()

        return queryFactory
            .selectFrom(partyPresetEntity)
            .where(
                partyPresetEntity.account.id.eq(accountId),
                partyPresetEntity.id.`in`(presetIds.toSet()),
            )
            .orderBy(partyPresetEntity.id.asc())
            .fetch()
    }

    /**
     * 여러 프리셋의 슬롯을 한 번에 읽고 프리셋 ID, 슬롯 번호 순으로 정렬한다.
     *
     * 빈 ID 컬렉션은 SQL `IN ()` 방언 차이를 피하고 불필요한 쿼리를 만들지 않도록 즉시 반환한다.
     */
    fun findMembersByPresetIds(presetIds: Collection<Long>): List<PartyPresetMemberEntity> {
        if (presetIds.isEmpty()) return emptyList()

        return queryFactory
            .selectFrom(partyPresetMemberEntity)
            .leftJoin(partyPresetMemberEntity.character, characterEntity).fetchJoin()
            .leftJoin(partyPresetMemberEntity.patternSlot, characterPatternSlotEntity).fetchJoin()
            .where(partyPresetMemberEntity.preset.id.`in`(presetIds))
            .orderBy(
                partyPresetMemberEntity.preset.id.asc(),
                partyPresetMemberEntity.slotIndex.asc(),
            )
            .fetch()
    }

    /**
     * 테스트와 무결성 확인에서 부모 하나에 연결된 슬롯 row 수만 DB에서 계산한다.
     */
    fun countMembers(presetId: Long): Long =
        queryFactory
            .select(partyPresetMemberEntity.count())
            .from(partyPresetMemberEntity)
            .where(partyPresetMemberEntity.preset.id.eq(presetId))
            .fetchOne() ?: 0L
}
