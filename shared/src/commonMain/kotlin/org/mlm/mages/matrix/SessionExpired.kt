package org.mlm.mages.matrix

class SessionExpiredException(val userId: String? = null) : IllegalStateException("Session expired")

fun Throwable.isSessionExpired(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        if (current is SessionExpiredException) return true
        current = current.cause
    }
    return false
}
