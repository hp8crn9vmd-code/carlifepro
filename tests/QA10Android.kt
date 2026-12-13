package carlife.phone.sdk

import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadow.api.Shadow

@Implements(UsbManager::class)
class Qa10UsbState {
    var items:Array<UsbAccessory>?=null
    var grants:Set<UsbAccessory> = emptySet()
    @Implementation fun getAccessoryList()=items
    @Implementation fun hasPermission(item:UsbAccessory)=item in grants && items?.contains(item)==true
}
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE,shadows=[Qa10UsbState::class])
class QA10Android {
    @Suppress("DEPRECATION")
    private fun accessory(model:String,serial:String)=UsbAccessory("Baidu",model,"test","1.0.0",null,serial)
    @Test fun competingAccessoriesPermissionChangesDetachAndReattach(){
        val app=RuntimeEnvironment.getApplication()
        val manager=app.getSystemService(UsbManager::class.java)!!
        val shadow=Shadow.extract<Qa10UsbState>(manager)
        val a=accessory("CarLife","qa10-a");val b=accessory("CarLife","qa10-b");val foreign=accessory("foreign","qa10-c")
        shadow.items=arrayOf(foreign,a,b)
        shadow.grants=setOf(b)
        val seen=mutableListOf<Pair<UsbAccessory,Boolean>>();val removed=mutableListOf<UsbAccessory>()
        val discovery=AutoDiscovery(app,object:DiscoveryListener{
            override fun onUsb(accessory:UsbAccessory,permitted:Boolean){seen.add(accessory to permitted)}
            override fun onDetached(accessory:UsbAccessory){removed.add(accessory)}
            override fun onWireless(target:WirelessTarget){fail("USB only must not start radio")}
        }).start(wireless=false)
        try{
            assertEquals(setOf(a to false,b to true),seen.toSet())
            discovery.refreshUsb();assertEquals(2,seen.size)
            val routes=Routes(carlife.phone.session.SessionConfig(carlife.phone.protocol.DeviceInfo()))
            assertThrows(IllegalArgumentException::class.java){routes.usb(manager,foreign)}
            val session=ProjectionSession(routes.usb(manager,a),object:Listener{}).start()
            assertTrue(session.awaitClosed(3000));assertEquals(Reason.DENIED,session.state.reason);assertEquals(1,session.state.attempt)
            shadow.grants=setOf(a);discovery.refreshUsb()
            assertEquals(setOf(a to true,b to false),seen.takeLast(2).toSet())
            shadow.items=arrayOf(b,foreign);discovery.refreshUsb();assertEquals(listOf(a),removed)
            shadow.items=arrayOf(a,b,foreign);shadow.grants=emptySet();discovery.refreshUsb()
            assertEquals(a to false,seen.last())
            assertEquals(1,removed.size)
        }finally{discovery.close();discovery.close()}
        println("QA-10 ANDROID PASS: competing accessories, permission isolation, denial, detach and reattach")
    }
}
