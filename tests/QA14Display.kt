import carlife.phone.protocol.*
import carlife.phone.session.*
import carlife.phone.video.*
import carlife.phone.transport.TransportKind

private val sizes=listOf(1280 to 720,720 to 1280,1024 to 1024,1920 to 720,1080 to 1920,1920 to 1080)
private val rates=listOf(15,20,24,25,30,60)
private val old=listOf(1280 to 720,768 to 432,1024 to 576,1280 to 720,1024 to 576,1280 to 720)
private val modern=listOf(1280 to 720,768 to 432,1024 to 576,1920 to 720,1024 to 576,1920 to 1080)
private fun answer(t:FakeTransport):Triple<Int?,Int?,Int?>{
    val body=t.cmds().last{it.type==MsgType.VIDEO_ENCODER_INIT_DONE}.body
    val fields=checkNotNull(PbReader.parse(body))
    return Triple(PbReader.int(fields,1),PbReader.int(fields,2),PbReader.int(fields,3))
}
fun main(){
    var count=0
    for(version in listOf(2,4))for(policy in listOf("BAIDU","AS_REQUESTED","FIXED"))for((index,size) in sizes.withIndex())for(rate in rates){
        val p=when(policy){"BAIDU"->VideoSizePolicy.BAIDU;"AS_REQUESTED"->VideoSizePolicy.AS_REQUESTED;else->VideoSizePolicy.fixed(1280,720)}
        val expected=when(policy){"BAIDU"->(if(version==2)old else modern)[index];"AS_REQUESTED"->(size.first/16*16 to size.second/16*16);else->1280 to 720}
        val fps=if(rate==60)30 else rate
        val t=FakeTransport(TransportKind.USB_AOA);val listener=RecordingListener()
        val s=CarLifeSession(t,SessionConfig(DeviceInfo(),videoSize=p,contentEncryption=false,startFallback=false),listener)
        try{
            s.start()
            t.cmd(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(version,0))
            t.cmd(MsgType.VIDEO_ENCODER_INIT,Msgs.videoEncoderInfo(size.first,size.second,rate))
            listener.await("video config")
            val cfg=checkNotNull(listener.videoConfig)
            check(cfg.width to cfg.height==expected&&cfg.fps==fps&&cfg.encoderFps==fps)
            check(cfg.requestedWidth==size.first&&cfg.requestedHeight==size.second&&cfg.requestedFps==rate)
            check(answer(t)==Triple(expected.first,expected.second,fps))
            t.cmd(MsgType.VIDEO_ENCODER_INIT,Msgs.videoEncoderInfo(size.second,size.first,30))
            check(answer(t)==Triple(expected.first,expected.second,fps))
            check(listener.count("video config")==1)
            t.cmd(MsgType.VIDEO_ENCODER_START)
            listener.await("video start")
            val before=t.cmdTypes().count{it==MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE}
            t.cmd(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE,Msgs.frameRate(60))
            check(t.cmdTypes().count{it==MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE}==before)
            t.cmd(MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE,Msgs.frameRate(20))
            listener.await("fps 20")
            check(t.cmdTypes().count{it==MsgType.VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE}==before+1)
            count++
        }finally{s.close()}
        check(t.closed)
    }
    println("QA-14 CarLife: $count/216 actual session display negotiation, repeated rotation request and frame-rate cases passed")
    var fallback=0
    for(policy in listOf(VideoSizePolicy.BAIDU,VideoSizePolicy.AS_REQUESTED))for(size in listOf(0 to 0,0 to 720,1280 to 0)){
        val t=FakeTransport();val l=RecordingListener();val s=CarLifeSession(t,SessionConfig(DeviceInfo(),videoSize=policy,contentEncryption=false,startFallback=false),l)
        try{
            s.start();t.cmd(MsgType.HU_PROTOCOL_VERSION,Msgs.protocolVersion(4,0))
            t.cmd(MsgType.VIDEO_ENCODER_INIT,Msgs.videoEncoderInfo(size.first,size.second,0))
            l.await("video config")
            check(answer(t)==Triple(1280,720,30));fallback++
        }finally{s.close()}
    }
    check(VideoSizePolicy.AS_REQUESTED.choose(15,720,4,0)==1280 to 720)
    check(VideoPlan.chooseFps(60,60)==60)
    println("QA-14 CarLife: $fallback/6 missing-dimension fallback cases passed")
    println("QA-14 LIMITATION: default BAIDU tiers are landscape; AS_REQUESTED rounds down to multiples of 16; repeated INIT retains negotiated dimensions; fresh session can choose new dimensions; 60 fps default falls back to 30; fixed 60 is policy only, not verified receiver support")
    println("QA-14 PASS: simulated negotiation only")
}
