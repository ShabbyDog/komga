package org.gotson.komga.domain.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.BookPage
import org.gotson.komga.domain.model.KomgaUser
import org.gotson.komga.domain.model.Media
import org.gotson.komga.domain.model.ReadList
import org.gotson.komga.domain.model.Series
import org.gotson.komga.domain.model.WebLink
import org.gotson.komga.domain.model.makeBook
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.model.makeSeries
import org.gotson.komga.domain.persistence.BookMetadataRepository
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.KomgaUserRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.MediaRepository
import org.gotson.komga.domain.persistence.ReadContextRepository
import org.gotson.komga.domain.persistence.ReadListRepository
import org.gotson.komga.domain.persistence.ReadProgressRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.net.URI
import java.time.LocalDateTime
import java.time.OffsetDateTime
import org.gotson.komga.jooq.shabbyfork.Tables as ShabbyforkTables

/**
 * Drives the real [DuplicateReadLifecycle.check] with the cross-repo scenario vectors shared with
 * the Longbox app (`shabbyfork/duplicate-read-vectors.json`, a copy of the canonical file in the
 * komga-reader repo). The app's `DuplicateReadVectorsTest` asserts the same vectors against its pure
 * `DuplicateRead` decision; keeping both green is what stops the stock and fork "a new copy of a read
 * issue starts out read" behaviour from drifting. Canonical semantics: komga-reader/duplicate-read-spec.md.
 *
 * Each vector is one series, one user. Vector reading-list names (`rl1`, `old`, …) are mapped to the
 * ids of lists built per vector. A read date fixes both READ_DATE and LAST_MODIFIED_DATE so the
 * newest-completion source matches the app, which orders by read date.
 *
 * The `version` assertion is the tripwire: a one-sided change bumps the vectors version and fails
 * whichever repo was not updated.
 */
@SpringBootTest
class ShabbyforkDuplicateReadVectorsTest(
  @Autowired private val duplicateReadLifecycle: DuplicateReadLifecycle,
  @Autowired private val libraryRepository: LibraryRepository,
  @Autowired private val libraryLifecycle: LibraryLifecycle,
  @Autowired private val seriesRepository: SeriesRepository,
  @Autowired private val seriesLifecycle: SeriesLifecycle,
  @Autowired private val bookRepository: BookRepository,
  @Autowired private val bookMetadataRepository: BookMetadataRepository,
  @Autowired private val mediaRepository: MediaRepository,
  @Autowired private val readProgressRepository: ReadProgressRepository,
  @Autowired private val readContextRepository: ReadContextRepository,
  @Autowired private val readListRepository: ReadListRepository,
  @Autowired private val readListLifecycle: ReadListLifecycle,
  @Autowired private val bookLifecycle: BookLifecycle,
  @Autowired private val userRepository: KomgaUserRepository,
  @Autowired private val userLifecycle: KomgaUserLifecycle,
  @Autowired private val dsl: DSLContext,
) {
  private val library = makeLibrary(id = "1")
  private val user = KomgaUser("user@example.org", "", id = "1")
  private val mapper = ObjectMapper()

  /** The version this suite was written against; the app's suite pins its own copy of this. */
  private val expectedVersion = "1.0.0"

  @BeforeAll
  fun setup() {
    libraryRepository.insert(library)
    userRepository.insert(user)
  }

  @AfterAll
  fun teardown() {
    userRepository.findAll().forEach { userLifecycle.deleteUser(it) }
    libraryRepository.findAll().forEach { libraryLifecycle.deleteLibrary(it) }
  }

  @AfterEach
  fun clear() {
    readListRepository.deleteAll()
    seriesLifecycle.deleteMany(seriesRepository.findAll())
    dsl.deleteFrom(ShabbyforkTables.DUPLICATE_READ_CHECK).execute()
    dsl.deleteFrom(ShabbyforkTables.READ_CONTEXT).execute()
  }

  private fun vectorsRoot(): JsonNode =
    mapper.readTree(
      requireNotNull(javaClass.getResourceAsStream("/shabbyfork/duplicate-read-vectors.json")) {
        "duplicate-read-vectors.json missing from test resources"
      },
    )

  @Test
  fun `vectors file is the version this suite expects`() {
    assertThat(vectorsRoot().get("version").asText()).isEqualTo(expectedVersion)
  }

  @Test
  fun `DuplicateReadLifecycle matches every scenario vector`() {
    val vectors = vectorsRoot().get("vectors")
    assertThat(vectors.toList()).isNotEmpty
    vectors.forEach { vector ->
      runVector(vector)
      clear()
    }
  }

  private fun runVector(vector: JsonNode) {
    val name = vector.get("name").asText()
    val series = seriesLifecycle.createSeries(makeSeries(name = name, libraryId = library.id))
    val specs = vector.get("books").toList()

    // Books, in vector order.
    val books =
      specs.associate { spec ->
        val id = spec.get("id").asText()
        val issue = spec.get("issueId").takeUnless { it == null || it.isNull }?.asText()
        id to addBook("$name-$id", issue?.let { cvUrl(it) }, series)
      }

    // Reading lists from the union of memberships; map vector list name -> created list id.
    val listNames = specs.flatMap { it.path("memberships").map(JsonNode::asText) }.toSortedSet()
    val listIdByName =
      listNames.associateWith { listName ->
        val members =
          specs
            .filter { listName in it.path("memberships").map(JsonNode::asText) }
            .map { books.getValue(it.get("id").asText()).id }
        val bookIds = sortedMapOf<Int, String>().apply { members.forEachIndexed { i, b -> put(i + 1, b) } }
        readListLifecycle.addReadList(ReadList(name = "$name-$listName", bookIds = bookIds)).id
      }

    // Read state, per copy.
    specs.forEach { spec ->
      val book = books.getValue(spec.get("id").asText())
      when (spec.get("state").asText()) {
        "completed" -> {
          bookLifecycle.markReadProgressCompleted(book.id, user)
          spec
            .get("readDate")
            .takeUnless { it == null || it.isNull }
            ?.asText()
            ?.let { setReadInstant(book, localDateTime(it)) }
          spec
            .get("origin")
            .takeUnless { it == null || it.isNull }
            ?.asText()
            ?.let { readContextRepository.markCurrentProgress(user.id, book.id, listIdByName.getValue(it)) }
        }
        "in_progress" -> bookLifecycle.markReadProgress(book, user, 3)
        else -> Unit // unread
      }
      if (spec.path("checked").asBoolean(false)) seedChecked(book)
    }

    val preChecked = specs.filter { it.path("checked").asBoolean(false) }.map { books.getValue(it.get("id").asText()).id }.toSet()

    duplicateReadLifecycle.check()

    // --- marks: the set of completed copies, and the context carried onto each marked copy ---
    val expectedCompleted =
      specs.filter { it.get("state").asText() == "completed" }.map { books.getValue(it.get("id").asText()).id }.toMutableSet()
    vector.get("expectedMarks").forEach { mark ->
      val book = books.getValue(mark.get("bookId").asText())
      expectedCompleted += book.id
      assertThat(readProgressRepository.findByBookIdAndUserIdOrNull(book.id, user.id)?.completed)
        .withFailMessage("vector '%s': expected %s marked read", name, mark.get("bookId").asText())
        .isTrue
      val expectedListId =
        mark
          .get("readListId")
          .takeUnless { it == null || it.isNull }
          ?.asText()
          ?.let(listIdByName::getValue)
      assertThat(readContextRepository.findCurrentOrNull(user.id, book.id)?.readListId)
        .withFailMessage("vector '%s': wrong read context on %s", name, mark.get("bookId").asText())
        .isEqualTo(expectedListId)
    }
    val actualCompleted =
      books.values
        .filter { readProgressRepository.findByBookIdAndUserIdOrNull(it.id, user.id)?.completed == true }
        .map { it.id }
        .toSet()
    assertThat(actualCompleted)
      .withFailMessage("vector '%s': completed copies %s, expected %s", name, actualCompleted, expectedCompleted)
      .isEqualTo(expectedCompleted)

    // --- checked: every unchecked linked copy recorded, plus the pre-seeded checked copies ---
    val expectedChecked = vector.get("expectedChecked").map { books.getValue(it.asText()).id }.toSet() + preChecked
    val seriesBookIds = books.values.map { it.id }.toSet()
    val actualChecked =
      dsl
        .select(ShabbyforkTables.DUPLICATE_READ_CHECK.BOOK_ID)
        .from(ShabbyforkTables.DUPLICATE_READ_CHECK)
        .fetch(ShabbyforkTables.DUPLICATE_READ_CHECK.BOOK_ID)
        .filter { it in seriesBookIds }
        .toSet()
    assertThat(actualChecked)
      .withFailMessage("vector '%s': checked %s, expected %s", name, actualChecked, expectedChecked)
      .isEqualTo(expectedChecked)
  }

  private fun cvUrl(issue: String) = "https://comicvine.gamespot.com/x/4000-$issue/"

  private fun addBook(
    name: String,
    link: String?,
    toSeries: Series,
  ): Book {
    seriesLifecycle.addBooks(toSeries, listOf(makeBook(name, libraryId = library.id)))
    val book = bookRepository.findAll().first { it.name == name }
    mediaRepository.update(
      mediaRepository.findById(book.id).copy(status = Media.Status.READY, pages = (1..24).map { BookPage("$it", "image/jpeg") }, pageCount = 24),
    )
    if (link != null)
      bookMetadataRepository.update(bookMetadataRepository.findById(book.id).copy(links = listOf(WebLink("Comic Vine", URI(link)))))
    return book
  }

  /** Overwrite READ_DATE and LAST_MODIFIED_DATE with the vector's wall-clock, so the newest-completion
   *  choice is driven by the vector (both columns in the same UTC convention as production). */
  private fun setReadInstant(
    book: Book,
    at: LocalDateTime,
  ) {
    dsl
      .update(org.gotson.komga.jooq.main.Tables.READ_PROGRESS)
      .set(org.gotson.komga.jooq.main.Tables.READ_PROGRESS.READ_DATE, at)
      .set(org.gotson.komga.jooq.main.Tables.READ_PROGRESS.LAST_MODIFIED_DATE, at)
      .where(
        org.gotson.komga.jooq.main.Tables.READ_PROGRESS.BOOK_ID
          .eq(book.id)
          .and(
            org.gotson.komga.jooq.main.Tables.READ_PROGRESS.USER_ID
              .eq(user.id),
          ),
      ).execute()
  }

  private fun seedChecked(book: Book) {
    dsl
      .insertInto(ShabbyforkTables.DUPLICATE_READ_CHECK, ShabbyforkTables.DUPLICATE_READ_CHECK.BOOK_ID, ShabbyforkTables.DUPLICATE_READ_CHECK.CHECKED_DATE)
      .values(book.id, LocalDateTime.now())
      .onConflictDoNothing()
      .execute()
  }

  private fun localDateTime(iso: String): LocalDateTime = OffsetDateTime.parse(iso).toLocalDateTime()
}
