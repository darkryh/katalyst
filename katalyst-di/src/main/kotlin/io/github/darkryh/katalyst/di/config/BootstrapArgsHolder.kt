package io.github.darkryh.katalyst.di.config

/**
 * Thread-local launch arguments for engine factories and configuration sources constructed
 * during the application bootstrap block.
 */
object BootstrapArgsHolder {
    private val holder = ThreadLocal<BootstrapArgs?>()

    fun set(args: BootstrapArgs?) {
        if (args == null) {
            holder.remove()
        } else {
            holder.set(args)
        }
    }

    fun current(): BootstrapArgs? = holder.get()

    fun clear() {
        holder.remove()
    }
}
