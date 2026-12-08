package katalyst.ditest.probes

import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.di.injection.InjectNamed

class ExternalDependency

class ProbeConsumer(
    val optional: ExternalDependency? = null,
    @InjectNamed("live") val required: ExternalDependency,
) : Component
