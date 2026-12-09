package org.mlm.mages.matrix

/** Display text of Rust `FfiError::NotFound`, the only form it takes over wasm. */
const val MXC_NOT_FOUND_MESSAGE = "Media not found"

/** Marker prefixing wasm mxc-not-found errors (see wasm_bridge media_data_url). */
const val MXC_NOT_FOUND_WASM_PREFIX = "mxc-not-found:"

class MxcNotFoundException(message: String = MXC_NOT_FOUND_MESSAGE) : IllegalStateException(message)

fun Throwable.isMxcNotFound(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        if (current is MxcNotFoundException) return true
        current = current.cause
    }
    return false
}
