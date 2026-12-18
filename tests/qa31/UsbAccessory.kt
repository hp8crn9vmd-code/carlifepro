// QA-31 test double: on the desktop JVM the Android stub UsbAccessory cannot be built, so this class (same name and
// getters) goes first on the test classpath. Only the route-selection check uses it.
package android.hardware.usb

class UsbAccessory(val manufacturer: String?, val model: String?, val version: String?) {
    val description: String? get() = null
    val uri: String? get() = null
    val serial: String? get() = null
}
