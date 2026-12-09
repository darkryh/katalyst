# Discovery goldens

The tests compare UTF-8 snapshots under each module's `src/test/resources/golden` directory. The
DI inspector renders the boot plan (`PlannedDiscoverySnapshot`), including the dependency probes and
validation the preflight runs. Scheduler and lifecycle snapshots exercise actual boots. The later executor can
supply its observations to the same assertions.

The discovery format records ordered category members, table and configuration types, route owners,
method descriptors and install priorities, binding keys and callable shapes, dependency flags,
validation results, and analyzer probe occurrences. An empty probe container makes the inspection
independent of feature providers, so an unresolved dependency in that inspection can be available
during application boot. The DI probe fixture also records an exception followed by a successful
probe of the same key. Real boot snapshots pin lifecycle outcomes separately.

Route rows follow the runtime's install priority. Raw `Class.getDeclaredMethods()` order was
observed to change between JVMs for `QualifyingRoutesKt` and `RouteFunctionModuleOrderTestKt`.
Within a priority, preserve the positions of each route owner and sort its methods by name and
descriptor. Cross-owner positions, priorities and all descriptors remain part of the comparison.
In the scheduler fixture, `<system-default>` stands for the platform's default zone. The
scheduler telemetry registry exposes unordered names, so identity lists are sorted by name.
The scheduler invocation, rejection, failure and lookup rows retain their observed order.

On a mismatch the test writes the candidate to `build/discovery-snapshots/<name>.txt` in the module.
Compare it with the source resource before approving changes. Run the fixture tests in fresh JVMs
with Gradle's `--rerun` test option to check reproducibility. The sample is a standalone consumer
build and resolves the experimental runtime from Maven local. Run its tests separately with
`-p samples :katalyst-example:test`. Telleny's baselines and comparison tooling live outside the
repository.
