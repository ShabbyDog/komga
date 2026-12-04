package org.gotson.komga.infrastructure.jooq.shabbyfork

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.gotson.komga.domain.model.KomgaUser
import org.gotson.komga.domain.model.ReadProgress
import org.gotson.komga.domain.model.Series
import org.gotson.komga.domain.model.makeBook
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.model.makeSeries
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.KomgaUserRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.ReadProgressRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.domain.service.KomgaUserLifecycle
import org.gotson.komga.domain.service.LibraryLifecycle
import org.gotson.komga.domain.service.SeriesLifecycle
import org.gotson.komga.interfaces.api.persistence.BookDtoRepository
import org.gotson.komga.interfaces.api.persistence.ShabbyforkDashboardRepository
import org.gotson.komga.jooq.main.Tables
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.Pageable

/**
 * Drives the ShabbyFork On-Deck membership — the **real** union of Komga's native
 * [BookDtoRepository.findAllOnDeck] and the fork's [ShabbyforkDashboardRepository.findPage1RescueOnDeck]
 * — with the cross-repo `onDeckVectors` scenarios shared with the Longbox app
 * (`shabbyfork/dashboard-rows-vectors.json`, a copy of the canonical file in komga-reader). The app's
 * `OnDeckVectorsTest` asserts the same vectors against its own `OnDeck.onDeckBookId`; keeping both
 * green is what stops the "page 1 is unread" On-Deck logic from drifting. Canonical semantics:
 * komga-reader/dashboard-rows-spec.md. The `version` assertion is the cross-repo tripwire.
 */
@SpringBootTest
class ShabbyforkOnDeckVectorsTest(
  @Autowired private val bookDtoRepository: BookDtoRepository,
  @Autowired private val dashboardRepository: ShabbyforkDashboardRepository,
  @Autowired private val libraryRepository: LibraryRepository,
  @Autowired private val libraryLifecycle: LibraryLifecycle,
  @Autowired private val seriesRepository: SeriesRepository,
  @Autowired private val seriesLifecycle: SeriesLifecycle,
  @Autowired private val bookRepository: BookRepository,
  @Autowired private val readProgressRepository: ReadProgressRepository,
  @Autowired private val userRepository: KomgaUserRepository,
  @Autowired private val userLifecycle: KomgaUserLifecycle,
  @Autowired private val dsl: DSLContext,
) {
  private val library = makeLibrary(id = "1")
  private val user = KomgaUser("user@example.org", "", id = "1")

  private val mapper = ObjectMapper()

  /** The version this suite was written against; the app's suite pins its own copy of this. */
  private val expectedVersion = "2.0.0"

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
  fun clearSeries() {
    seriesLifecycle.deleteMany(seriesRepository.findAll())
  }

  private fun vectorsRoot(): JsonNode =
    mapper.readTree(
      requireNotNull(javaClass.getResourceAsStream("/shabbyfork/dashboard-rows-vectors.json")) {
        "dashboard-rows-vectors.json missing from test resources"
      },
    )

  @Test
  fun `vectors file is the version this suite expects`() {
    assertThat(vectorsRoot().get("version").asText()).isEqualTo(expectedVersion)
  }

  @Test
  fun `On-Deck (native + page-1 rescue) matches every onDeck scenario vector`() {
    val vectors = vectorsRoot().get("onDeckVectors")
    assertThat(vectors.toList()).isNotEmpty
    vectors.forEach { vector ->
      val name = vector.get("name").asText()
      val (series, idByVectorId) = buildSeries(name, vector.get("books"))
      val seriesBookIds = idByVectorId.values.toSet()

      val native =
        bookDtoRepository
          .findAllOnDeck(user.id, null, Pageable.unpaged(), user.restrictions)
          .content
          .filter { it.seriesId == series.id }
          .map { it.id }
      val rescue = dashboardRepository.findPage1RescueOnDeck(user.id, null).filter { it in seriesBookIds }
      // Native and rescue are mutually exclusive for a series; at most one On-Deck book either way.
      val actual = (native + rescue).firstOrNull()

      val expectedVectorId = vector.get("expectedOnDeckBookId").takeUnless { it.isNull }?.asText()
      val expected = expectedVectorId?.let { idByVectorId.getValue(it) }
      assertThat(actual)
        .withFailMessage("vector '%s': expected On-Deck book %s but was %s", name, expectedVectorId, actual)
        .isEqualTo(expected)
    }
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
      // number_sort drives the "first unread" ordering the decision picks on.
      dsl
        .update(Tables.BOOK_METADATA)
        .set(Tables.BOOK_METADATA.NUMBER_SORT, spec.get("numberSort").asDouble().toFloat())
        .where(Tables.BOOK_METADATA.BOOK_ID.eq(book.id))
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
}
