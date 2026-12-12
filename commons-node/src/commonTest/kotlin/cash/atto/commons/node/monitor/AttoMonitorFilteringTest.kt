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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `receivables reconnect after a clean end without changing membership`() =
        runTest {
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
                RecordingClient { addresses, minAmount ->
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
        private val receivables: (Collection<AttoAddress>, AttoAmount) -> Flow<AttoReceivable> = { _, _ -> emptyFlow() },
    ) : AttoNodeClient {
        override suspend fun account(address: AttoAddress): AttoAccount? = accounts.firstOrNull { it.address == address }

        override suspend fun account(addresses: Collection<AttoAddress>): Collection<AttoAccount> = accounts

        override fun accountStream(): Flow<AttoAccount> = accounts.asFlow()

        override fun accountStream(address: AttoAddress): Flow<AttoAccount> = accounts.asFlow()

        override fun accountStream(addresses: Collection<AttoAddress>): Flow<AttoAccount> = accounts.asFlow()

        override fun receivableStream(
            address: AttoAddress,
            minAmount: AttoAmount,
        ): Flow<AttoReceivable> = emptyFlow()

        override fun receivableStream(
            addresses: Collection<AttoAddress>,
            minAmount: AttoAmount,
        ): Flow<AttoReceivable> = receivables(addresses, minAmount)

        override suspend fun accountEntry(hash: AttoHash): AttoAccountEntry = throw UnsupportedOperationException()

        override fun accountEntryStream(): Flow<AttoAccountEntry> = accountEntries.asFlow()

        override fun accountEntryStream(hash: AttoHash): Flow<AttoAccountEntry> = accountEntries.asFlow()

        override fun accountEntryStream(
            address: AttoAddress,
            fromHeight: AttoHeight,
            toHeight: AttoHeight?,
        ): Flow<AttoAccountEntry> = accountEntries.asFlow()

        override fun accountEntryStream(search: HeightSearch): Flow<AttoAccountEntry> = accountEntries.asFlow()

        override suspend fun transaction(hash: AttoHash): AttoTransaction = throw UnsupportedOperationException()

        override fun transactionStream(): Flow<AttoTransaction> = emptyFlow()

        override fun transactionStream(hash: AttoHash): Flow<AttoTransaction> = emptyFlow()

        override fun transactionStream(
            address: AttoAddress,
            fromHeight: AttoHeight,
            toHeight: AttoHeight?,
        ): Flow<AttoTransaction> = emptyFlow()

        override fun transactionStream(search: HeightSearch): Flow<AttoTransaction> = emptyFlow()

        override suspend fun now(currentTime: AttoInstant): TimeDifferenceResponse = TimeDifferenceResponse(currentTime, currentTime, 0)

        override suspend fun publish(
            transaction: AttoTransaction,
            deduplicate: Boolean,
        ) {
        }

        override suspend fun voterWeight(address: AttoAddress): AttoVoterWeight = throw UnsupportedOperationException()
    }
}
