// QA-31 combined SDK on one JVM classpath with both libraries (CarLifePro and CarLinkPro, read-only from its pinned
// commit): route selection by USB accessory identity, then session isolation with both SDKs projecting at once.
import android.hardware.usb.UsbAccessory
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList

private fun accepts(sdkRoutes: String, a: UsbAccessory): Boolean =
    Class.forName(sdkRoutes).getMethod("accepts", UsbAccessory::class.java).invoke(null, a) as Boolean

/** Each suite is compiled on its own (both define a top-level main) and started by name. */
private fun run(mainClass: String) {
    try { Class.forName(mainClass).getMethod("main", Array<String>::class.java).invoke(null, emptyArray<String>()) }
    catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
}

fun main() {
    // 1. Route selection: each SDK claims only its own head unit; an app can offer an attached accessory to both.
    val cases = listOf(
        Triple(UsbAccessory("Baidu", "CarLife", "1.0"), true, false),
        Triple(UsbAccessory("ICCOA", "CarLink", "1.0.0"), false, true),
        Triple(UsbAccessory("ICCOA", "CarLink", "2.0"), false, false),
        Triple(UsbAccessory("Baidu", "CarLink", "1.0.0"), false, false),
        Triple(UsbAccessory("Google", "Android Auto", "1.0"), false, false),
        Triple(UsbAccessory(null, null, null), false, false))
    for ((a, life, link) in cases) {
        val l = accepts("carlife.phone.sdk.RoutesKt", a)
        val k = accepts("carlinkpro.sdk.RoutesKt", a)
        check(l == life && k == link) { "accessory ${a.manufacturer}/${a.model}/${a.version}: CarLife $l, CarLink $k" }
        check(!(l && k)) { "both SDKs claim ${a.manufacturer}/${a.model}" }
    }
    println("QA-31 route selection: ${cases.size} accessories; CarLife claims only Baidu/CarLife, CarLink only ICCOA/CarLink/1.0.0, never both")

    // 2. Session isolation: both SDKs' own session suites run at the same time in one process.
    val threads = ManagementFactory.getThreadMXBean()
    val base = threads.threadCount
    val failures = CopyOnWriteArrayList<String>()
    val runs = listOf(
        "CarLife (QA-33 driver: 40 sessions, reconnects, media, touches)" to { run("carlife.phone.sdk.QA33DriverKt") },
        "CarLink (QA-11: denial, invalid service, cancellation, retries)" to { run("QA11DebugKt") })
    repeat(2) { round ->
        val ts = runs.map { (name, body) ->
            Thread({ runCatching { body() }.onFailure { failures += "$name: $it" } }, "qa31-${name.take(7)}").apply { start() }
        }
        ts.forEach { it.join(240_000) }
        check(ts.none { it.isAlive }) { "round $round: a suite did not finish" }
        check(failures.isEmpty()) { "round $round: $failures" }
        println("QA-31 isolation round ${round + 1}: both suites passed concurrently")
    }
    val deadline = System.nanoTime() + 5_000_000_000L
    while (threads.threadCount > base && System.nanoTime() < deadline) Thread.sleep(50)
    val left = Thread.getAllStackTraces().keys.filter { it.isAlive && !it.isDaemon && it.name.startsWith("qa31").not() && it.name != "main" }
    println("QA-31 threads: $base before, ${threads.threadCount} after both SDKs closed; non-daemon left: ${left.map { it.name }}")
    check(threads.threadCount <= base + 2) { "threads ${threads.threadCount} > $base" }
    println("QA-31 PASS: route selection disjoint; both SDKs run sessions concurrently in one process without interference")
}
