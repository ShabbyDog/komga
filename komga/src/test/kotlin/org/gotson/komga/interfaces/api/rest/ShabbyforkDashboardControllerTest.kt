package org.gotson.komga.interfaces.api.rest

import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.KomgaUser
import org.gotson.komga.domain.model.ReadList
import org.gotson.komga.domain.model.ReadProgress
import org.gotson.komga.domain.model.Series
import org.gotson.komga.domain.model.makeBook
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.model.makeSeries
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.KomgaUserRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.ReadContextRepository
import org.gotson.komga.domain.persistence.ReadListRepository
import org.gotson.komga.domain.persistence.ReadProgressRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.domain.service.KomgaUserLifecycle
import org.gotson.komga.domain.service.LibraryLifecycle
import org.gotson.komga.domain.service.ReadListLifecycle
import org.gotson.komga.domain.service.SeriesLifecycle
import org.gotson.komga.jooq.main.Tables
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.empty
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.gotson.komga.jooq.shabbyfork.Tables as ShabbyforkTables

/**
 * ShabbyFork: the dashboard rows keep reading-list reads apart from series reads, and split
 * Komga's on deck into series you are partway through and series with new books.
 */
@SpringBootTest
@AutoConfigureMockMvc(printOnlyOnFailure = false)
class ShabbyforkDashboardControllerTest(
  @Autowired private val libraryRepository: LibraryRepository,
  @Autowired private val libraryLifecycle: LibraryLifecycle,
  @Autowired private val seriesRepository: SeriesRepository,
  @Autowired private val seriesLifecycle: SeriesLifecycle,
  @Autowired private val bookRepository: BookRepository,
  @Autowired private val readListRepository: ReadListRepository,
  @Autowired private val readListLifecycle: ReadListLifecycle,
  @Autowired private val readProgressRepository: ReadProgressRepository,
  @Autowired private val readContextRepository: ReadContextRepository,
  @Autowired private val userRepository: KomgaUserRepository,
  @Autowired private val userLifecycle: KomgaUserLifecycle,
  @Autowired private val dsl: DSLContext,
  @Autowired private val mockMvc: MockMvc,
) {
  private val library = makeLibrary(id = "1")
  private val user = KomgaUser("user@example.org", "", id = "1")

  // all books were added long ago unless a test says otherwise; reads happened yesterday
  private val addedLongAgo = LocalDateTime.now(ZoneOffset.UTC).minusDays(10)
  private val readYesterday = LocalDateTime.now().minusDays(1)

  @BeforeAll
  fun `setup library`() {
    libraryRepository.insert(library)
    userRepository.insert(user)
  }

  @AfterAll
  fun teardown() {
    userRepository.findAll().forEach { userLifecycle.deleteUser(it) }
    libraryRepository.findAll().forEach { libraryLifecycle.deleteLibrary(it) }
  }

  @AfterEach
  fun `clear repository`() {
    readListRepository.deleteAll()
    seriesLifecycle.deleteMany(seriesRepository.findAll())
    dsl.deleteFrom(ShabbyforkTables.READ_CONTEXT).execute()
    dsl.deleteFrom(ShabbyforkTables.DASHBOARD_DISMISSAL).execute()
    dsl.deleteFrom(ShabbyforkTables.DASHBOARD_PIN).execute()
  }

  private fun pin(
    kind: String,
    targetId: String,
  ) = mockMvc
    .post("/api/v1/fork/dashboard/pin") {
      contentType = MediaType.APPLICATION_JSON
      content = """{"kind":"$kind","targetId":"$targetId"}"""
    }.andExpect { status { isNoContent() } }

  private fun unpin(
    kind: String,
    targetId: String,
  ) = mockMvc
    .post("/api/v1/fork/dashboard/unpin") {
      contentType = MediaType.APPLICATION_JSON
      content = """{"kind":"$kind","targetId":"$targetId"}"""
    }.andExpect { status { isNoContent() } }

  private fun dismiss(
    kind: String,
    targetId: String,
  ) = mockMvc
    .post("/api/v1/fork/dashboard/dismiss") {
      contentType = MediaType.APPLICATION_JSON
      content = """{"kind":"$kind","targetId":"$targetId"}"""
    }.andExpect { status { isNoContent() } }

  private fun restore(
    kind: String,
    targetId: String,
  ) = mockMvc
    .post("/api/v1/fork/dashboard/restore") {
      contentType = MediaType.APPLICATION_JSON
      content = """{"kind":"$kind","targetId":"$targetId"}"""
    }.andExpect { status { isNoContent() } }

  /** A series of three books, numbered 1 to 3, named `<name>1` to `<name>3`. */
  private fun makeSeriesWithBooks(name: String): Pair<Series, List<Book>> {
    val series = seriesLifecycle.createSeries(makeSeries(name = name, libraryId = library.id))
    seriesLifecycle.addBooks(series, (1..3).map { makeBook("$name$it", seriesId = series.id, libraryId = library.id).copy(number = it) })
    val books = bookRepository.findAllBySeriesId(series.id).sortedBy { it.number }
    books.forEach { setAdded(it, addedLongAgo) }
    return series to books
  }

  private fun setAdded(
    book: Book,
    at: LocalDateTime,
  ) {
    dsl
      .update(Tables.BOOK)
      .set(Tables.BOOK.CREATED_DATE, at)
      .where(Tables.BOOK.ID.eq(book.id))
      .execute()
  }

  private fun read(
    book: Book,
    completed: Boolean = true,
    throughList: ReadList? = null,
  ) {
    readProgressRepository.save(ReadProgress(book.id, user.id, if (completed) 10 else 3, completed, readDate = readYesterday))
    throughList?.let { readContextRepository.markCurrentProgress(user.id, book.id, it.id) }
  }

  private fun list(vararg books: Book): ReadList {
    val bookIds = books.withIndex().associate { (i, book) -> i to book.id }.toSortedMap()
    return readListLifecycle.addReadList(ReadList(name = books.joinToString { it.name }, bookIds = bookIds))
  }

  @Nested
  inner class KeepReading {
    @Test
    @WithMockCustomUser(id = "1")
    fun `given a book read in its series and one read through a list when listing keep reading then only the series read is shown`() {
      val (_, a) = makeSeriesWithBooks("a")
      val (_, b) = makeSeriesWithBooks("b")
      read(a[0], completed = false)
      read(b[0], completed = false, throughList = list(b[0]))

      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        status { isOk() }
        jsonPath("$.content[*].name") { value(contains("a1")) }
        jsonPath("$.totalElements") { value(1) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a list read whose progress then changed elsewhere when listing keep reading then it is shown again`() {
      val (_, b) = makeSeriesWithBooks("b")
      read(b[0], completed = false, throughList = list(b[0]))
      readProgressRepository.save(ReadProgress(b[0].id, user.id, 4, false, readDate = readYesterday))

      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content[*].name") { value(contains("b1")) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a book left on page 1 when listing keep reading then it is not shown (page 1 is unread)`() {
      val (_, a) = makeSeriesWithBooks("a")
      read(a[0], completed = false) // a1 genuinely in progress (page 3) -> shown
      readProgressRepository.save(ReadProgress(a[1].id, user.id, 1, false, readDate = readYesterday)) // a2 on page 1 -> hidden

      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        status { isOk() }
        jsonPath("$.content[*].name") { value(contains("a1")) }
        jsonPath("$.totalElements") { value(1) }
      }
    }
  }

  @Nested
  inner class OnDeck {
    @Test
    @WithMockCustomUser(id = "1")
    fun `given a series whose latest completion was a list read when listing on deck then the series is left out`() {
      val (_, a) = makeSeriesWithBooks("a")
      val (_, b) = makeSeriesWithBooks("b")
      read(a[0])
      read(b[0], throughList = list(b[0]))

      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content[*].name") { value(contains("a2")) }
      }
      mockMvc.get("/api/v1/fork/books/new-on-deck").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a caught-up series with a book added since when listing on deck then it is in new on deck only`() {
      val (_, a) = makeSeriesWithBooks("a")
      val (_, c) = makeSeriesWithBooks("c")
      read(a[0])
      read(c[0])
      // c2 and c3 arrived after c1 was read, so the series was caught up when they did
      setAdded(c[1], LocalDateTime.now(ZoneOffset.UTC))
      setAdded(c[2], LocalDateTime.now(ZoneOffset.UTC))

      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content[*].name") { value(contains("a2")) }
      }
      mockMvc.get("/api/v1/fork/books/new-on-deck").andExpect {
        jsonPath("$.content[*].name") { value(contains("c2")) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given an older book left unread behind the new one when listing on deck then the series is not a new drop`() {
      val (_, c) = makeSeriesWithBooks("c")
      read(c[0])
      // only c3 is new; c2 was already there, unread, before c1 was read
      setAdded(c[2], LocalDateTime.now(ZoneOffset.UTC))

      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content[*].name") { value(contains("c2")) }
      }
      mockMvc.get("/api/v1/fork/books/new-on-deck").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a series whose next book was left on page 1 when listing on deck then that book is rescued (page 1 is unread)`() {
      val (_, a) = makeSeriesWithBooks("a")
      read(a[0]) // a1 completed
      readProgressRepository.save(ReadProgress(a[1].id, user.id, 1, false, readDate = readYesterday)) // a2 on page 1

      // Komga drops series a from on-deck (a2 counts as in progress); the page-1 rescue surfaces a2.
      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        status { isOk() }
        jsonPath("$.content[*].name") { value(contains("a2")) }
      }
      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given the next book in progress past page 1 when listing on deck then the series is left out`() {
      val (_, a) = makeSeriesWithBooks("a")
      read(a[0]) // a1 completed
      read(a[1], completed = false) // a2 genuinely in progress (page 3)

      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content[*].name") { value(contains("a2")) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a page-1 series read more recently than a backlog series when listing on deck then it sorts first`() {
      // series b: caught up long ago, b2 sits on deck (unread). series a: #2 opened on page 1 just now.
      // On deck is ordered by each series' most recent read (Komga's own sort key), so the page-1
      // series — read most recently — must come before the older backlog, not get appended after it.
      val (_, b) = makeSeriesWithBooks("b")
      readProgressRepository.save(ReadProgress(b[0].id, user.id, 10, true, readDate = LocalDateTime.now(ZoneOffset.UTC).minusDays(5)))
      val (_, a) = makeSeriesWithBooks("a")
      readProgressRepository.save(ReadProgress(a[0].id, user.id, 10, true, readDate = LocalDateTime.now(ZoneOffset.UTC).minusDays(5)))
      readProgressRepository.save(ReadProgress(a[1].id, user.id, 1, false, readDate = LocalDateTime.now(ZoneOffset.UTC))) // a2 on page 1, just now

      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        status { isOk() }
        jsonPath("$.content[0].name") { value("a2") }
        jsonPath("$.content[1].name") { value("b2") }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given more books on deck than a page when paging then pages are exact`() {
      ('a'..'e').forEach { name -> read(makeSeriesWithBooks("$name").second[0]) }

      mockMvc.get("/api/v1/fork/books/on-deck?page=1&size=2").andExpect {
        jsonPath("$.content.length()") { value(2) }
        jsonPath("$.totalElements") { value(5) }
        jsonPath("$.totalPages") { value(3) }
      }
    }
  }

  @Nested
  inner class ReadListsInProgress {
    @Test
    @WithMockCustomUser(id = "1")
    fun `given lists read through, not read through, and finished when listing in progress then only the unfinished one read through is shown`() {
      val (_, a) = makeSeriesWithBooks("a")
      // a[2] is still unread, so this list is not finished even once a[1] is read through the other one
      val started = list(a[0], a[1], a[2])
      list(a[2])
      val finished = list(a[1])
      read(a[0], throughList = started)
      read(a[1], throughList = finished)

      mockMvc.get("/api/v1/fork/readlists/in-progress").andExpect {
        status { isOk() }
        jsonPath("$.content[*].id") { value(contains(started.id)) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a book shared by two lists read through one when listing in progress then only that list is shown`() {
      val (_, a) = makeSeriesWithBooks("a")
      val readThrough = list(a[0], a[1])
      list(a[0], a[2])
      read(a[0], throughList = readThrough)

      mockMvc.get("/api/v1/fork/readlists/in-progress").andExpect {
        jsonPath("$.content[*].id") { value(contains(readThrough.id)) }
      }
    }
  }

  @Nested
  inner class Dismissal {
    @Test
    @WithMockCustomUser(id = "1")
    fun `given a dismissed series when listing keep reading and on deck then it is hidden from both`() {
      val (sa, a) = makeSeriesWithBooks("a")
      val (sb, b) = makeSeriesWithBooks("b")
      read(a[0], completed = false) // a -> keep reading
      read(b[0]) // b -> on deck (b2)

      dismiss("SERIES", sa.id)
      dismiss("SERIES", sb.id)

      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a dismissed caught-up series then it is hidden from new on deck too`() {
      val (sc, c) = makeSeriesWithBooks("c")
      read(c[0])
      setAdded(c[1], LocalDateTime.now(ZoneOffset.UTC))
      setAdded(c[2], LocalDateTime.now(ZoneOffset.UTC))

      dismiss("SERIES", sc.id)

      mockMvc.get("/api/v1/fork/books/new-on-deck").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a dismissed series read again afterwards then it shows again`() {
      val (sa, a) = makeSeriesWithBooks("a")
      read(a[0], completed = false)
      dismiss("SERIES", sa.id)
      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }

      // opened again well after the dismissal (margin covers any test-machine tz shift in save())
      readProgressRepository.save(ReadProgress(a[0].id, user.id, 5, false, readDate = LocalDateTime.now().plusDays(2)))

      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content[*].name") { value(contains("a1")) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a dismissed series then restoring shows it again`() {
      val (sa, a) = makeSeriesWithBooks("a")
      read(a[0], completed = false)
      dismiss("SERIES", sa.id)
      restore("SERIES", sa.id)

      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content[*].name") { value(contains("a1")) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `listing dismissals returns the active ones by kind, and not restored or resurrected ones`() {
      val (sa, a) = makeSeriesWithBooks("a")
      val (sb, b) = makeSeriesWithBooks("b")
      val (_, c) = makeSeriesWithBooks("c")
      val list = list(c[0], c[1])
      read(a[0], completed = false)
      read(b[0], completed = false)
      dismiss("SERIES", sa.id)
      dismiss("SERIES", sb.id)
      dismiss("READLIST", list.id)
      restore("SERIES", sb.id) // sb no longer hidden

      mockMvc.get("/api/v1/fork/dashboard/dismissals").andExpect {
        status { isOk() }
        jsonPath("$[*].targetId") { value(contains(sa.id, list.id)) }
        jsonPath("$.length()") { value(2) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a dismissed in-progress list then it is hidden, and restoring shows it again`() {
      val (_, a) = makeSeriesWithBooks("a")
      val started = list(a[0], a[1], a[2])
      read(a[0], throughList = started)

      dismiss("READLIST", started.id)
      mockMvc.get("/api/v1/fork/readlists/in-progress").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }

      restore("READLIST", started.id)
      mockMvc.get("/api/v1/fork/readlists/in-progress").andExpect {
        jsonPath("$.content[*].id") { value(contains(started.id)) }
      }
    }
  }

  @Nested
  inner class Pinning {
    @Test
    @WithMockCustomUser(id = "1")
    fun `given a never-opened series when pinned then it is forced into on deck at its first book`() {
      val (sa, a) = makeSeriesWithBooks("a")
      // Nothing read: Komga would never put this series on deck.
      pin("SERIES", sa.id)

      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content[*].name") { value(contains(a[0].name)) }
      }
      // Not keep reading (nothing in progress) and not new-on-deck (pins always go to regular).
      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
      mockMvc.get("/api/v1/fork/books/new-on-deck").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a pinned series read again afterwards then the pin stops forcing it`() {
      val (sa, a) = makeSeriesWithBooks("a")
      pin("SERIES", sa.id)
      // A book read well after the pin makes the series native; with nothing completed it leaves on deck.
      readProgressRepository.save(ReadProgress(a[0].id, user.id, 5, false, readDate = LocalDateTime.now().plusDays(2)))

      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a dismissed series when pinned then the dismissal is cleared and it shows`() {
      val (sa, a) = makeSeriesWithBooks("a")
      dismiss("SERIES", sa.id)
      pin("SERIES", sa.id)

      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content[*].name") { value(contains(a[0].name)) }
      }
      // The dismissal was cleared (mutually exclusive), so it no longer appears in the hidden list.
      mockMvc.get("/api/v1/fork/dashboard/dismissals").andExpect {
        jsonPath("$.length()") { value(0) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a not-started reading list when pinned then it is forced into in progress, and unpin removes it`() {
      val (_, a) = makeSeriesWithBooks("a")
      val notStarted = list(a[0], a[1], a[2])
      pin("READLIST", notStarted.id)

      mockMvc.get("/api/v1/fork/readlists/in-progress").andExpect {
        jsonPath("$.content[*].id") { value(contains(notStarted.id)) }
      }

      unpin("READLIST", notStarted.id)
      mockMvc.get("/api/v1/fork/readlists/in-progress").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
    }
  }

  /**
   * Stock-parity tripwire: fork-only state must never leak into the stock Komga endpoints that other
   * third-party clients (Mihon, Panels, Chunky, …) call. A dismissal or a reading-list read context
   * is Longbox's, served only from the fork's own `/api/v1/fork` endpoints; the stock on-deck, in-progress and book
   * endpoints must behave exactly as upstream Komga does. If a future change wires fork filtering or
   * a fork field into a stock endpoint, one of these fails.
   */
  @Nested
  inner class StockEndpointParity {
    @Test
    @WithMockCustomUser(id = "1")
    fun `given a dismissed series when calling the stock on deck endpoint then the series is still returned`() {
      val (sa, a) = makeSeriesWithBooks("a")
      read(a[0]) // a2 is on deck

      dismiss("SERIES", sa.id)

      // the fork endpoint honours the dismissal...
      mockMvc.get("/api/v1/fork/books/on-deck").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
      // ...but the stock endpoint a third-party client calls is unchanged
      mockMvc.get("/api/v1/books/ondeck").andExpect {
        status { isOk() }
        jsonPath("$.content[*].name") { value(contains("a2")) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a dismissed series when listing in-progress books on the stock endpoint then the book is still returned`() {
      val (sa, a) = makeSeriesWithBooks("a")
      read(a[0], completed = false) // a1 is in progress

      dismiss("SERIES", sa.id)

      // the fork keep-reading row honours the dismissal...
      mockMvc.get("/api/v1/fork/books/keep-reading").andExpect {
        jsonPath("$.content") { value(empty<Any>()) }
      }
      // ...but the stock in-progress listing is unchanged
      mockMvc.get("/api/v1/books?read_status=IN_PROGRESS").andExpect {
        status { isOk() }
        jsonPath("$.content[*].name") { value(contains("a1")) }
      }
    }

    @Test
    @WithMockCustomUser(id = "1")
    fun `given a read made through a reading list when fetching the book on the stock endpoint then its read progress carries no fork context`() {
      val (_, a) = makeSeriesWithBooks("a")
      read(a[0], completed = false, throughList = list(a[0], a[1])) // sets a fork read context

      mockMvc.get("/api/v1/books/${a[0].id}").andExpect {
        status { isOk() }
        jsonPath("$.readProgress.page") { value(3) }
        jsonPath("$.readProgress.completed") { value(false) }
        // the reading-list context lives in the fork's own table; the stock DTO must not expose it
        jsonPath("$.readProgress.readListId") { doesNotExist() }
      }
    }
  }
}
