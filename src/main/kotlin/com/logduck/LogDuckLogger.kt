package com.logduck

/** Where the client sends its warnings. */
public fun interface LogDuckLogger {
    public fun warn(message: String, error: Throwable?)
}

/** The default logger: writes to stderr. */
public object StderrLogger : LogDuckLogger {
    override fun warn(message: String, error: Throwable?) {
        System.err.println("[LogDuck] $message")
        error?.printStackTrace()
    }
}
