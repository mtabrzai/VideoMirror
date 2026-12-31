package com.videomirror.core

import kotlin.system.exitProcess

/**
 * A phone without a camera, for trying the TV app: pairs, takes over if someone else is on the TV,
 * stays for a few seconds and leaves. Arguments: host, port, code.
 */
fun main(args: Array<String>) {
    val (host, port, code) = args
    lateinit var client: PhoneClient
    client = PhoneClient(
        Peer("fakephone0000001", "Ben's phone"),
        object : KnownTvs {
            override fun token(tvId: String): ByteArray? = null
            override fun remember(tv: Peer, token: ByteArray) {}
        },
        object : PhoneClient.Events {
            override fun onLink(state: LinkState) {
                println("fake phone: $state")
                when (state) {
                    is LinkState.Busy -> client.takeOver()
                    is LinkState.Failed, is LinkState.NeedsCode -> exitProcess(1)
                    else -> {}
                }
            }
            override fun onMessage(m: Msg) {}
        },
    )
    client.connect(TvAddress(host, port.toInt()), code)
    Thread.sleep(12_000)
    client.disconnect()
    Thread.sleep(1_000)
    exitProcess(0)
}
