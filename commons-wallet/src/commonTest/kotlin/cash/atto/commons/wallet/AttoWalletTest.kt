package cash.atto.commons.wallet

import cash.atto.commons.AttoAddress
import cash.atto.commons.AttoAlgorithm
import cash.atto.commons.AttoAmount
import cash.atto.commons.AttoMnemonic
import cash.atto.commons.AttoPublicKey
import cash.atto.commons.AttoSendBlock
import cash.atto.commons.AttoTransaction
import cash.atto.commons.AttoUnit
import cash.atto.commons.node.AttoNodeClient
import cash.atto.commons.node.AttoNodeMock
import cash.atto.commons.node.AttoNodeMockConfiguration
import cash.atto.commons.node.AttoWorkerMock
import cash.atto.commons.node.createGenesis
import cash.atto.commons.node.monitor.createAccountMonitor
import cash.atto.commons.node.monitor.toAccountEntryMonitor
import cash.atto.commons.node.monitor.toTransactionMonitor
import cash.atto.commons.node.remote
import cash.atto.commons.toAttoHeight
import cash.atto.commons.toAttoIndex
import cash.atto.commons.worker.AttoWorker
import cash.atto.commons.worker.cached
import cash.atto.commons.worker.remote
import cash.atto.commons.worker.retry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal expect fun testNodeImage(): String?

class AttoWalletTest {
    @Test
    fun test() =
        runTest(timeout = 300.seconds) {
            val seed = AttoMnemonic.generate().toSeed()
            val genesisAccountIndex = 0U.toAttoIndex()
            val accountIndex1 = 1U.toAttoIndex()
            val accountIndex2 = 2U.toAttoIndex()
            val accountIndex3 = 3U.toAttoIndex()
            val privateKey = seed.toPrivateKey(genesisAccountIndex)

            val node =
                testNodeImage()?.takeIf { it.isNotBlank() }?.let { image ->
                    AttoNodeMock.create(AttoNodeMockConfiguration(AttoTransaction.createGenesis(privateKey), privateKey, image = image))
                } ?: AttoNodeMock.create(privateKey)
            val workServer = AttoWorkerMock.create()

            try {
                node.start()
                workServer.start()

                val worker = AttoWorker.remote(workServer.baseUrl).retry(1.seconds).cached()
                val client = AttoNodeClient.remote(node.baseUrl)
                val accountMonitor = client.createAccountMonitor()

                val initialHeights =
                    mapOf(
                        // skip genesis
                        node.genesisTransaction.address to node.genesisTransaction.block.height + 1U,
                    )

                val accountEntryMonitor =
                    accountMonitor.toAccountEntryMonitor {
                        initialHeights[it] ?: 1U.toAttoHeight()
                    }
                val transactionMonitor =
                    accountMonitor.toTransactionMonitor {
                        initialHeights[it] ?: 1U.toAttoHeight()
                    }

                val wallet = AttoWallet.create(client, worker, seed)
                val receiverJob =
                    wallet.startAutoReceiver(accountMonitor) {
                        AttoAddress(AttoAlgorithm.V1, AttoPublicKey(ByteArray(32)))
                    }
                wallet.openAccount(genesisAccountIndex)
                wallet.openAccount(accountIndex1, accountIndex3)

                assertEquals(AttoAmount.MAX, wallet.getAccount(genesisAccountIndex)!!.balance)
                assertTrue(wallet.isOpen(accountIndex2))

                val sendAmount = AttoAmount.from(AttoUnit.ATTO, "1")
                val sendTransaction1 = wallet.send(genesisAccountIndex, wallet.getAddress(accountIndex2), sendAmount)
                assertEquals(AttoAmount.MAX - sendAmount, wallet.getAccount(genesisAccountIndex)!!.balance)

                val transactionMessage = transactionMonitor.stream().first()
                transactionMessage.acknowledge()
                assertEquals(sendTransaction1, transactionMessage.value)

                val accountEntryMessage = accountEntryMonitor.stream().first()
                accountEntryMessage.acknowledge()
                assertEquals(sendTransaction1.hash, accountEntryMessage.value.hash)

                val balance =
                    withContext(Dispatchers.Default) {
                        withTimeoutOrNull(5.seconds) {
                            while (wallet.getAccount(accountIndex2)?.balance == null) {
                                delay(1.seconds)
                            }
                            wallet.getAccount(accountIndex2)?.balance
                        }
                    }
                assertEquals(sendAmount, balance)

                receiverJob.cancelAndJoin()
                val sendTransaction2 = wallet.send(genesisAccountIndex, wallet.getAddress(accountIndex2), sendAmount)
                assertEquals(AttoAmount.MAX - (sendAmount + sendAmount), wallet.getAccount(genesisAccountIndex)!!.balance)

                val receivable = accountMonitor.receivableStream(minAmount = sendAmount).first()
                assertEquals(receivable, (sendTransaction2.block as AttoSendBlock).toReceivable())
            } finally {
                try {
                    workServer.stop()
                } finally {
                    node.stop()
                }
            }
        }
}
