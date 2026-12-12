# Events

Katalyst's event system is split across two modules: `katalyst-events` defines the contracts
(`DomainEvent`, `EventHandler`, validation), and `katalyst-events-bus` provides the in-process
bus, transaction awareness, side effects, and deduplication. For a walkthrough, see
[Publish and handle events](../how-to/publish-and-handle-events.md).

Enable it with `features { enableEvents() }`.

## DomainEvent

```kotlin
interface DomainEvent {
    val eventId: String                 // default: derived per instance; used for deduplication
    fun getMetadata(): EventMetadata    // default supplied
    fun eventType(): String             // default: metadata.eventType
}
```

Events are immutable, past-tense facts. A plain data class is enough:

```kotlin
data class UserRegisteredEvent(
    val accountId: Long,
    val email: String,
    val displayName: String
) : DomainEvent
```

`eventId` backs deduplication: a retried transaction re-publishing the same event id is not
delivered twice. `EventMetadata` carries the event type, correlation id, causation id,
timestamps, version, and source.

### Event hierarchies

A handler registered for a base type receives every event assignable to it. Sealed classes are
the usual way to group related events, and a handler of the sealed parent receives every concrete
subtype:

```kotlin
sealed class UserEvent : DomainEvent
data class UserCreatedEvent(val id: Long) : UserEvent()
data class UserDeletedEvent(val id: Long) : UserEvent()
```

The same holds for an abstract class, an open class, an interface, or a leaf below a non-sealed
intermediate — and an `EventHandler<DomainEvent>` therefore acts as a catch-all that sees every
published event. A handler is invoked **at most once per event**, even when several of the types
it is registered under match.

## EventHandler

```kotlin
interface EventHandler<T : DomainEvent> {
    val eventType: KClass<T>
    suspend fun handle(event: T)
}
```

Implement it and place the class under a scanned package; it is discovered and registered
automatically. Contract:

- Multiple handlers may listen to the same event type.
- In `SYNC_BEFORE_COMMIT` mode (the default) or inside a transaction, handlers run one after another.
  Otherwise they run in parallel.
- A handler that throws does not stop the others. Once all have run, `publish` throws
  `EventPublishingException` with every failure.
- Handlers should be idempotent and complete reasonably quickly.

```kotlin
class UserRegistrationHandler(
    private val userProfileService: UserProfileService
) : EventHandler<UserRegisteredEvent> {
    override val eventType = UserRegisteredEvent::class
    override suspend fun handle(event: UserRegisteredEvent) {
        userProfileService.createProfileForAccount(event.accountId, event.displayName)
    }
}
```

## EventBus

```kotlin
interface EventBus {
    suspend fun publish(event: DomainEvent)
    // registration is performed at startup by the framework
}
```

Inject the bus to publish. Outside a transaction, `publish` runs every handler for the event type and
returns when they complete, or throws `EventPublishingException` if any failed. Inside a
transaction it queues the event and returns.

```kotlin
class AuthService(private val eventBus: EventBus) : Service {
    suspend fun register(...) = transactionManager.transaction {
        // …
        eventBus.publish(UserRegisteredEvent(id, email, name))
    }
}
```

Handlers are registered during startup auto-discovery — do not call `register` yourself.

### Observe as a Flow

A `Component` can consume events reactively with the `eventsOf<T>()` extension instead of
implementing a handler:

```kotlin
eventBus.eventsOf<UserRegisteredEvent>().collect { event -> /* … */ }
```

`ApplicationEventBus` is the default implementation, exposing handler subscriptions over a
`SharedFlow`.

## Transaction-aware publishing

`TransactionAwareEventBus` queues events published inside a transaction. When events are enabled,
`EventsTransactionAdapter` validates the queue and delivers `SYNC_BEFORE_COMMIT` events inside
the transaction. It defers `ASYNC_AFTER_COMMIT` events until commit succeeds. Rollback discards
queued and deferred events.

Before-commit handlers can publish events through the injected `EventBus`. The adapter drains
the queue in FIFO waves. Each wave contains the events waiting when it starts. Events published
by handlers follow the same validation, deduplication, and handling mode as events from the
transaction body. Events published by later before-commit adapters follow those rules too.
A transaction that needs more than 100 waves rolls back with an error naming the event types
still being published. The default retry policy does not retry this error.

With no active transaction, publishing from a handler delivers the event immediately. The
`publishPendingEvents` helper also drains in waves and logs individual failures before continuing.

Before-commit handlers share the transaction, so their database work rolls back with it. Effects
outside the database do not: if a later handler or the commit fails, an email already sent stays
sent. Use `ASYNC_AFTER_COMMIT` for those. See
[Choose when handlers run](../how-to/publish-and-handle-events.md#choose-when-handlers-run).

### Time limits and failures

`EventHandlerConfig.timeoutMs` sets a time limit in milliseconds for each handler in
`SYNC_BEFORE_COMMIT` mode. It defaults to `0` for no limit and rejects negative values.
A handler that runs past the limit fails with a `java.util.concurrent.TimeoutException`
that names the handler and the limit. Cancellation is cooperative. Blocking code runs to
completion, and a late return still counts as a timeout. The enclosing transaction can
cancel the handler independently. The default transaction retry policy does not retry
handler timeouts.

`failOnHandlerError` defaults to `true`, so a before-commit handler failure rolls back the
transaction. Set it to `false` to log the failure and continue. A JDBC savepoint rolls back the
failed handler's database work, and any events it queued or deferred are dropped. Earlier events
are kept. A failed savepoint rollback aborts the transaction. Outside a transaction,
`publish()` throws `EventPublishingException` for handler failures regardless of this setting.

## Side effects

`EventSideEffect` wraps a `DomainEvent` for the generic transactional side-effect framework
(`TransactionalSideEffect`), so publishing can be scheduled as a `SYNC_BEFORE_COMMIT` or
`ASYNC_AFTER_COMMIT` side effect alongside other transactional work. It is a thin wrapper that
delegates to the event bus for the actual publish.

`SideEffectConfig` uses the same defaults. Its time limit applies to each before-commit
attempt. With `failOnHandlerError = false`, each attempt has its own savepoint so a retry can
proceed after a failed SQL statement. A final failure rolls back the side effect and lets the
transaction continue. `ASYNC_AFTER_COMMIT` work ignores both settings.

## Deduplication

The bus deduplicates by `eventId` through an `EventDeduplicationStore`:

| Implementation | Behavior |
|----------------|----------|
| `InMemoryEventDeduplicationStore` | Tracks seen event ids in memory. |
| `NoOpEventDeduplicationStore` | Disables deduplication. |

A before-commit event with a tolerated failure is skipped if it is queued again in the same
transaction. The store records successful publishes, so a later transaction can publish the
failed event again.

## Interception, modes, and topology

| Type | Purpose |
|------|---------|
| `EventBusInterceptor` | Hook `beforePublish` / `afterPublish`; an interceptor can abort a publish (`InterceptResult`). |
| `EventHandlingMode` | Controls how handlers are executed for an event. |
| `EventHandlerRegistry` / `InMemoryEventHandlerRegistry` | Where handlers are registered. |
| `EventTopology` | Wires handlers to the bus at startup. |
| `PublishResult` / `HandlerFailure` | The outcome of a publish and any per-handler failures. |

## Validation

`katalyst-events` includes an event-validation layer: `EventValidator`,
`BaseEventValidator`, `CompositeEventValidator`, and `NoOpEventValidator`. The bus side adds
`EventPublishingValidator` (default `DefaultEventPublishingValidator`) to validate events
before publishing. Validation failures raise `EventValidationException`.

## Exceptions

`katalyst-events`: `EventException` and subtypes (`EventHandlerException`,
`EventPublishException`, `EventValidationException`, `EventSerializationException`,
`EventDeserializationException`, `EventRoutingException`, `EventConfigurationException`,
`EventHandlerRegistrationException`).

`katalyst-events-bus`: `EventPublishingException`, `HandlerException` and subtypes
(`HandlerExecutionException`, `HandlerRegistrationException`, `HandlerDiscoveryException`,
`InvalidHandlerMetadataException`, `WrongEventTypeException`).

## See also

- [Publish and handle events](../how-to/publish-and-handle-events.md)
- [Transactions](transactions.md) — the adapter that defers delivery to commit.

