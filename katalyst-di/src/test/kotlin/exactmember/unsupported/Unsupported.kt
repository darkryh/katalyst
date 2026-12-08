package exactmember.unsupported

import io.github.darkryh.katalyst.core.component.Component

class OuterComponent : Component {
    inner class InnerComponent(val name: String) : Component
}
