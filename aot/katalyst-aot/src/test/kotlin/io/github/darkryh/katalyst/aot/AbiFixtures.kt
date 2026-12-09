package io.github.darkryh.katalyst.aot

@JvmInline
value class Count(val n: Int)

class CountFixture(val count: Count, val label: String)
class NullableValueFixture(val wrapped: Wrapped?)

class NoAccessor private constructor(val name: String)

class OuterFixture {
    inner class InnerComponent(val name: String)
}
