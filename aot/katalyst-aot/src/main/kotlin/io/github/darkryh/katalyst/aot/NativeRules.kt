package io.github.darkryh.katalyst.aot

import java.io.Serializable

/** Resolved, relocatable input shared with the Gradle task. */
data class NativeRule(
    val access: Access,
    val selector: Selector?,
    val names: List<String>,
    val annotation: String? = null,
    val fields: Boolean = false,
    val member: String? = null,
) : Serializable {
    enum class Access { CALLABLE, MODELS, FIELDS, CONSTRUCTORS }
    enum class Selector(val label: String) {
        CLASSES("classes"), PACKAGES("packages"), SUBTYPES("subtypesOf"), ANNOTATED("annotatedWith")
    }

    override fun toString(): String {
        val scope = selector?.let { s -> names.joinToString(", ", "${s.label}(", ")") { "\"$it\"" } }
        val on = scope?.let { ", on = $it" }.orEmpty()
        return when (access) {
            Access.CALLABLE -> when {
                member != null -> "callable(functionsNamed(\"$member\"$on))"
                annotation != null -> "callable(functionsAnnotatedWith(\"$annotation\"$on))"
                else -> "callable(publicFunctionsOf($scope))"
            }
            Access.FIELDS -> if (member != null) "fields(fieldsNamed(\"$member\"$on))"
                else "fields(fieldsAnnotatedWith(\"$annotation\"$on))"
            Access.MODELS -> "models($scope)" + if (fields) " { fields() }" else ""
            Access.CONSTRUCTORS -> "constructors($scope)"
        }
    }

    companion object {
        fun canonical(rules: List<NativeRule>): List<NativeRule> = rules.map {
            it.copy(names = it.names.distinct().sorted())
        }.distinct().sortedBy { it.toString() }
    }
}
