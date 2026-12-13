import carlife.phone.protocol.*
import carlife.phone.transport.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*

private class ShortInput(val bytes:ByteArray,val limit:Int):InputStream() {
    private var pos=0
    override fun read():Int=if(pos==bytes.size) -1 else bytes[pos++].toInt() and 255
    override fun read(b:ByteArray,off:Int,len:Int):Int {
        if(pos==bytes.size) return -1
        val n=minOf(limit,len,bytes.size-pos)
        bytes.copyInto(b,off,pos,pos+n); pos+=n; return n
    }
}
private class HoldInput:InputStream() {
    private val latch=CountDownLatch(1)
    override fun read():Int { latch.await(); return -1 }
    override fun read(b:ByteArray,off:Int,len:Int):Int=read()
    override fun close()=latch.countDown()
}
fun main(){
    val messages=listOf(Channel.CMD to Wire.cmdInner(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(2,0)),
        Channel.VIDEO to Wire.dataInner(MsgType.VIDEO_DATA,7,ByteArray(40000){it.toByte()}),
        Channel.MEDIA to Wire.dataInner(MsgType.MEDIA_DATA,8,ByteArray(256){it.toByte()}))
    val wire=messages.flatMap { (c,m)->Wire.writeSequence(c,m) }.fold(ByteArray(0)){a,b->a+b}
    var reads=0
    for(limit in listOf(1,2,3,7,8,9,16,31,64,255,1024,16384,65536)){
        val got=mutableListOf<Pair<Int,ByteArray>>()
        val end=CountDownLatch(1)
        val released=AtomicInteger()
        val reason=AtomicReference<String>()
        val t=StreamTransport(ShortInput(wire,limit),ByteArrayOutputStream(),TransportKind.USB_AOA,closeAction={released.incrementAndGet()})
        try{
            t.start({c,b->got.add(c to b)}, {_,_->}, {reason.set(it);end.countDown()})
            check(end.await(5,TimeUnit.SECONDS))
            check(got.size==messages.size && got.zip(messages).all{(a,b)->a.first==b.first && a.second.contentEquals(b.second)})
            check(t.rxBytes==wire.size.toLong() && reason.get().startsWith("read EOF"))
            check(released.get()==1)
            reads++
        }finally{t.close()}
        check(released.get()==1)
    }
    println("QA-10 CarLife: $reads/13 short-read/coalesced duplex framing and EOF cases passed")
    var writes=0
    for(whole in listOf(false,true)) for(limit in listOf(1,7,1024)) {
        val data=ByteArrayOutputStream()
        val written=CountDownLatch(messages.size)
        val release=AtomicInteger()
        val out=object:OutputStream(){
            override fun write(b:Int){data.write(b)}
            override fun write(b:ByteArray,off:Int,len:Int){
                // Java OutputStream must write the entire requested length or throw.
                var p=off
                while(p<off+len){val n=minOf(limit,off+len-p);data.write(b,p,n);p+=n}
            }
        }
        val t=StreamTransport(HoldInput(),out,TransportKind.USB_AOA,closeAction={release.incrementAndGet()})
        try{
            t.setWholeWrites(whole)
            t.start({_,_->},{_,_->written.countDown()},{error("unexpected loss")})
            messages.forEach{(c,m)->t.send(c,m)}
            check(written.await(5,TimeUnit.SECONDS))
            val expected=messages.flatMap{(c,m)->if(whole)Wire.writeWhole(c,m) else Wire.writeSequence(c,m)}.fold(ByteArray(0)){a,b->a+b}
            check(data.toByteArray().contentEquals(expected))
            check(t.queuedVideoFrames==0 && t.queuedVideoBytes==0L)
            writes++
        }finally{t.close();t.close()}
        check(release.get()==1)
    }
    println("QA-10 CarLife: $writes/6 split underlying writes and whole/chunked output cases passed")
    for(fail in listOf(false,true)){
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val written=CountDownLatch(1)
        val closed=CountDownLatch(1);val closeCount=AtomicInteger();val now=AtomicLong(1000)
        val out=object:OutputStream(){
            override fun write(b:Int){entered.countDown();release.await();if(fail)throw IOException("synthetic detach")}
            override fun write(b:ByteArray,off:Int,len:Int)=write(0)
        }
        val t=StreamTransport(HoldInput(),out,TransportKind.USB_AOA,closeAction={closeCount.incrementAndGet();release.countDown()},clock={now.get()})
        try{
            t.start({_,_->},{_,_->written.countDown()},{closed.countDown()})
            t.send(messages[1].first,messages[1].second)
            check(entered.await(3,TimeUnit.SECONDS))
            now.set(7000);check(t.videoWriteAgeMs==6000L && t.queuedVideoFrames==1)
            release.countDown()
            check(if(fail)closed.await(3,TimeUnit.SECONDS) else written.await(3,TimeUnit.SECONDS))
        }finally{release.countDown();t.close()}
        check(closeCount.get()==1)
    }
    println("QA-10 CarLife: stall visibility, resumed write and injected write failure passed")
    println("QA-10 ENGINE PASS")
}
