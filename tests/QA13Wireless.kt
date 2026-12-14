import carlife.phone.protocol.*
import carlife.phone.transport.*
import java.net.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*

private val loop=InetAddress.getByName("127.0.0.1") as Inet4Address
private val foreign=InetAddress.getByName("127.0.0.2") as Inet4Address
private val ports=Tcp6Ports.DEFAULT.mapValues{0}
private fun connect(l:Tcp6Listener,c:Int,source:InetAddress=loop)=Socket().apply{
    bind(InetSocketAddress(source,0));connect(InetSocketAddress(loop,l.boundPort(c)),2000);soTimeout=3000
}
private fun closed(s:Socket){try{check(s.getInputStream().read()==-1)}catch(_:SocketException){}}
private fun until(test:()->Boolean){val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(!test()){check(System.nanoTime()<end);Thread.sleep(5)}}
fun main(){
    var count=0
    for(cut in 1..5){
        val l=Tcp6Listener(loop,ports,dataPort=null,peerOk={it==loop},assemblyTimeoutMs=500).open()
        val task=FutureTask{l.await(5000)}
        val thread=Thread(task).apply{isDaemon=true;start()}
        val old=mutableListOf<Socket>();val fresh=mutableMapOf<Int,Socket>()
        try{
            connect(l,Channel.CMD,foreign).use{closed(it)}
            ports.keys.take(cut).forEach{old.add(connect(l,it))}
            until{l.peerAddress==loop}
            connect(l,Channel.CMD).use{closed(it)}
            old.forEach{closed(it)}
            until{l.peerAddress==null}
            ports.keys.forEach{fresh[it]=connect(l,it)}
            val t=task.get(3,TimeUnit.SECONDS)
            try{
                val received=CountDownLatch(1);val lost=CountDownLatch(1);val calls=AtomicInteger()
                val msg=Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(2,0))
                val got=AtomicReference<ByteArray>()
                t.start({c,b->if(c==Channel.CMD){got.set(b);received.countDown()}},{_,_->},{calls.incrementAndGet();lost.countDown()})
                for(b in msg)fresh.getValue(Channel.CMD).getOutputStream().write(b.toInt())
                check(received.await(2,TimeUnit.SECONDS)&&got.get().contentEquals(msg))
                val outgoing=Wire.cmdInner(MsgType.FOREGROUND,null)
                t.send(Channel.CMD,outgoing)
                val bytes=ByteArray(outgoing.size);DataInputStream(fresh.getValue(Channel.CMD).getInputStream()).readFully(bytes)
                check(bytes.contentEquals(outgoing))
                fresh.getValue(ports.keys.elementAt(cut)).shutdownOutput()
                check(lost.await(3,TimeUnit.SECONDS));fresh.values.forEach{closed(it)}
                check(calls.get()==1)
            }finally{t.close()}
            count++
        }finally{l.abort();old.forEach{it.close()};fresh.values.forEach{it.close()};thread.join(1000)}
    }
    println("QA-13 CarLife: $count/5 TCP6 partial assembly, competing peers, fresh link, framing and all-channel loss cases passed")
    for(k in listOf(0,2,4)){
        val l=Tcp6Listener(loop,ports,dataPort=null,assemblyTimeoutMs=2000).open()
        val sockets=ports.keys.take(k).map{connect(l,it)}
        try{
            var timeout=false
            try{l.await(250)}catch(_:LinkSetupException){timeout=true}
            check(timeout);sockets.forEach{closed(it)}
        }finally{l.abort();sockets.forEach{it.close()}}
    }
    println("QA-13 CarLife: 3/3 incomplete TCP6 deadline cases passed")
    val a=LanIface("fixture-a",loop,30,loop)
    val b=LanIface("fixture-b",loop,30,loop)
    val active=AtomicReference<List<LanIface>>(listOf(a))
    val changes=LinkedBlockingQueue<List<LanIface>>()
    DatagramSocket(InetSocketAddress(loop,0)).use{receiver->
        receiver.soTimeout=3000
        val beacon=HotspotBeacon(ifaces={active.get()},intervalMs=25,beaconPort=receiver.localPort,probePort=0,sweep=false,onIfaces={changes.offer(it)})
        beacon.start()
        try{
            check(changes.poll(3,TimeUnit.SECONDS)==listOf(a))
            val p=DatagramPacket(ByteArray(128),128);receiver.receive(p)
            check(p.data.copyOf(p.length).contentEquals(BeaconCodec.BEACON))
            active.set(emptyList());check(changes.poll(3,TimeUnit.SECONDS)==emptyList<LanIface>())
            active.set(listOf(b));check(changes.poll(3,TimeUnit.SECONDS)==listOf(b))
            until{beacon.probePortBound>0}
            val q="carlifehost".toByteArray()
            receiver.send(DatagramPacket(q,q.size,loop,beacon.probePortBound))
            var ok=false
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
            while(!ok&&System.nanoTime()<deadline){
                val r=DatagramPacket(ByteArray(128),128);receiver.receive(r);ok=r.data.copyOf(r.length).contentEquals(BeaconCodec.READY)
            }
            check(ok&&beacon.probes==1L)
        }finally{beacon.stop();beacon.stop()}
    }
    println("QA-13 CarLife: beacon interface loss/replacement and probe response passed")
    println("QA-13 PASS: simulated native TCP6 and UDP; no physical wireless claim")
}
