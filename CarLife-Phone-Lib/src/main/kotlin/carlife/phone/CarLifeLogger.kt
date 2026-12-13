package carlife.phone

/**
 * Logging hook of the library. Nothing is logged unless the application passes a logger. The library never logs
 * audio, video or vehicle position payloads.
 */
interface CarLifeLogger {
    /** Protocol events worth keeping in a support log (handshake steps, head unit identity, state changes). */
    fun info(message: String) {}

    /** Per-message detail (every message sent and received, rendered). */
    fun debug(message: String) {}

    fun error(message: String, error: Throwable? = null) {}

    companion object {
        val NONE: CarLifeLogger = object : CarLifeLogger {}

        /** Prints to standard output; for tests and command-line tools. */
        fun stdout(debug: Boolean = false): CarLifeLogger = object : CarLifeLogger {
            override fun info(message: String) = println("I $message")
            override fun debug(message: String) {
                if (debug) println("D $message")
            }
            override fun error(message: String, error: Throwable?) {
                println("E $message${error?.let { ": $it" } ?: ""}")
            }
        }
    }
}
