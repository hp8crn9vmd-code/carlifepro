package carlife.phone.performance

import carlife.phone.protocol.*
import carlife.phone.video.*
import carlife.phone.transport.*
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.Locale
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

class PerformanceBenchmark {
    @Volatile private var sink = 0L
    private val bean = ManagementFactory.getThreadMXBean()
    private val alloc = bean as? com.sun.management.ThreadMXBean
    private fun cpu() = if (bean.isCurrentThreadCpuTimeSupported) bean.currentThreadCpuTime else -1L
    private fun allocated() = alloc?.takeIf { it.isThreadAllocatedMemorySupported && it.isThreadAllocatedMemoryEnabled }?.getThreadAllocatedBytes(Thread.currentThread().id) ?: -1L
    private fun f(v: Double) = String.format(Locale.US, "%.3f", v)
    private fun percentile(a: LongArray, p: Double) = a.sortedArray()[(ceil(a.size*p).toInt()-1).coerceIn(0,a.size-1)]
    private fun measure(name: String, n: Int, bytes: Int, op: (Int) -> Int) {
        repeat(3) { var x=0L; repeat(n) { x += op(it) }; sink=x }
        val wall=LongArray(7); val cp=LongArray(7); val al=LongArray(7)
        repeat(7) { round ->
            var x=0L
            val a=allocated(); val c=cpu(); val t=System.nanoTime()
            repeat(n) { x += op(it) }
            wall[round]=System.nanoTime()-t
            cp[round]=cpu()-c; al[round]=allocated()-a
            sink=x
        }
        val ns=percentile(wall,0.5).toDouble()/n
        println("PERF name="+name+" ops_per_sec="+f(1e9/ns)+" wall_ns_op="+f(ns)+" p95_batch_ns_op="+f(percentile(wall,0.95).toDouble()/n)+" cpu_ns_op="+f(percentile(cp,0.5).toDouble()/n)+" allocated_B_op="+f(percentile(al,0.5).toDouble()/n)+" payload_MiB_s="+f(bytes*1e9/ns/1048576))
    }
    @Test fun benchmark() {
        println("PERF_ENV processors="+Runtime.getRuntime().availableProcessors()+" java="+System.getProperty("java.version")+" max_heap="+Runtime.getRuntime().maxMemory())
        measure("protobuf_roundtrip",100000,0) { i ->
            val bytes=PbWriter().int32(1,i).int32(2,42).string(3,"CarLife benchmark").bool(4,true).toByteArray()
            val fields=PbReader.parse(bytes)!!
            check(fields.size==4 && fields[0].num==i.toLong())
            fields.size+bytes.size
        }
        for (size in listOf(64,16384,131072)) {
            val video=size>64; val chan=if(video) Channel.VIDEO else Channel.CMD
            val type=(chan shl 16) or 1
            val payload=ByteArray(size){(it*31).toByte()}
            val parser=FrameParser(); val assembler=InnerAssembler()
            measure("wire_roundtrip_"+size,if(video) 1200 else 100000,size) { i ->
                val inner=if(video) Wire.dataInner(type,i,payload) else Wire.cmdInner(type,payload)
                var seen=0
                for(part in Wire.writeSequence(chan,inner)) parser.feed(part,0,part.size) { ch,b ->
                    assembler.feed(ch,b) { cc,bb ->
                        check(cc==chan)
                        seen=if(video) Wire.parseData(bb)!!.data.size else Wire.parseCmd(bb)!!.body.size
                    }
                }
                check(seen==size && parser.pending()==0)
                seen
            }
        }
        val guard=IdrThrottle()
        measure("video_pacing",1000000,0) { i ->
            val a=VideoQueueLimit.overflow(i%40,(i%200)*4096L,800000.0)
            val b=guard.tryRequest(i.toLong())
            (if(a) 1 else 0)+(if(b) 1 else 0)
        }
        loopback()
    }
    private fun loopback() {
        val server=ServerSocket(0,1,java.net.InetAddress.getLoopbackAddress())
        val sender=Socket(java.net.InetAddress.getLoopbackAddress(),server.localPort)
        val receiver=server.accept(); server.close()
        val left=StreamTransport.fromSocket(sender); val right=StreamTransport.fromSocket(receiver)
        val n=2000; val size=16384
        val received=CountDownLatch(n); val warm=CountDownLatch(200)
        val lat=LongArray(n); val starts=LongArray(n)
        val count=java.util.concurrent.atomic.AtomicInteger()
        val failure=java.util.concurrent.atomic.AtomicReference<String?>()
        try {
            left.start({_,_->},{_,_->},{failure.set(it)})
            right.start({ch,b->
                val frame=Wire.parseData(b)!!
                check(ch==Channel.VIDEO && frame.data.size==size)
                val k=count.getAndIncrement()
                if(k<200) warm.countDown() else {
                    val i=frame.timestamp
                    lat[i]=System.nanoTime()-starts[i]
                    received.countDown()
                }
            },{_,_->},{failure.set(it)})
            val payload=ByteArray(size)
            repeat(200){left.send(Channel.VIDEO,Wire.dataInner(0x20001,-1,payload))}
            check(warm.await(15,TimeUnit.SECONDS))
            val t=System.nanoTime()
            repeat(n){i->
                while(left.queuedVideoFrames>=8) Thread.yield()
                starts[i]=System.nanoTime()
                left.send(Channel.VIDEO,Wire.dataInner(0x20001,i,payload))
            }
            check(received.await(30,TimeUnit.SECONDS)) { "loopback timed out: "+failure.get() }
            val sec=(System.nanoTime()-t)/1e9
            check(failure.get()==null)
            println("PERF_LOOPBACK frames="+n+" missing="+received.count+" payload_MiB_s="+f(n*size/1048576.0/sec)+" p50_ms="+f(percentile(lat,0.5)/1e6)+" p95_ms="+f(percentile(lat,0.95)/1e6)+" p99_ms="+f(percentile(lat,0.99)/1e6))
        } finally { left.close(); right.close() }
    }
}
