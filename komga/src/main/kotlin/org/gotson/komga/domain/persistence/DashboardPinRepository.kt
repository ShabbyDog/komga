package org.gotson.komga.domain.persistence

import org.gotson.komga.domain.model.DashboardDismissalKind
import java.time.LocalDateTime

/**
 * ShabbyFork: stored in shabbyfork.sqlite. A pin manually adds a Longbox dashboard item (a series
 * or a reading list) to an activity row — the inverse of a dismissal — and keeps forcing it in
 * until a book in the item is read again after the pin, from which point the item is a native
 * dashboard member and carries on normally. Evaluated against Komga's READ_PROGRESS, so a read by
 * any client ends the pin just the same. Canonical semantics live in the komga-reader repo's
 * dashboard-rows-spec.md ("Row pinning"). A pin and a dismissal of the same item are mutually
 * exclusive — the controller clears the opposite when it writes one.
 */
interface DashboardPinRepository {
  /** Records [targetId] of [kind] as pinned for the user as of now, replacing any previous pin. */
  fun pin(
    userId: String,
    kind: DashboardDismissalKind,
    targetId: String,
  )

  /** Removes the pin, if any, so the item is no longer force-added. */
  fun unpin(
    userId: String,
    kind: DashboardDismissalKind,
    targetId: String,
  )

  /**
   * Series ids with an active pin (not superseded by a later read), mapped to the instant they were
   * pinned — the On-Deck recency key that floats a freshly pinned series first. A series with a book
   * read strictly after its pin is absent (it is then a native member).
   */
  fun findActiveSeriesPins(userId: String): Map<String, LocalDateTime>

  /** Read list ids with an active pin, mapped to the instant they were pinned. Same resurrection
   *  rule as series pins. */
  fun findActiveReadListPins(userId: String): Map<String, LocalDateTime>
}
