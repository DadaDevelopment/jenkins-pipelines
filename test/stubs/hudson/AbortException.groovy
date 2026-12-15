package hudson

/** Compile-time stand-in for hudson.AbortException, for headless tests. */
class AbortException extends IOException {
    AbortException(String message) {
        super(message)
    }
}
