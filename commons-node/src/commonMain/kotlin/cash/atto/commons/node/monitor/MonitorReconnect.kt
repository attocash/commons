package cash.atto.commons.node.monitor

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}
private val monitorRetryDelay = 10.seconds

internal fun <T> reconnectMonitorStream(
    retryFailures: Boolean,
    subscribe: suspend () -> Flow<T>,
): Flow<T> =
    flow {
        val attempt =
            flow { emitAll(subscribe()) }.catch { failure ->
                currentCoroutineContext().ensureActive()
                when {
                    failure !is Exception -> throw failure

                    retryFailures -> logger.warn(failure) { "Monitor upstream failed. Retrying in $monitorRetryDelay..." }

                    // A cancelled upstream request must not silently end a flatMapLatest child.
                    failure is CancellationException -> throw IllegalStateException("Monitor upstream request cancelled", failure)

                    else -> throw failure
                }
            }
        while (true) {
            emitAll(attempt)
            delay(monitorRetryDelay)
        }
    }
