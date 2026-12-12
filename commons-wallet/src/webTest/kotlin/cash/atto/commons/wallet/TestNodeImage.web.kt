package cash.atto.commons.wallet

internal actual fun testNodeImage(): String? = js("process.env.ATTO_TEST_NODE_IMAGE || null")
