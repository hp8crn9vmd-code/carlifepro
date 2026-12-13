package carlife.phone.sdk
import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.transport.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

fun main() {
    val modes=listOf(Mode.USB_ONLY to TransportKind.USB_AOA,Mode.USB_DEBUGGING to TransportKind.TCP_STREAM,Mode.WIRELESS_DEBUGGING to TransportKind.TCP_STREAM,Mode.WIRELESS to TransportKind.WIFI_TCP6)
    var count=0
    for ((mode,kind) in modes) for (withGreeting in listOf(false,true)) {
        val fixtures=CopyOnWriteArrayList<FakeTransport>()
        val events=CopyOnWriteArrayList<Event>()
        val streams=AtomicInteger()
        val endpoint=Routes(SessionConfig(DeviceInfo(),contentEncryption=false),500).endpoint(mode) {
            val t=FakeTransport(kind)
            fixtures.add(t)
            object:Transport by t {
                override fun start(sink:(Int,ByteArray)->Unit,onWritten:(Int,ByteArray)->Unit,onClosed:(String)->Unit) {
                    t.start(sink,onWritten,onClosed)
                    if(withGreeting) t.cmd(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(2,0))
                    t.cmd(MsgType.HU_AUTHEN_RESULT,byteArrayOf(8,0))
                }
            }
        }
        ProjectionSession(endpoint,object:Listener {
            override fun onEvent(event:Event) { events.add(event) }
            override fun onStream(output:Output) { streams.incrementAndGet() }
        },retries=2).start().use { session ->
            check(session.awaitClosed(3000))
            check(session.state.reason==Reason.REJECTED && session.state.attempt==1)
            check(fixtures.size==1 && fixtures.all { it.closed })
            check(events.none { it.phase==Phase.RETRYING || it.phase==Phase.PLAYING } && streams.get()==0)
        }
        count++
    }
    println("QA-08 CarLife SDK: $count synthetic denial, no retry and cleanup cases passed")
    println("QA-08 PARTIAL: no OEM credential-dependent operations executed")
}
