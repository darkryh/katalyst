package com.example.model

import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Polymorphic
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import java.time.Duration
import java.util.UUID

@Serializable
data class Item(val id: Int, val mood: Mood = Mood.CALM)

@Serializable
enum class Mood { CALM, @SerialName("loud") LOUD }

/** Its serializer takes the serializers of its type arguments. */
@Serializable
data class Page<T>(val items: List<T>, val next: Int? = null)

@Serializable
data class Two<A, B>(val first: A, val second: B)

@Serializable
sealed interface Shape

@Serializable
@SerialName("circle")
data class Circle(val radius: Double) : Shape

@Serializable
@SerialName("nothing")
data object Nothing : Shape

@Serializable
abstract class Animal {
    abstract val name: String
}

@Serializable
@SerialName("dog")
data class Dog(override val name: String, val good: Boolean = true) : Animal()

/** An open interface without an annotation, usable only through the module below. */
interface Job

@Serializable
@SerialName("cook")
data class Cook(val dish: String) : Job

@Serializable
data class Crew(@Polymorphic val job: Job, val pet: Animal)

@Serializable
data class Named(val value: String) {
    companion object Factory {
        fun of(value: String) = Named(value)
    }
}

@Serializable
data object Singleton

@JvmInline
@Serializable
value class Code(val text: String)

@Serializable(with = HexSerializer::class)
class Hex(val value: Int)

object HexSerializer : KSerializer<Hex> {
    override val descriptor = PrimitiveSerialDescriptor("Hex", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Hex) = encoder.encodeString(value.value.toString(16))
    override fun deserialize(decoder: Decoder) = Hex(decoder.decodeString().toInt(16))
}

@Serializable
data class Contextuals(@Contextual val id: UUID, @Contextual val wait: Duration, val code: Code, val hex: Hex)

object UuidSerializer : KSerializer<UUID> {
    override val descriptor = PrimitiveSerialDescriptor("Uuid", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: UUID) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): UUID = UUID.fromString(decoder.decodeString())
}

object DurationSerializer : KSerializer<Duration> {
    override val descriptor = PrimitiveSerialDescriptor("Duration", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Duration) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Duration = Duration.parse(decoder.decodeString())
}

val wireJson = Json {
    encodeDefaults = true
    serializersModule = SerializersModule {
        contextual(UUID::class, UuidSerializer)
        contextual(Duration::class, DurationSerializer)
        polymorphic(Animal::class) { subclass(Dog::class) }
        polymorphic(Job::class) { subclass(Cook::class) }
    }
}
