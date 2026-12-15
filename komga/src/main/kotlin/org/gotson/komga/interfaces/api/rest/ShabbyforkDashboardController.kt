package org.gotson.komga.interfaces.api.rest

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import jakarta.validation.Valid
import org.gotson.komga.application.query.UnpagedSorted
import org.gotson.komga.domain.model.BookSearch
import org.gotson.komga.domain.model.DashboardDismissalKind
import org.gotson.komga.domain.model.ReadStatus
import org.gotson.komga.domain.model.SearchCondition
import org.gotson.komga.domain.model.SearchContext
import org.gotson.komga.domain.model.SearchOperator
import org.gotson.komga.domain.persistence.DashboardDismissalRepository
import org.gotson.komga.domain.persistence.DashboardPinRepository
import org.gotson.komga.domain.persistence.ReadListRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.infrastructure.openapi.PageableWithoutSortAsQueryParam
import org.gotson.komga.infrastructure.security.KomgaPrincipal
import org.gotson.komga.interfaces.api.ContentRestrictionChecker
import org.gotson.komga.interfaces.api.persistence.BookDtoRepository
import org.gotson.komga.interfaces.api.persistence.ShabbyforkDashboardRepository
import org.gotson.komga.interfaces.api.rest.dto.BookDto
import org.gotson.komga.interfaces.api.rest.dto.ReadListDto
import org.gotson.komga.interfaces.api.rest.dto.ShabbyforkDashboardDismissalDto
import org.gotson.komga.interfaces.api.rest.dto.restrictUrl
import org.gotson.komga.interfaces.api.rest.dto.toDto
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime

private const val TAG = "ShabbyFork"

/**
 * ShabbyFork: dashboard rows that treat reading-list reads apart from series reads.
 *
 * Each row starts from Komga's own query for it (in-progress books, books on deck), so what
 * counts as in progress or on deck, and what a user may see, stays exactly Komga's. The fork
 * only filters and splits that result, using reading-list contexts. Rows are small, so they are
 * filtered whole and then paged, which keeps paging exact.
 */
@RestController
@RequestMapping("api/v1/fork", produces = [MediaType.APPLICATION_JSON_VALUE])
class ShabbyforkDashboardController(
  private val bookDtoRepository: BookDtoRepository,
  private val readListRepository: ReadListRepository,
  private val seriesRepository: SeriesRepository,
  private val dashboardRepository: ShabbyforkDashboardRepository,
  private val dismissalRepository: DashboardDismissalRepository,
  private val pinRepository: DashboardPinRepository,
  private val contentRestrictionChecker: ContentRestrictionChecker,
) {
  @Operation(
    summary = "List books to keep reading",
    description = "Books in progress, most recently read first, leaving out those being read through a reading list.",
    tags = [TAG],
  )
  @PageableWithoutSortAsQueryParam
  @GetMapping("books/keep-reading")
  fun getKeepReading(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestParam(name = "library_id", required = false) libraryIds: List<String>? = null,
    @Parameter(hidden = true) page: Pageable,
  ): Page<BookDto> {
    val search =
      BookSearch(
        SearchCondition.AllOfBook(
          buildList {
            if (!libraryIds.isNullOrEmpty()) add(SearchCondition.AnyOfBook(libraryIds.map { SearchCondition.LibraryId(SearchOperator.Is(it)) }))
            add(SearchCondition.ReadStatus(SearchOperator.Is(ReadStatus.IN_PROGRESS)))
          },
        ),
      )
    val inProgress =
      bookDtoRepository
        .findAll(search, SearchContext(principal.user), UnpagedSorted(Sort.by(Sort.Order.desc("readProgress.readDate"))))
        .content
    val readInList = dashboardRepository.findBookIdsReadInReadList(principal.user.id, inProgress.map { it.id })
    val dismissedSeries = dismissalRepository.findActiveSeriesDismissals(principal.user.id)
    // A book left on page 1 counts as unread (dashboard-rows-spec.md), so it belongs in On Deck, not
    // here — Komga reports it as in-progress, so drop it after the fetch.
    return inProgress
      .filterNot { it.id in readInList || it.seriesId in dismissedSeries || it.readProgress?.page == 1 }
      .toPage(page)
      .map { it.restrictUrl(!principal.user.isAdmin) }
  }

  @Operation(
    summary = "List books on deck",
    description =
      "Komga's books on deck, leaving out series whose latest completed book was read through a reading list, " +
        "and series the user had caught up on before new books arrived (see new-on-deck).",
    tags = [TAG],
  )
  @PageableWithoutSortAsQueryParam
  @GetMapping("books/on-deck")
  fun getOnDeck(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestParam(name = "library_id", required = false) libraryIds: List<String>? = null,
    @Parameter(hidden = true) page: Pageable,
  ): Page<BookDto> =
    onDeck(principal, libraryIds)
      .regular
      .toPage(page)
      .map { it.restrictUrl(!principal.user.isAdmin) }

  @Operation(
    summary = "List new books on deck",
    description =
      "Komga's books on deck in series the user had caught up on before new books arrived: every book not yet " +
        "completed was added after the user's latest completion in the series.",
    tags = [TAG],
  )
  @PageableWithoutSortAsQueryParam
  @GetMapping("books/new-on-deck")
  fun getNewOnDeck(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @RequestParam(name = "library_id", required = false) libraryIds: List<String>? = null,
    @Parameter(hidden = true) page: Pageable,
  ): Page<BookDto> =
    onDeck(principal, libraryIds)
      .newBooks
      .toPage(page)
      .map { it.restrictUrl(!principal.user.isAdmin) }

  @Operation(
    summary = "List reading lists in progress",
    description = "Reading lists the user has read at least one book through and not yet completed, most recently read first.",
    tags = [TAG],
  )
  @PageableWithoutSortAsQueryParam
  @GetMapping("readlists/in-progress")
  fun getReadListsInProgress(
    @AuthenticationPrincipal principal: KomgaPrincipal,
    @Parameter(hidden = true) page: Pageable,
  ): Page<ReadListDto> {
    val dismissedLists = dismissalRepository.findActiveReadListDismissals(principal.user.id)
    // Manually pinned lists are forced in at the front, most recently pinned first; the rest follow
    // in their most-recently-read order. Pin and dismissal are mutually exclusive, so a pinned list
    // is never dismissed.
    val pinned = pinRepository.findActiveReadListPins(principal.user.id)
    val pinnedOrdered = pinned.entries.sortedByDescending { it.value }.map { it.key }
    val started = dashboardRepository.findReadListIdsInProgress(principal.user.id)
    return (pinnedOrdered + started)
      .distinct()
      .filterNot { it in dismissedLists }
      .mapNotNull { readListRepository.findByIdOrNull(it, SearchContext(principal.user)) }
      .filter { it.bookIds.isNotEmpty() }
      .toPage(page)
      .map { it.toDto() }
  }

  @Operation(
    summary = "List hidden dashboard items",
    description = "The series and reading lists the user has dismissed and not re-opened since (still hidden). Clients resolve titles from the ids.",
    tags = [TAG],
  )
  @GetMapping("dashboard/dismissals")
  fun getDismissals(
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ): List<ShabbyforkDashboardDismissalDto> {
    val userId = principal.user.id
    val series = dismissalRepository.findActiveSeriesDismissals(userId).map { ShabbyforkDashboardDismissalDto(DashboardDismissalKind.SERIES, it) }
    val lists = dismissalRepository.findActiveReadListDismissals(userId).map { ShabbyforkDashboardDismissalDto(DashboardDismissalKind.READLIST, it) }
    return series + lists
  }

  @Operation(
    summary = "Hide a dashboard item",
    description =
      "Removes a series (from Keep reading / On Deck / new-on-deck) or a reading list (from in-progress reading lists) " +
        "for this user. It stays hidden until a book in it is read again after now, then shows normally.",
    tags = [TAG],
  )
  @PostMapping("dashboard/dismiss")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  fun dismiss(
    @Valid @RequestBody body: ShabbyforkDashboardDismissalDto,
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ) {
    checkTargetVisible(principal, body.kind, body.targetId)
    // A pin and a dismissal are mutually exclusive: hiding clears any pin of the same item.
    pinRepository.unpin(principal.user.id, body.kind, body.targetId)
    dismissalRepository.dismiss(principal.user.id, body.kind, body.targetId)
  }

  @Operation(
    summary = "Restore a dashboard item",
    description = "Clears a dismissal, so the series or reading list shows again. A no-op if it was not dismissed.",
    tags = [TAG],
  )
  @PostMapping("dashboard/restore")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  fun restore(
    @Valid @RequestBody body: ShabbyforkDashboardDismissalDto,
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ) {
    // No existence check: restoring is always safe and lets a client clear a stale dismissal.
    dismissalRepository.restore(principal.user.id, body.kind, body.targetId)
  }

  @Operation(
    summary = "Add a dashboard item",
    description =
      "Adds a series to On Deck (or a reading list to in-progress reading lists) for this user, at the first slot, " +
        "without opening a book. The inverse of dismiss. It stays until a book in it is read again, then behaves " +
        "normally. Clears any dismissal of the same item (they are mutually exclusive).",
    tags = [TAG],
  )
  @PostMapping("dashboard/pin")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  fun pin(
    @Valid @RequestBody body: ShabbyforkDashboardDismissalDto,
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ) {
    checkTargetVisible(principal, body.kind, body.targetId)
    dismissalRepository.restore(principal.user.id, body.kind, body.targetId)
    pinRepository.pin(principal.user.id, body.kind, body.targetId)
  }

  @Operation(
    summary = "Remove a dashboard pin",
    description = "Clears a pin, so the item is no longer force-added. A no-op if it was not pinned.",
    tags = [TAG],
  )
  @PostMapping("dashboard/unpin")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  fun unpin(
    @Valid @RequestBody body: ShabbyforkDashboardDismissalDto,
    @AuthenticationPrincipal principal: KomgaPrincipal,
  ) {
    pinRepository.unpin(principal.user.id, body.kind, body.targetId)
  }

  private fun checkTargetVisible(
    principal: KomgaPrincipal,
    kind: DashboardDismissalKind,
    targetId: String,
  ) {
    when (kind) {
      DashboardDismissalKind.SERIES -> {
        seriesRepository.findByIdOrNull(targetId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        contentRestrictionChecker.checkContentRestrictionSeries(principal.user, targetId)
      }
      DashboardDismissalKind.READLIST ->
        readListRepository.findByIdOrNull(targetId, SearchContext(principal.user))
          ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
    }
  }

  private class OnDeck(
    val regular: List<BookDto>,
    val newBooks: List<BookDto>,
  )

  // Each series appears in at most one of the two rows, and in Komga's order.
  private fun onDeck(
    principal: KomgaPrincipal,
    libraryIds: List<String>?,
  ): OnDeck {
    val user = principal.user
    val authorizedLibraryIds = user.getAuthorizedLibraryIds(libraryIds)
    val native =
      bookDtoRepository
        .findAllOnDeck(user.id, authorizedLibraryIds, Pageable.unpaged(), user.restrictions)
        .content
    // Komga's On Deck excludes a series as soon as one of its books has read progress, so a book
    // left on page 1 (unread, per dashboard-rows-spec.md) hides its whole series. Add those back.
    val rescue =
      dashboardRepository
        .findPage1RescueOnDeck(user.id, authorizedLibraryIds)
        .mapNotNull { bookDtoRepository.findByIdOrNull(it, user.id) }
    // Manually pinned series (dashboard-rows-spec.md "Row pinning") are forced in — even a series
    // with nothing read, which Komga would never put On Deck. Their sort key is the pin instant.
    val pinnedDates = pinRepository.findActiveSeriesPins(user.id)
    val pinnedBooks =
      dashboardRepository
        .findPinnedOnDeckBooks(user.id, authorizedLibraryIds, pinnedDates.keys)
        .values
        .mapNotNull { bookDtoRepository.findByIdOrNull(it, user.id) }
    // native is already in Komga's order (series most-recent-read-date desc); rescue/pinned are
    // appended, so re-order the whole union by that same key, descending. A pinned series' key is its
    // pin instant (any real read is older, or the pin would be gone). Stable, so native ties keep order.
    val deduped = (native + rescue + pinnedBooks).distinctBy { it.seriesId }
    val seriesIds = deduped.map { it.seriesId }.distinct()
    val recency = dashboardRepository.findSeriesMostRecentReadDates(user.id, seriesIds).toMutableMap()
    pinnedDates.forEach { (sid, at) -> recency[sid] = maxOf(recency[sid] ?: LocalDateTime.MIN, at) }
    val candidates = deduped.sortedByDescending { recency[it.seriesId] ?: LocalDateTime.MIN }
    val readInList = dashboardRepository.findSeriesLastCompletedInReadList(user.id, seriesIds)
    val newBooks = dashboardRepository.findSeriesCaughtUpBeforeNewBooks(user.id, seriesIds)
    val dismissedSeries = dismissalRepository.findActiveSeriesDismissals(user.id)
    // A pinned series is exempt from the read-through-list suppression and always goes to regular
    // On Deck (never new-on-deck) — the user explicitly asked to see it there.
    val shown =
      candidates.filterNot {
        (it.seriesId in readInList && it.seriesId !in pinnedDates) || it.seriesId in dismissedSeries
      }
    return OnDeck(
      regular = shown.filterNot { it.seriesId in newBooks && it.seriesId !in pinnedDates },
      newBooks = shown.filter { it.seriesId in newBooks && it.seriesId !in pinnedDates },
    )
  }

  private fun <T : Any> List<T>.toPage(pageable: Pageable): Page<T> {
    if (pageable.isUnpaged) return PageImpl(this)
    val from = pageable.offset.coerceAtMost(size.toLong()).toInt()
    val to = (from + pageable.pageSize).coerceAtMost(size)
    return PageImpl(subList(from, to), pageable, size.toLong())
  }
}
