import org.junit.runner.*
import org.junit.runner.manipulation.Filter
fun main(args: Array<String>) {
    val excluded = setOf(
        "carlife.phone.security.SecurityTest.authSignatureDecryptsWithPublicKey",
        "carlife.phone.session.CarLifeSessionTest.authenticationVariants"
    )
    val request = Request.classes(*args.map { Class.forName(it) }.toTypedArray())
        .filterWith(object : Filter() {
            override fun shouldRun(d: Description): Boolean =
                if (d.isTest) d.className + "." + d.methodName !in excluded else d.children.any { shouldRun(it) }
            override fun describe() = "Exclude embedded private credential operations"
        })
    val run = JUnitCore().run(request)
    println("Legacy JUnit executed ${run.runCount}, failures ${run.failureCount}, ignored ${run.ignoreCount}, explicitly excluded ${excluded.size}")
    run.failures.forEach { println(it.description.toString() + " " + it.exception.javaClass.name) }
    check(run.wasSuccessful() && run.runCount == EXPECTED_TESTS)
}

/** Every JVM test must run: a lower count means a test class or method was silently lost. */
private const val EXPECTED_TESTS = 153
