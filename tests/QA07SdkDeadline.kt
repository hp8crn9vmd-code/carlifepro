package carlife.phone.sdk

import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList

fun main() {
    val modes = listOf(Mode.USB_ONLY to TransportKind.USB_AOA,
        Mode.USB_DEBUGGING to TransportKind.TCP_STREAM,
        Mode.WIRELESS_DEBUGGING to TransportKind.TCP_STREAM,
        Mode.WIRELESS to TransportKind.WIFI_TCP6)
    var passed = 0
    for ((mode,kind) in modes) for (scenario in 0..3) {
        // Exercise the actual SDK endpoint, not a replacement timeout implementation.
        // 0: no greeting; 1: malformed greeting; 2: valid greeting, no video;
        // 3: explicit disconnect after valid greeting.
        val fixtures = CopyOnWriteArrayList<FakeTransport>()
        val events = CopyOnWriteArrayList<Event>()
        val streams = AtomicInteger()
        val route = Routes(SessionConfig(DeviceInfo(),contentEncryption=false), 250).endpoint(mode) {
            val fake = FakeTransport(kind)
            fixtures.add(fake)
            object : Transport by fake {
                override fun start(sink: (Int,ByteArray)->Unit, onWritten:(Int,ByteArray)->Unit, onClosed:(String)->Unit) {
                    fake.start(sink,onWritten,onClosed)
                    when(scenario) {
                        1 -> fake.cmd(MsgType.HU_PROTOCOL_VERSION, byteArrayOf(8,2))
                        2,3 -> {
                            fake.cmd(MsgType.HU_PROTOCOL_VERSION, Msgs.protocolVersion(2,0))
                            if(scenario == 3) fake.cmd(MsgType.MD_EXIT)
                        }
                    }
                }
            }
        }
        ProjectionSession(route, object:Listener {
            override fun onEvent(event:Event) { events.add(event) }
            override fun onStream(output:Output) { streams.incrementAndGet() }
        }, retries=1).start().use { session ->
            check(session.awaitClosed(5000)) { "not bounded: $mode scenario=$scenario" }
            check(session.state.reason == if(scenario==3) Reason.DISCONNECTED else Reason.TIMEOUT) { "wrong result: $mode scenario=$scenario " + session.state.reason }
            val attempts = if(scenario==3) 1 else 2
            check(session.state.attempt == attempts && fixtures.size == attempts)
            check(fixtures.all { it.closed })
            check(events.count { it.phase==Phase.RETRYING && it.reason==Reason.TIMEOUT } == attempts-1)
            check(events.count { it.phase==Phase.CONNECTED } == if(scenario>=2) attempts else 0)
            check(streams.get()==0 && events.none { it.phase==Phase.PLAYING })
        }
        println("QA-07 SDK deadline: $mode scenario=$scenario PASS")
        passed++
    }
    for (bad in listOf(99L,120001L)) {
        var rejected=false
        try { Routes(SessionConfig(DeviceInfo()),bad) } catch(_:IllegalArgumentException) { rejected=true }
        check(rejected)
    }
    println("QA-07 SDK: $passed/16 deadline, retry, cleanup and disconnect cases passed; invalid timeout bounds rejected")
    println("QA-07 PASS")
}
