package multimodule.feature

import multimodule.core.WidgetService
import io.github.darkryh.katalyst.core.component.Service

class FeatureService(private val widgets: WidgetService) : Service {
    suspend fun create(name: String): Long = widgets.create(name)

    suspend fun names(): Set<String> = widgets.names()
}
