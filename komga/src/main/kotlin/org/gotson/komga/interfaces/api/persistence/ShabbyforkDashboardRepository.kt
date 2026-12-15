package org.gotson.komga.interfaces.api.persistence

/**
 * ShabbyFork: the facts the dashboard rows are split and filtered on, all for one user and all
 * using only reading-list contexts that are still current (see ReadContextRepository).
 */
interface ShabbyforkDashboardRepository {
  /** Of [bookIds], those whose current progress was made through a reading list. */
  fun findBookIdsReadInReadList(
    userId: String,
    bookIds: Collection<String>,
  ): Set<String>

  /** Of [seriesIds], those whose most recently completed book was read through a reading list. */
  fun findSeriesLastCompletedInReadList(
    userId: String,
    seriesIds: Collection<String>,
  ): Set<String>

  /**
   * Of [seriesIds], those the user had caught up on before new books arrived: every book not yet
   * completed was added after the user's most recent completion in the series.
   */
  fun findSeriesCaughtUpBeforeNewBooks(
    userId: String,
    seriesIds: Collection<String>,
  ): Set<String>

  /**
   * Reading lists the user has read at least one book through and has not completed, most
   * recently read first.
   */
  fun findReadListIdsInProgress(userId: String): List<String>

  /**
   * On-Deck books for the series Komga's native On Deck query drops **only** because a book sits on
   * **page 1** (which Komga counts as in progress). Treating page 1 as unread (see
   * dashboard-rows-spec.md), for each series that has at least one page-1 book, no book in progress
   * past page 1, and at least one completed book, this returns the first not-completed book's id by
   * (number sort, id) — one per such series. The caller merges these with Komga's `findAllOnDeck`.
   */
  fun findPage1RescueOnDeck(
    userId: String,
    libraryIds: Collection<String>?,
  ): List<String>

  /**
   * Of [seriesIds], each one's most recent read instant for this user (the max read date over its
   * books' read progress) — Komga's own On-Deck sort key. The caller orders the On-Deck union
   * (native + page-1 rescue) by this, descending, so the series read most recently (a book opened
   * on page 1 included) sorts first. Series with no read progress are absent from the map.
   */
  fun findSeriesMostRecentReadDates(
    userId: String,
    seriesIds: Collection<String>,
  ): Map<String, java.time.LocalDateTime>

  /**
   * For each of [pinnedSeriesIds] (series a user manually added to On Deck — see
   * dashboard-rows-spec.md "Row pinning"), the On-Deck book to show, mapped series id → book id.
   * This is Komga's "first not-completed book of a caught-up series" (by number sort, id) with the
   * "must have a completed book" gate **removed**, so a never-opened pinned series still yields its
   * first unread book. A series with any book in progress **past page 1** (it is Keep reading, not
   * On Deck) or with no not-completed book (fully read) is absent. The caller force-adds these to
   * the On-Deck candidate set.
   */
  fun findPinnedOnDeckBooks(
    userId: String,
    libraryIds: Collection<String>?,
    pinnedSeriesIds: Collection<String>,
  ): Map<String, String>
}
