package io.github.darkryh.katalyst.discovery.model

import java.security.MessageDigest

/** Receipt for a verified native launch. The image has no archives to reopen at runtime. */
object NativeStamp {
    const val RESOURCE = "META-INF/katalyst/native.stamp"
    private const val SHA256 = 32

    /** Bind the ordered input digest to the exact encoded plan, including its main and classpath seal. */
    fun create(plan: ByteArray, inputs: ByteArray): ByteArray {
        require(inputs.size == SHA256)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(inputs)
        return inputs + digest.digest(plan)
    }

    /** Refuse missing, malformed and stale receipts before activating any application code. */
    fun requireVerified(plan: ByteArray, stamp: ByteArray?) {
        check(stamp != null && stamp.size == 2 * SHA256 && stamp.contentEquals(create(plan, stamp.copyOf(SHA256)))) {
            "Missing or mismatched Katalyst native verification stamp. Rebuild with the Katalyst plugin and nativeCompile."
        }
    }
}
