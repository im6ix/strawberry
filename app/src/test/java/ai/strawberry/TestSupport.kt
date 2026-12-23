package ai.strawberry

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import org.junit.Assert.assertTrue

/** Runs a suspending call on the current thread with the test suite's 10s timeout guard. */
fun <T> runSuspending(block: suspend () -> T): T {
    var outcome: Result<T>? = null
    val done = CountDownLatch(1)
    block.startCoroutine(
        Continuation(EmptyCoroutineContext) { result ->
            outcome = result
            done.countDown()
        },
    )
    assertTrue("coroutine did not finish", done.await(10, TimeUnit.SECONDS))
    return outcome!!.getOrThrow()
}
