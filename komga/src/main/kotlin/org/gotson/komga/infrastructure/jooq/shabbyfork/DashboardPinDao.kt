package org.gotson.komga.infrastructure.jooq.shabbyfork

import org.gotson.komga.domain.model.DashboardDismissalKind
import org.gotson.komga.domain.persistence.DashboardPinRepository
import org.gotson.komga.infrastructure.jooq.SplitDslDaoBase
import org.gotson.komga.jooq.main.Tables
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.gotson.komga.jooq.shabbyfork.Tables as ShabbyforkTables

/**
 * ShabbyFork: reaches shabbyfork.sqlite through the main connections, where it is attached, so a
 * pin's staleness can be checked against Komga's READ_PROGRESS in the same query — the mirror of
 * [DashboardDismissalDao].
 */
@Component
class DashboardPinDao(
  dslRW: DSLContext,
  @Qualifier("dslContextRO") dslRO: DSLContext,
) : SplitDslDaoBase(dslRW, dslRO),
  DashboardPinRepository {
  private val dp = ShabbyforkTables.DASHBOARD_PIN
  private val rp = Tables.READ_PROGRESS
  private val b = Tables.BOOK
  private val rlb = Tables.READLIST_BOOK

  @Transactional
  override fun pin(
    userId: String,
    kind: DashboardDismissalKind,
    targetId: String,
  ) {
    unpin(userId, kind, targetId)
    dslRW
      .insertInto(dp, dp.USER_ID, dp.KIND, dp.TARGET_ID, dp.PINNED_AT)
      .values(userId, kind.name, targetId, LocalDateTime.now(ZoneOffset.UTC))
      .execute()
  }

  override fun unpin(
    userId: String,
    kind: DashboardDismissalKind,
    targetId: String,
  ) {
    dslRW
      .deleteFrom(dp)
      .where(dp.USER_ID.eq(userId))
      .and(dp.KIND.eq(kind.name))
      .and(dp.TARGET_ID.eq(targetId))
      .execute()
  }

  override fun findActiveSeriesPins(userId: String): Map<String, LocalDateTime> = findActivePins(userId, DashboardDismissalKind.SERIES, seriesMemberNotReadAfterPin())

  override fun findActiveReadListPins(userId: String): Map<String, LocalDateTime> = findActivePins(userId, DashboardDismissalKind.READLIST, readListMemberNotReadAfterPin())

  // Active = still forcing the item in: no read on any book in the item strictly after the pin
  // (a later read by any client ends it, matching [org.gotson.komga...Pin.isActive]).
  private fun findActivePins(
    userId: String,
    kind: DashboardDismissalKind,
    notReadAfter: Condition,
  ): Map<String, LocalDateTime> =
    dslRO
      .select(dp.TARGET_ID, dp.PINNED_AT)
      .from(dp)
      .where(dp.USER_ID.eq(userId))
      .and(dp.KIND.eq(kind.name))
      .and(notReadAfter)
      .fetch()
      .associate { it.value1() to it.value2() }

  private fun seriesMemberNotReadAfterPin(): Condition =
    DSL.notExists(
      DSL
        .selectOne()
        .from(rp)
        .join(b)
        .on(b.ID.eq(rp.BOOK_ID))
        .where(rp.USER_ID.eq(dp.USER_ID))
        .and(b.SERIES_ID.eq(dp.TARGET_ID))
        .and(rp.READ_DATE.gt(dp.PINNED_AT)),
    )

  private fun readListMemberNotReadAfterPin(): Condition =
    DSL.notExists(
      DSL
        .selectOne()
        .from(rp)
        .join(rlb)
        .on(rlb.BOOK_ID.eq(rp.BOOK_ID))
        .where(rp.USER_ID.eq(dp.USER_ID))
        .and(rlb.READLIST_ID.eq(dp.TARGET_ID))
        .and(rp.READ_DATE.gt(dp.PINNED_AT)),
    )
}
