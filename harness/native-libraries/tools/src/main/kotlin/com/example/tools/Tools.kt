package com.example.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import kotlinx.coroutines.yield
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable enum class Mode { AIR, ROAD }
@Serializable data class Parcel(val label: String, val weight: Int, val lid: Lid? = null)
@Serializable data class Lid(val color: String = "red")
@Serializable data class Cost(val cents: Int)
@Serializable @JvmInline value class TrackingId(val value: Int)

@Serializable sealed interface Choice {
    @Serializable @SerialName("pick") data class Pick(val key: String) : Choice
    @Serializable @SerialName("skip") data class Skip(val why: String) : Choice
}

@Serializable(with = TokenSerializer::class) data class Token(val code: String)
object TokenSerializer : KSerializer<Token> {
    override val descriptor = PrimitiveSerialDescriptor("Token", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Token) = encoder.encodeString(value.code)
    override fun deserialize(decoder: Decoder) = Token("read-" + decoder.decodeString())
}

class ParcelTools : Clock() {
    @Tool @LLMDescription("Price parcels")
    fun price(
        @LLMDescription("Parcels") parcels: List<Parcel>,
        @LLMDescription("Route") mode: Mode,
        @LLMDescription("Multiplier") times: Int = 2,
    ) = "$mode ${parcels.map { it.lid }} ${parcels.sumOf { it.weight } * times}"

    @Tool @LLMDescription("Add costs")
    suspend fun total(@LLMDescription("Costs") costs: Map<String, Cost>, @LLMDescription("Tag") tag: String?): String {
        yield()
        return "$tag ${costs.values.sumOf { it.cents }}"
    }

    @Suppress("unused")
    private fun unrelated() = 42
}

class OrderTools : ToolSet {
    @Tool @LLMDescription("Choose")
    fun choose(@LLMDescription("Choice") choice: Choice) = choice.toString()

    @Tool @LLMDescription("Track")
    fun track(@LLMDescription("Id") id: TrackingId) = "tracking ${id.value}"

    @Tool @LLMDescription("Read a token")
    fun open(@LLMDescription("Token") token: Token) = token.code
}
