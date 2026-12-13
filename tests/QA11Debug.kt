import carlife.phone.sdk.*
import carlife.phone.protocol.*
import carlife.phone.session.SessionConfig
import java.net.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

private val loop=InetAddress.getByName("127.0.0.1")
private fun server()=ServerSocket(0,2,loop).apply{soTimeout=3000}
private fun checkClosed(session:ProjectionSession, reason:Reason, attempts:Int){
    check(session.awaitClosed(6000)){"session did not terminate"}
    check(session.state.reason==reason){"expected $reason, observed "+session.state.reason}
    check(session.state.attempt==attempts)
    check(session.diagnostics().events.none{it.phase==Phase.PLAYING})
}
private fun eof(socket:Socket){
    socket.soTimeout=3000
    val input=socket.getInputStream()
    val buf=ByteArray(4096)
    while(input.read(buf)>=0) Unit
}
fun main(){
    val routes=Routes(SessionConfig(DeviceInfo(),contentEncryption=false),500)
    var invalid=0
    for(p in listOf(-1,0,65536,Int.MAX_VALUE)){
        var rejected=false
        try{routes.debug(Mode.USB_DEBUGGING,p)}catch(_:IllegalArgumentException){rejected=true}
        check(rejected);invalid++
    }
    for(mode in listOf(Mode.USB_ONLY,Mode.WIRELESS)){
        var rejected=false
        try{routes.debug(mode,12345)}catch(_:IllegalArgumentException){rejected=true}
        check(rejected);invalid++
    }
    val missing=server().use{it.localPort}
    for(retries in listOf(0,1,2)){
        ProjectionSession(routes.debug(Mode.USB_DEBUGGING,missing),object:Listener{},retries).start().use{
            checkClosed(it,Reason.LOST,retries+1)
            check(it.diagnostics().events.count{e->e.phase==Phase.RETRYING}==retries)
        }
    }
    println("QA-11: $invalid invalid argument rejections and 3 unavailable-tunnel retry matrices passed")
    var count=0
    for(chunk in listOf(1,3,8,65536)) server().use{listener->
        ProjectionSession(routes.debug(Mode.USB_DEBUGGING,listener.localPort),object:Listener{},0).start().use{s->
            listener.accept().use{peer->
                val a=Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(2,0))
                val b=Wire.cmdInner(MsgType.MD_EXIT,null)
                val bytes=(Wire.writeSequence(Channel.CMD,a)+Wire.writeSequence(Channel.CMD,b)).fold(ByteArray(0)){x,y->x+y}
                for(offset in bytes.indices step chunk)peer.getOutputStream().write(bytes,offset,minOf(chunk,bytes.size-offset))
                peer.getOutputStream().flush()
                checkClosed(s,Reason.DISCONNECTED,1)
                eof(peer)
            }
        };count++
    }
    repeat(3){server().use{listener->
        ProjectionSession(routes.debug(Mode.USB_DEBUGGING,listener.localPort),object:Listener{},1).start().use{s->
            repeat(2){listener.accept().use{peer->eof(peer)}}
            checkClosed(s,Reason.TIMEOUT,2)
        };count++
    }}
    repeat(3){server().use{listener->
        ProjectionSession(routes.debug(Mode.USB_DEBUGGING,listener.localPort),object:Listener{},2).start().use{s->
            listener.accept().use{peer->s.close();checkClosed(s,Reason.CANCELLED,1);eof(peer)}
        };count++
    }}
    println("QA-11 CarLife: $count/10 fragmented greeting/exit, silent peer and cancellation cases passed")
    println("QA-11 PASS: local authorized relay only; no physical ADB claim")
}
