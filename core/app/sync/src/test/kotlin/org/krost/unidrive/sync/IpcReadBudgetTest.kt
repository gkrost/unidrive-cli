package org.krost.unidrive.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The read scope's provider budget ([IpcReadBudget]) over a fake clock: the window rule, what a request costs, and the
 * per-connection isolation. The gate's behaviour over a socket is [IpcReadBudgetGateTest]'s.
 */
class IpcReadBudgetTest {
    private var nowNanos = 1_000_000_000L

    private fun connection() = IpcReadBudget.Connection { nowNanos }

    private fun advanceMs(ms: Long) {
        nowNanos += ms * 1_000_000L
    }

    private fun locate(ids: Int) = """{"verb":"hydration.locate","ids":[${(1..ids).joinToString(",") { "\"r-$it\"" }}]}"""

    // Invariant: while the budget is not past, every verb is answered exactly as before it — the two counted verbs
    // within their budget go on, and no other verb is ever counted (policy off and the budget leave every other verb
    // untouched is the gate-level form of this, IpcReadBudgetGateTest).
    @Test
    fun within_the_budget_every_verb_goes_on_exactly_as_before() {
        val connection = connection()
        assertEquals(null, connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
        assertEquals(null, connection.over("hydration.locate", locate(600)), "a window holds exactly the locate budget")
        repeat(IpcReadBudget.OPEN_READ_PER_MINUTE - 1) {
            assertEquals(null, connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
        }
        val untouched =
            listOf("daemon.status", "hydration.list", "scope.get", "hydration.subscribe", "metrics.query", "history.list", "hydration.unlink")
        for (verb in untouched) {
            repeat(IpcReadBudget.OPEN_READ_PER_MINUTE + 10) {
                assertEquals(null, connection.over(verb, """{"verb":"$verb"}"""), "$verb is never budget-counted")
            }
        }
        assertEquals(null, connection.over(null, """{"no":"verb"}"""))
    }

    // Invariant: the budget counts the ids a locate names, so a window past the 600 refuses the next id, and after the
    // window restarts the same request fits again.
    @Test
    fun a_read_scope_client_past_the_locate_budget_is_refused_with_rate_limited() {
        val connection = connection()
        assertEquals(null, connection.over("hydration.locate", locate(600)))
        advanceMs(1_000)
        val wait = connection.over("hydration.locate", locate(1))
        assertTrue(wait != null && wait in 1L..IpcReadBudget.WINDOW_MS, "past the id budget the next locate waits, got $wait")
        advanceMs(IpcReadBudget.WINDOW_MS + 1_000)
        assertEquals(null, connection.over("hydration.locate", locate(600)), "the restarted window fits the budget again")
    }

    // Invariant: a single request whose ids alone exceed the budget can never fit a window; it is refused with the
    // whole window to wait (the line the corpus pins, auth/read-budget.ndjson).
    @Test
    fun a_locate_past_the_budget_in_one_request_waits_a_whole_window() {
        val connection = connection()
        assertEquals(IpcReadBudget.WINDOW_MS, connection.over("hydration.locate", locate(601)))
        // Spent nothing: the refusal counted no ids, and the same over-size request answers the same line again.
        assertEquals(IpcReadBudget.WINDOW_MS, connection.over("hydration.locate", locate(601)))
        assertEquals(null, connection.over("hydration.locate", locate(600)), "the budget-sized request still fits")
    }

    // Invariant: each open_read costs one of the window's 30; the 31st waits, and the restarted window serves again.
    @Test
    fun a_read_scope_client_past_the_open_read_budget_is_refused() {
        val connection = connection()
        repeat(IpcReadBudget.OPEN_READ_PER_MINUTE) {
            assertEquals(null, connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
        }
        val wait = connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}""")
        assertTrue(wait != null && wait in 1L..IpcReadBudget.WINDOW_MS, "past the download budget the next open_read waits, got $wait")
        advanceMs(IpcReadBudget.WINDOW_MS + 1)
        assertEquals(null, connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
    }

    // Invariant: the refusal says when the budget takes the verb again — the remainder of the spent window, so waiting
    // the named milliseconds is enough.
    @Test
    fun retry_after_ms_is_the_rest_of_the_spent_window() {
        val connection = connection()
        assertEquals(null, connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
        repeat(IpcReadBudget.OPEN_READ_PER_MINUTE - 1) {
            assertEquals(null, connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
        }
        advanceMs(30_000)
        assertEquals(
            30_000L,
            connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""),
            "30 s into a 60 s window the wait is the other 30 s",
        )
        advanceMs(29_999)
        assertEquals(1L, connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
        advanceMs(1)
        assertEquals(null, connection.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
    }

    // Invariant: the budget is per connection — one connection spending its window cannot spend another's, and the
    // per-daemon count (the red mutation) would refuse the second connection's first request here.
    @Test
    fun the_budget_is_per_connection() {
        val first = connection()
        val second = connection()
        repeat(IpcReadBudget.OPEN_READ_PER_MINUTE + 1) {
            first.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}""")
        }
        assertEquals(null, second.over("hydration.open_read", """{"verb":"hydration.open_read","path":"/a"}"""))
        assertEquals(null, first.over("hydration.locate", locate(600)))
        assertEquals(null, second.over("hydration.locate", locate(600)))
        assertTrue(first.over("hydration.locate", locate(1)) != null, "the first connection's own window stays past")
    }

    // Invariant: a locate the request line cannot read as an ids array costs nothing — the handler refuses it
    // (missing_remote_ids), never the budget.
    @Test
    fun a_locate_without_an_ids_array_is_not_counted() {
        val connection = connection()
        repeat(10) {
            assertEquals(null, connection.over("hydration.locate", """{"verb":"hydration.locate"}"""))
            assertEquals(null, connection.over("hydration.locate", """{"verb":"hydration.locate","ids":"r-1"}"""))
            assertEquals(null, connection.over("hydration.locate", """{"verb":"hydration.locate","ids":[]}"""))
            assertEquals(null, connection.over("hydration.locate", "not json"))
        }
        assertEquals(null, connection.over("hydration.locate", locate(600)), "nothing was spent on the refusals")
    }
}
