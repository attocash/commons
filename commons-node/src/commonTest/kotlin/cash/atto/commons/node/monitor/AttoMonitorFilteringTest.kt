package cash.atto.commons.node.monitor

import cash.atto.commons.AttoAccount
import cash.atto.commons.AttoAccountEntry
import cash.atto.commons.AttoAddress
import cash.atto.commons.AttoAlgorithm
import cash.atto.commons.AttoAmount
import cash.atto.commons.AttoBlockType
import cash.atto.commons.AttoHash
import cash.atto.commons.AttoHeight
import cash.atto.commons.AttoInstant
import cash.atto.commons.AttoNetwork
import cash.atto.commons.AttoPublicKey
import cash.atto.commons.AttoReceivable
import cash.atto.commons.AttoTransaction
import cash.atto.commons.AttoVoterWeight
import cash.atto.commons.node.AttoNodeClient
import cash.atto.commons.node.HeightSearch
import cash.atto.commons.node.TimeDifferenceResponse
import cash.atto.commons.toAttoHeight
import cash.atto.commons.toAttoVersion
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

class AttoMonitorFilteringTest {
    private val trackedPublicKey = AttoPublicKey(Random.nextBytes(32))
    private val foreignPublicKey = AttoPublicKey(Random.nextBytes(32))
    private val trackedAddress = AttoAddress(AttoAlgorithm.V1, trackedPublicKey)
    private val foreignAddress = AttoAddress(AttoAlgorithm.V1, foreignPublicKey)

    @Test
    fun `account monitor should filter foreign accounts`() =
        runTest {
            val tracked = account(trackedPublicKey, 1U)
            val foreign = account(foreignPublicKey, 1U)
            val monitor = RecordingClient(accounts = listOf(foreign, tracked)).createAccountMonitor()
            monitor.monitor(trackedAddress)

            assertEquals(listOf(tracked), monitor.accountStream().take(1).toList())
        }

    @Test
    fun `height monitor should filter foreign values`() =
        runTest {
            val tracked = accountEntry(trackedPublicKey, 1U)
            val foreign = accountEntry(foreignPublicKey, 1U)
            val monitor = RecordingClient(accountEntries = listOf(foreign, tracked)).createAccountMonitor()
            monitor.monitor(trackedAddress)

            val values =
                monitor
                    .toAccountEntryMonitor()
                    .stream()
                    .take(1)
                    .toList()
                    .map { it.value }

            assertEquals(listOf(tracked), values)
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `accounts reconnect after a clean end and cancellation stops the next reconnect`() =
        runTest {
            for (dynamic in listOf(false, true)) {
                // Given
                val tracked = account(trackedPublicKey, 1U)
                val subscriptions = mutableListOf<Set<AttoAddress>>()
                val client =
                    RecordingClient(
                        supportsSubscriptionUpdates = dynamic,
                        accountsFor = { addresses ->
                            subscriptions += addresses.toSet()
                            if (subscriptions.size == 1) emptyFlow() else flowOf(tracked)
                        },
                    )
                val monitor = client.createAccountMonitor()
                monitor.monitor(trackedAddress)
                val received = mutableListOf<AttoAccount>()

                // When
                val collector = backgroundScope.launch { monitor.accountStream().toList(received) }
                advanceTimeBy(10.seconds)
                assertEquals(1, subscriptions.size)
                runCurrent()
                collector.cancelAndJoin()
                advanceTimeBy(11.seconds)

                // Then
                assertEquals(List(2) { setOf(trackedAddress) }, subscriptions)
                assertEquals(listOf(tracked), received)
            }
        }

    @Test
    fun `cancelling only the upstream request retries the current account subscription`() =
        runTest {
            for (dynamic in listOf(false, true)) {
                // Given
                val tracked = account(trackedPublicKey, 1U)
                var attempts = 0
                val client =
                    RecordingClient(
                        supportsSubscriptionUpdates = dynamic,
                        accountsFor = {
                            flow {
                                if (++attempts == 1) throw CancellationException("header request cancelled")
                                emit(tracked)
                            }
                        },
                    )
                val monitor = client.createAccountMonitor()
                monitor.monitor(trackedAddress)

                // When
                val account = monitor.accountStream().first()

                // Then
                assertEquals(tracked, account)
                assertEquals(2, attempts)
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `receivables reconnect after a clean end without changing membership or minimum amount`() =
        runTest {
            for (dynamic in listOf(false, true)) {
                // Given
                val minimum = AttoAmount(7U)
                val pending =
                    AttoReceivable(
                        network = AttoNetwork.LOCAL,
                        hash = AttoHash(Random.nextBytes(32)),
                        version = 0U.toAttoVersion(),
                        address = foreignAddress,
                        timestamp = AttoInstant.now(),
                        receiverAddress = trackedAddress,
                        amount = minimum,
                    )
                val subscriptions = mutableListOf<Pair<AttoAddress, AttoAmount>>()
                val client =
                    RecordingClient(supportsSubscriptionUpdates = dynamic) { addresses, minAmount ->
                        subscriptions.add(addresses.single() to minAmount)
                        if (subscriptions.size == 1) emptyFlow() else flowOf(pending.copy(receiverAddress = foreignAddress), pending)
                    }
                val monitor = client.createAccountMonitor()
                monitor.monitor(trackedAddress)
                val received = mutableListOf<AttoReceivable>()

                // When
                backgroundScope.launch { monitor.receivableStream(minimum).take(1).toList(received) }
                advanceTimeBy(10.seconds)
                assertEquals(1, subscriptions.size)
                runCurrent()

                // Then
                assertEquals(List(2) { trackedAddress to minimum }, subscriptions)
                assertEquals(listOf(pending), received)
            }
        }

    @Test
    fun `independent receivable request cancellation reaches the collector as a failure`() =
        runTest {
            for (dynamic in listOf(false, true)) {
                val monitor =
                    RecordingClient(supportsSubscriptionUpdates = dynamic) { _, _ ->
                        flow { throw CancellationException("Node request cancelled") }
                    }.createAccountMonitor()
                monitor.monitor(trackedAddress)

                val error = assertFailsWith<IllegalStateException> { monitor.receivableStream().collect() }

                assertEquals("Monitor upstream request cancelled", error.message)
            }
        }

    @Test
    fun `receivable stream failures reach the collector`() =
        runTest {
            for (dynamic in listOf(false, true)) {
                // Given
                val failure = IllegalStateException("receivables unavailable")
                val monitor =
                    RecordingClient(supportsSubscriptionUpdates = dynamic) { _, _ ->
                        flow { throw failure }
                    }.createAccountMonitor()
                monitor.monitor(trackedAddress)

                // When
                val seen = assertFailsWith<IllegalStateException> { monitor.receivableStream().collect() }

                // Then
                assertEquals(failure.message, seen.message)
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `height monitor resumes from the acknowledged height after a clean end`() =
        runTest {
            for (dynamic in listOf(false, true)) {
                // Given
                val acknowledged = accountEntry(trackedPublicKey, 5U)
                val unacknowledged = accountEntry(trackedPublicKey, 6U)
                val searches = mutableListOf<HeightSearch>()
                val client =
                    RecordingClient(
                        supportsSubscriptionUpdates = dynamic,
                        entriesFor = { search ->
                            searches += search
                            flowOf(acknowledged, unacknowledged)
                        },
                    )
                val accountMonitor = client.createAccountMonitor()
                accountMonitor.monitor(trackedAddress)
                val initialHeight = 2U.toAttoHeight()
                val entries = accountMonitor.toAccountEntryMonitor { initialHeight }
                val received = mutableListOf<AttoAccountEntry>()

                // When
                backgroundScope.launch {
                    entries.stream().take(4).collect {
                        received += it.value
                        if (received.size == 1) it.acknowledge()
                    }
                }
                advanceTimeBy(10.seconds)
                assertEquals(1, searches.size)
                runCurrent()

                // Then
                assertEquals(List(2) { trackedAddress }, searches.map { it.search.single().address })
                assertEquals(listOf(initialHeight, acknowledged.height), searches.map { it.search.single().fromHeight })
                assertEquals(listOf(acknowledged, unacknowledged, acknowledged, unacknowledged), received)
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `transaction monitor renews an unbounded search after a clean end`() =
        runTest {
            for (dynamic in listOf(false, true)) {
                // Given
                val searches = mutableListOf<HeightSearch>()
                val client =
                    RecordingClient(
                        supportsSubscriptionUpdates = dynamic,
                        transactionsFor = { search ->
                            searches += search
                            emptyFlow()
                        },
                    )
                val monitor = client.createAccountMonitor()
                monitor.monitor(trackedAddress)

                // When
                val collector = backgroundScope.launch { monitor.toTransactionMonitor().stream().collect() }
                advanceTimeBy(10.seconds)
                assertEquals(1, searches.size)
                runCurrent()
                collector.cancelAndJoin()

                // Then
                assertEquals(2, searches.size)
                assertEquals(searches.first(), searches.last())
                assertEquals(
                    AttoHeight.MAX,
                    searches
                        .last()
                        .search
                        .single()
                        .toHeight,
                )
            }
        }

    @Test
    fun `a height monitor does not retry failures from its collector`() =
        runTest {
            // Given
            val failure = IllegalStateException("could not process entry")
            var subscriptions = 0
            val client =
                RecordingClient(
                    supportsSubscriptionUpdates = true,
                    entriesFor = {
                        subscriptions++
                        flowOf(accountEntry(trackedPublicKey, 1U))
                    },
                )
            val monitor = client.createAccountMonitor()
            monitor.monitor(trackedAddress)

            // When
            val seen =
                assertFailsWith<IllegalStateException> {
                    monitor.toAccountEntryMonitor().stream().collect { throw failure }
                }

            // Then
            assertSame(failure, seen)
            assertEquals(1, subscriptions)
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `removing the last address and cancelling collection stop pending reconnects`() =
        runTest {
            // Given
            val subscriptions = mutableListOf<AttoAddress>()
            val client =
                RecordingClient { addresses, _ ->
                    subscriptions.add(addresses.single())
                    emptyFlow()
                }
            val monitor = client.createAccountMonitor()
            monitor.monitor(trackedAddress)
            val collector = backgroundScope.launch { monitor.receivableStream().collect() }
            runCurrent()

            // When
            monitor.stopMonitoring(trackedAddress)
            advanceTimeBy(11.seconds)
            monitor.monitor(foreignAddress)
            runCurrent()
            collector.cancelAndJoin()
            advanceTimeBy(11.seconds)

            // Then
            assertEquals(listOf(trackedAddress, foreignAddress), subscriptions)
        }

    private fun account(
        publicKey: AttoPublicKey,
        height: UInt,
    ): AttoAccount =
        AttoAccount(
            network = AttoNetwork.LOCAL,
            version = 0U.toAttoVersion(),
            address = AttoAddress(AttoAlgorithm.V1, publicKey),
            height = height.toAttoHeight(),
            balance = AttoAmount.MAX,
            lastTransactionHash = AttoHash(Random.nextBytes(32)),
            lastTransactionTimestamp = AttoInstant.now(),
            representativeAddress = AttoAddress(AttoAlgorithm.V1, trackedPublicKey),
        )

    private fun accountEntry(
        publicKey: AttoPublicKey,
        height: UInt,
    ): AttoAccountEntry =
        AttoAccountEntry(
            hash = AttoHash(Random.nextBytes(32)),
            address = AttoAddress(AttoAlgorithm.V1, publicKey),
            height = height.toAttoHeight(),
            blockType = AttoBlockType.OPEN,
            subjectAddress = AttoAddress(AttoAlgorithm.V1, publicKey),
            previousBalance = AttoAmount.MIN,
            balance = AttoAmount.MAX,
            timestamp = AttoInstant.now(),
        )

    private class RecordingClient(
        private val accounts: Collection<AttoAccount> = emptyList(),
        private val accountEntries: Collection<AttoAccountEntry> = emptyList(),
        override val supportsSubscriptionUpdates: Boolean = false,
        private val accountsFor: (Collection<AttoAddress>) -> Flow<AttoAccount> = { accounts.asFlow() },
        private val entriesFor: (HeightSearch) -> Flow<AttoAccountEntry> = { accountEntries.asFlow() },
        private val transactionsFor: (HeightSearch) -> Flow<AttoTransaction> = { emptyFlow() },
        private val receivables: (Collection<AttoAddress>, AttoAmount) -> Flow<AttoReceivable> = { _, _ -> emptyFlow() },
    ) : AttoNodeClient {
        override suspend fun account(address: AttoAddress): AttoAccount? = accounts.firstOrNull { it.address == address }

        override suspend fun account(addresses: Collection<AttoAddress>): Collection<AttoAccount> = accounts

        override fun accountStream(): Flow<AttoAccount> = accounts.asFlow()

        override fun accountStream(address: AttoAddress): Flow<AttoAccount> = accounts.asFlow()

        override fun accountStream(addresses: Collection<AttoAddress>): Flow<AttoAccount> = accountsFor(addresses)

        override fun accountStream(addresses: Flow<Collection<AttoAddress>>): Flow<AttoAccount> =
            flow { emitAll(accountStream(addresses.first())) }

        override fun receivableStream(
            address: AttoAddress,
            minAmount: AttoAmount,
        ): Flow<AttoReceivable> = emptyFlow()

        override fun receivableStream(
            addresses: Collection<AttoAddress>,
            minAmount: AttoAmount,
        ): Flow<AttoReceivable> = receivables(addresses, minAmount)

        override fun receivableStream(
            addresses: Flow<Collection<AttoAddress>>,
            minAmount: AttoAmount,
        ): Flow<AttoReceivable> = flow { emitAll(receivableStream(addresses.first(), minAmount)) }

        override suspend fun accountEntry(hash: AttoHash): AttoAccountEntry = throw UnsupportedOperationException()

        override fun accountEntryStream(): Flow<AttoAccountEntry> = accountEntries.asFlow()

        override fun accountEntryStream(hash: AttoHash): Flow<AttoAccountEntry> = accountEntries.asFlow()

        override fun accountEntryStream(
            address: AttoAddress,
            fromHeight: AttoHeight,
            toHeight: AttoHeight?,
        ): Flow<AttoAccountEntry> = accountEntries.asFlow()

        override fun accountEntryStream(search: HeightSearch): Flow<AttoAccountEntry> = entriesFor(search)

        override fun accountEntryStream(searches: Flow<HeightSearch>): Flow<AttoAccountEntry> =
            flow { emitAll(accountEntryStream(searches.first())) }

        override suspend fun transaction(hash: AttoHash): AttoTransaction = throw UnsupportedOperationException()

        override fun transactionStream(): Flow<AttoTransaction> = emptyFlow()

        override fun transactionStream(hash: AttoHash): Flow<AttoTransaction> = emptyFlow()

        override fun transactionStream(
            address: AttoAddress,
            fromHeight: AttoHeight,
            toHeight: AttoHeight?,
        ): Flow<AttoTransaction> = emptyFlow()

        override fun transactionStream(search: HeightSearch): Flow<AttoTransaction> = transactionsFor(search)

        override fun transactionStream(searches: Flow<HeightSearch>): Flow<AttoTransaction> =
            flow { emitAll(transactionStream(searches.first())) }

        override suspend fun now(currentTime: AttoInstant): TimeDifferenceResponse = TimeDifferenceResponse(currentTime, currentTime, 0)

        override suspend fun publish(
            transaction: AttoTransaction,
            deduplicate: Boolean,
        ) {
        }

        override suspend fun voterWeight(address: AttoAddress): AttoVoterWeight = throw UnsupportedOperationException()
    }
}
