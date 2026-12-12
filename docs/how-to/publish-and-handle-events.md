# Publish and handle events

Katalyst includes an in-process event bus for decoupling parts of your application. A
service publishes a domain event; one or more handlers react to it. When you publish inside a
transaction, the event is held until your block finishes. By default its handlers then run just
before the commit, so the change and the reactions to it succeed or fail together.

## Enable events

```kotlin
features { enableEvents() }
```

Add the `katalyst-events` and `katalyst-events-bus` dependencies.

## Define a domain event

Implement `DomainEvent`. Events are immutable, past-tense facts.

```kotlin
import io.github.darkryh.katalyst.events.DomainEvent

data class UserRegisteredEvent(
    val accountId: Long,
    val email: String,
    val displayName: String
) : DomainEvent
```

`DomainEvent` supplies `eventId`, metadata, and an `eventType()` with sensible defaults, so
a plain data class is enough. To group related events, use a sealed hierarchy — a handler of
the sealed parent automatically receives every subtype. Any base type works the same way: an
abstract class, an interface, or `EventHandler<DomainEvent>` as a catch-all. A handler runs at
most once per event however many of its registered types match.

## Publish an event

Inject the `EventBus` and publish from a service, ideally inside a transaction:

```kotlin
import io.github.darkryh.katalyst.core.component.Service
import io.github.darkryh.katalyst.events.bus.EventBus

class AuthService(
    private val repository: AuthAccountRepository,
    private val eventBus: EventBus
) : Service {
    suspend fun register(email: String, displayName: String): AuthAccount =
        transactionManager.transaction {
            val account = repository.save(/* … */)
            eventBus.publish(UserRegisteredEvent(account.id!!, account.email, displayName))
            account
        }
}
```

Because the publish happens inside `transactionManager.transaction { … }`, the event is held
until the block completes. If the block throws, the event is discarded and no handler runs.

## Choose when handlers run

| Mode | Handlers run | A handler that throws |
|------|--------------|-----------------------|
| `SYNC_BEFORE_COMMIT` (default) | Before the commit, one after another, inside the transaction | Rolls the transaction back by default |
| `ASYNC_AFTER_COMMIT` | After the commit, in parallel | Is logged; the committed change stays |

Keep the default for database work that belongs to the same change. Use `ASYNC_AFTER_COMMIT` for
anything a rollback cannot undo, such as sending an email or calling another service. A
before-commit handler has already run if a later handler, or the commit itself, fails.

Set the mode per event type on `ApplicationEventBus`, for example from a component:

```kotlin
import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.events.bus.ApplicationEventBus
import io.github.darkryh.katalyst.events.bus.EventHandlerConfig
import io.github.darkryh.katalyst.events.bus.EventHandlingMode

class EventModes(eventBus: ApplicationEventBus) : Component {
    init {
        eventBus.configureHandlers(
            EventHandlerConfig(
                eventType = UserRegisteredEvent::class.qualifiedName!!,
                handlingMode = EventHandlingMode.ASYNC_AFTER_COMMIT,
            )
        )
    }
}
```

The mode applies to the exact event class, not to its subtypes.

Handlers can publish more events through the injected `EventBus`. Before commit, the bus
processes the queued events in order, then processes the events their handlers published in
the next wave. Asynchronous events wait for a successful commit. When a handler publishes
with no active transaction, the bus delivers the new event immediately.

If before-commit processing needs more than 100 waves, the transaction rolls back. Each wave
can contain any number of events. The error lists the event types to check for a cycle.

### Limit before-commit handlers

Set `EventHandlerConfig.timeoutMs` to give each handler a time limit. The default is `0`
for no limit. A timeout cancels suspending work. Blocking work finishes and still counts
as a timeout if it returns late.

Set `failOnHandlerError = false` to continue after a failed handler. Its database writes
are rolled back and its queued events are dropped. The other handlers still run. Outside
a transaction, `publish()` still throws `EventPublishingException` on handler failure.

## Handle an event

Implement `EventHandler<T>`. Declare the event type and the `handle` function. Constructor
parameters are injected as usual.

```kotlin
import io.github.darkryh.katalyst.events.EventHandler

class UserRegistrationHandler(
    private val userProfileService: UserProfileService
) : EventHandler<UserRegisteredEvent> {
    override val eventType = UserRegisteredEvent::class

    override suspend fun handle(event: UserRegisteredEvent) {
        userProfileService.createProfileForAccount(event.accountId, event.displayName)
    }
}
```

Handlers are discovered under your scanned packages and registered automatically. Several
handlers can listen to the same event, and one that throws does not stop the others. Once all have
run, failures roll back the transaction by default and are logged in `ASYNC_AFTER_COMMIT`.
Outside a transaction, `EventPublishingException` reaches the caller. Make handlers
**idempotent**, since a retried transaction publishes its events again.

## Observe events as a stream

A `Component` can react to events as a Kotlin `Flow` instead of a handler — useful for
projections and monitors:

```kotlin
import io.github.darkryh.katalyst.core.component.Component
import io.github.darkryh.katalyst.events.bus.EventBus
import io.github.darkryh.katalyst.events.bus.eventsOf
import kotlinx.coroutines.*

class RegistrationMonitor(private val eventBus: EventBus) : Component {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        scope.launch {
            eventBus.eventsOf<UserRegisteredEvent>().collect { event ->
                log.info("Saw registration for ${event.email}")
            }
        }
    }
}
```

## Verify

In an integration test, publish an event through the real bus and assert the handler's
effect — see [Test your application](test-applications.md). The
[sample app](https://github.com/darkryh/katalyst/tree/master/samples/katalyst-example)
includes `UserRegistrationFlowTest` as a worked example.

## Related

- [Events reference](../reference/events.md) — `EventBus`, `EventHandler`, side effects,
  deduplication, and transaction-aware publishing.
- [Transactions](../reference/transactions.md) — how deferred publishing is implemented.

