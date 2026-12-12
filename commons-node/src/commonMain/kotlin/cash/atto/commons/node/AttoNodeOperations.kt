package cash.atto.commons.node

import cash.atto.commons.AttoAccount
import cash.atto.commons.AttoAccountEntry
import cash.atto.commons.AttoAddress
import cash.atto.commons.AttoAmount
import cash.atto.commons.AttoHash
import cash.atto.commons.AttoHeight
import cash.atto.commons.AttoInstant
import cash.atto.commons.AttoInstantAsStringSerializer
import cash.atto.commons.AttoReceivable
import cash.atto.commons.AttoTransaction
import cash.atto.commons.AttoVoterWeight
import cash.atto.commons.utils.JsExportForJs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.serialization.Serializable
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport
import kotlin.time.Duration.Companion.milliseconds

interface AttoNodeOperations {
    companion object {}

    val supportsSubscriptionUpdates: Boolean get() = false

    @OptIn(ExperimentalCoroutinesApi::class)
    fun accountStream(addresses: Flow<Collection<AttoAddress>>): Flow<AttoAccount> =
        addresses.flatMapLatest { if (it.isEmpty()) emptyFlow() else accountStream(it) }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun receivableStream(
        addresses: Flow<Collection<AttoAddress>>,
        minAmount: AttoAmount = AttoAmount(1U),
    ): Flow<AttoReceivable> = addresses.flatMapLatest { if (it.isEmpty()) emptyFlow() else receivableStream(it, minAmount) }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun accountEntryStream(searches: Flow<HeightSearch>): Flow<AttoAccountEntry> =
        searches.flatMapLatest { if (it.search.isEmpty()) emptyFlow() else accountEntryStream(it) }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun transactionStream(searches: Flow<HeightSearch>): Flow<AttoTransaction> =
        searches.flatMapLatest { if (it.search.isEmpty()) emptyFlow() else transactionStream(it) }

    suspend fun account(address: AttoAddress): AttoAccount?

    suspend fun account(addresses: Collection<AttoAddress>): Collection<AttoAccount>

    fun accountStream(): Flow<AttoAccount>

    fun accountStream(address: AttoAddress): Flow<AttoAccount>

    fun accountStream(addresses: Collection<AttoAddress>): Flow<AttoAccount>

    fun receivableStream(
        address: AttoAddress,
        minAmount: AttoAmount = AttoAmount(1U),
    ): Flow<AttoReceivable>

    fun receivableStream(
        addresses: Collection<AttoAddress>,
        minAmount: AttoAmount = AttoAmount(1U),
    ): Flow<AttoReceivable>

    suspend fun accountEntry(hash: AttoHash): AttoAccountEntry

    fun accountEntryStream(): Flow<AttoAccountEntry>

    fun accountEntryStream(hash: AttoHash): Flow<AttoAccountEntry>

    fun accountEntryStream(
        address: AttoAddress,
        fromHeight: AttoHeight = AttoHeight(1UL),
        toHeight: AttoHeight? = null,
    ): Flow<AttoAccountEntry>

    fun accountEntryStream(search: HeightSearch): Flow<AttoAccountEntry>

    suspend fun transaction(hash: AttoHash): AttoTransaction

    fun transactionStream(): Flow<AttoTransaction>

    fun transactionStream(hash: AttoHash): Flow<AttoTransaction>

    fun transactionStream(
        address: AttoAddress,
        fromHeight: AttoHeight = AttoHeight(1UL),
        toHeight: AttoHeight? = null,
    ): Flow<AttoTransaction>

    fun transactionStream(search: HeightSearch): Flow<AttoTransaction>

    suspend fun now(currentTime: AttoInstant): TimeDifferenceResponse

    suspend fun now(): AttoInstant {
        val difference = now(AttoInstant.now()).differenceMillis
        return AttoInstant.now().plus(difference.milliseconds)
    }

    /** When enabled, reuse confirmation or pending publication for the same transaction hash. */
    suspend fun publish(
        transaction: AttoTransaction,
        deduplicate: Boolean = false,
    )

    suspend fun voterWeight(address: AttoAddress): AttoVoterWeight
}

fun requireMatchingPublish(
    submitted: AttoTransaction,
    accepted: AttoTransaction,
) {
    if (accepted.hash != submitted.hash) {
        throw AttoNodePublishMismatchException(submitted.hash, accepted.hash)
    }
}

class AttoNodePublishMismatchException(
    expected: AttoHash,
    actual: AttoHash,
) : IllegalStateException("Node acknowledged transaction $actual instead of submitted transaction $expected")

@OptIn(ExperimentalJsExport::class)
@Serializable
@JsExportForJs
data class TimeDifferenceResponse(
    @Serializable(AttoInstantAsStringSerializer::class)
    val clientInstant: AttoInstant,
    @Serializable(AttoInstantAsStringSerializer::class)
    val serverInstant: AttoInstant,
    val differenceMillis: Long,
)

@OptIn(ExperimentalJsExport::class)
@Serializable
@JsExportForJs
data class AccountSearch(
    val addresses: Collection<AttoAddress>,
)

@OptIn(ExperimentalJsExport::class)
@Serializable
@JsExportForJs
data class AccountHeightSearch(
    val address: AttoAddress,
    val fromHeight: AttoHeight,
    val toHeight: AttoHeight = AttoHeight.MAX,
)

@OptIn(ExperimentalJsExport::class)
@Serializable
@JsExportForJs
data class HeightSearch
    @JsExport.Ignore
    constructor(
        val search: Collection<AccountHeightSearch>,
    ) {
        companion object {
            fun fromArray(search: Array<AccountHeightSearch>): HeightSearch = HeightSearch(search.toList())
        }
    }
