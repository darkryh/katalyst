package io.github.darkryh.katalyst.config.spi

/**
 * A launch override for a configuration key.
 *
 * @property value the literal override, which may contain secrets
 * @property source the value-free label used for diagnostics
 */
class LaunchValue(val value: String, val source: String) {
    override fun toString(): String = "LaunchValue"
}
