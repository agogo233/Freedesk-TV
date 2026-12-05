package com.github.catvod.crawler

/** ABI bridge. Plugin messages may contain credentials; host errors are reported separately. */
object SpiderDebug {
    @JvmStatic fun log(message: String?) { /* Never forward arbitrary source payloads to logcat. */ }
    @JvmStatic fun log(failure: Throwable?) { /* Never forward exception messages or stack payloads. */ }
}
