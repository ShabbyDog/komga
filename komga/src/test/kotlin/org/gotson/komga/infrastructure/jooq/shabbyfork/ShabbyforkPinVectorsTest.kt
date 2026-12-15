package org.gotson.komga.infrastructure.jooq.shabbyfork

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.KomgaUser
import org.gotson.komga.domain.model.ReadList
import org.gotson.komga.domain.model.ReadProgress
import org.gotson.komga.domain.model.Series
import org.gotson.komga.domain.model.makeBook
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.model.makeSeries
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.DashboardPinRepository
import org.gotson.komga.domain.persistence.KomgaUserRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.ReadListRepository
import org.gotson.komga.domain.persistence.ReadProgressRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.domain.service.KomgaUserLifecycle
import org.gotson.komga.domain.service.LibraryLifecycle
import org.gotson.komga.domain.service.ReadListLifecycle
import org.gotson.komga.domain.service.SeriesLifecycle
import org.gotson.komga.interfaces.api.persistence.ShabbyforkDashboardRepository
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.time.LocalDateTime
import java.time.OffsetDateTime
import org.gotson.komga.jooq.main.Tables as MainTables
import org.gotson.komga.jooq.shabbyfork.Tables as ShabbyforkTables

/**
 * Drives the ShabbyFork pinning logic — the **real** [DashboardPinRepository.findActiveSeriesPins] /
 * [DashboardPinRepository.findActiveReadListPins] and the pinned-series branch of
 * [ShabbyforkDashboardRepository.findPinnedOnDeckBooks] — with the cross-repo scenario vectors shared
 * with the Longbox app (`shabbyfork/dashboard-pin-vectors.json`, a copy of the canonical file in
 * komga-reader). The app's `PinVectorsTest` asserts the same vectors against its pure `Pin`; keeping
 * both green is what stops the stock and fork pinning logic from drifting. Canonical semantics:
 * komga-reader/dashboard-rows-spec.md ("Row pinning"). The `version` assertion is the tripwire.
 */
@SpringBootTest
class ShabbyforkPinVectorsTest(
  @Autowired private val pinRepository: DashboardPinRepository,
  @Autowired private val dashboardRepository: ShabbyforkDashboardRepository,
  @Autowired private val libraryRepository: LibraryRepository,
  @Autowired private val libraryLifecycle: LibraryLifecycle,
  @Autowired private val seriesRepository: SeriesRepository,
  @Autowired private val seriesLifecycle: SeriesLifecycle,
  @Autowired private val bookRepository: BookRepository,
  @Autowired private val readListRepository: ReadListRepository,
  @Autowired private val readListLifecycle: ReadListLifecycle,
  @Autowired private val readProgressRepository: ReadProgressRepository,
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
    dsl.deleteFrom(ShabbyforkTables.DASHBOARD_PIN).execute()
  }

  private fun vectorsRoot(): JsonNode =
    mapper.readTree(
      requireNotNull(javaClass.getResourceAsStream("/shabbyfork/dashboard-pin-vectors.json")) {
        "dashboard-pin-vectors.json missing from test resources"
      },
    )

  @Test
  fun `vectors file is the version this suite expects`() {
    assertThat(vectorsRoot().get("version").asText()).isEqualTo(expectedVersion)
  }

  @Test
  fun `active pins match every pinActive vector`() {
    val vectors = vectorsRoot().get("pinActiveVectors")
    assertThat(vectors.toList()).isNotEmpty
    vectors.forEach { vector ->
      val name = vector.get("name").asText()
      val kind = vector.get("kind").asText()
      val books = makeBooksWithReads(name, vector.get("books"))

      val pinnedAt = vector.get("pinnedAt").takeUnless { it.isNull }?.asText()
      val targetId: String
      val active: Set<String>
      when (kind) {
        "SERIES" -> {
          targetId = books.first().seriesId
          pinnedAt?.let { storePin("SERIES", targetId, it) }
          active = pinRepository.findActiveSeriesPins(user.id).keys
        }
        "READLIST" -> {
          targetId = makeList(name, books).id
          pinnedAt?.let { storePin("READLIST", targetId, it) }
          active = pinRepository.findActiveReadListPins(user.id).keys
        }
        else -> error("vector '$name': unknown kind '$kind'")
      }

      val isActive = targetId in active
      assertThat(isActive)
        .withFailMessage("vector '%s': expected active=%s but was %s", name, vector.get("expectedActive").asBoolean(), isActive)
        .isEqualTo(vector.get("expectedActive").asBoolean())
      clear()
    }
  }

  @Test
  fun `pinned-series On-Deck book matches every pinnedSeriesBook vector`() {
    val vectors = vectorsRoot().get("pinnedSeriesBookVectors")
    assertThat(vectors.toList()).isNotEmpty
    vectors.forEach { vector ->
      val name = vector.get("name").asText()
      val (series, idByVectorId) = buildSeries(name, vector.get("books"))

      val actual = dashboardRepository.findPinnedOnDeckBooks(user.id, null, setOf(series.id))[series.id]

      val expectedVectorId = vector.get("expectedOnDeckBookId").takeUnless { it.isNull }?.asText()
      val expected = expectedVectorId?.let { idByVectorId.getValue(it) }
      assertThat(actual)
        .withFailMessage("vector '%s': expected pinned On-Deck book %s but was %s", name, expectedVectorId, actual)
        .isEqualTo(expected)
      clear()
    }
  }

  /** Create a one-off series holding the vector's books, each with its read date (if any). */
  private fun makeBooksWithReads(
    name: String,
    booksNode: JsonNode,
  ): List<Book> {
    val specs = booksNode.toList()
    val series = seriesLifecycle.createSeries(makeSeries(name = name, libraryId = library.id))
    seriesLifecycle.addBooks(
      series,
      specs.mapIndexed { i, _ -> makeBook("$name-$i", seriesId = series.id, libraryId = library.id).copy(number = i + 1) },
    )
    val created = bookRepository.findAllBySeriesId(series.id).sortedBy { it.number }
    specs.zip(created).forEach { (spec, book) ->
      spec.get("readDate").takeUnless { it.isNull }?.asText()?.let { iso ->
        val readAt = localDateTime(iso)
        readProgressRepository.save(ReadProgress(book.id, user.id, 3, false, readDate = readAt))
        setReadDate(book, readAt)
      }
    }
    return created
  }

  /** Build a series whose books carry each vector book's completion, page and number_sort; returns
   *  the series and a map from vector book id to the created book id. */
  private fun buildSeries(
    name: String,
    books: JsonNode,
  ): Pair<Series, Map<String, String>> {
    val specs = books.toList()
    val series = seriesLifecycle.createSeries(makeSeries(name = name, libraryId = library.id))
    seriesLifecycle.addBooks(
      series,
      specs.mapIndexed { i, _ -> makeBook("$name-$i", seriesId = series.id, libraryId = library.id) },
    )
    val createdByName = bookRepository.findAllBySeriesId(series.id).associateBy { it.name }
    val idByVectorId = mutableMapOf<String, String>()
    specs.forEachIndexed { i, spec ->
      val book = requireNotNull(createdByName["$name-$i"])
      idByVectorId[spec.get("id").asText()] = book.id
      dsl
        .update(MainTables.BOOK_METADATA)
        .set(MainTables.BOOK_METADATA.NUMBER_SORT, spec.get("numberSort").asDouble().toFloat())
        .where(MainTables.BOOK_METADATA.BOOK_ID.eq(book.id))
        .execute()
      val completed = spec.path("completed").asBoolean(false)
      val page = spec.path("page").let { if (it.isMissingNode || it.isNull) null else it.asInt() }
      when {
        completed -> readProgressRepository.save(ReadProgress(book.id, user.id, 10, true))
        page != null -> readProgressRepository.save(ReadProgress(book.id, user.id, page, false))
        // else: unread, no read-progress row
      }
    }
    return series to idByVectorId
  }

  private fun makeList(
    name: String,
    books: List<Book>,
  ): ReadList {
    val bookIds = books.withIndex().associate { (i, book) -> i to book.id }.toSortedMap()
    return readListLifecycle.addReadList(ReadList(name = "list-$name", bookIds = bookIds))
  }

  private fun storePin(
    kind: String,
    targetId: String,
    iso: String,
  ) {
    dsl
      .insertInto(
        ShabbyforkTables.DASHBOARD_PIN,
        ShabbyforkTables.DASHBOARD_PIN.USER_ID,
        ShabbyforkTables.DASHBOARD_PIN.KIND,
        ShabbyforkTables.DASHBOARD_PIN.TARGET_ID,
        ShabbyforkTables.DASHBOARD_PIN.PINNED_AT,
      ).values(user.id, kind, targetId, localDateTime(iso))
      .execute()
  }

  /** Overwrite READ_DATE with the raw UTC wall-clock from the vector (see ShabbyforkDismissalVectorsTest). */
  private fun setReadDate(
    book: Book,
    at: LocalDateTime,
  ) {
    dsl
      .update(MainTables.READ_PROGRESS)
      .set(MainTables.READ_PROGRESS.READ_DATE, at)
      .where(
        MainTables.READ_PROGRESS.BOOK_ID
          .eq(book.id)
          .and(MainTables.READ_PROGRESS.USER_ID.eq(user.id)),
      ).execute()
  }

  private fun localDateTime(iso: String): LocalDateTime = OffsetDateTime.parse(iso).toLocalDateTime()
}
