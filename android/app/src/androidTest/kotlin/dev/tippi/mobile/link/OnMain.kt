package dev.tippi.mobile.link

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

/** Runs a test on the main thread, where the app's own code runs. [work] gets a scope that ends with it. */
fun onMain(work: suspend (CoroutineScope) -> Unit) {
    val job: Job = SupervisorJob()
    try {
        runBlocking {
            withTimeout(1.minutes) {
                withContext(Dispatchers.Main) { work(CoroutineScope(job + Dispatchers.Main)) }
            }
        }
    } finally {
        job.cancel()
    }
}

suspend fun until(condition: () -> Boolean) {
    while (!condition()) delay(5.milliseconds)
}

suspend fun assertFails(error: LinkError, work: suspend () -> Unit) {
    try {
        work()
    } catch (failure: LinkException) {
        return assertEquals(error, failure.error)
    }
    fail("It should have failed with $error")
}

/** A fresh random seed always makes a key pair. */
fun someone(): Identity = requireNotNull(Identity.of())
