# AOT package qualification

Katalyst links the effective ordered classpath. A local JAR manifest can add JARs or directories
to that order. The linker records the edges, including those from dependencies, and seals every
target. Keep relative paths intact when relocating a deployment. Unresolved or remote edges fail
qualification. A dependency whose manifest presence or entry metadata changes needs a new plan.

Publish the plan and its generation manifest together with the generated classes and helpers.
Before activation the runtime checks the plan format and generated ABI, verifies the cohort at
the loader's actual resource origin, and checks the launch JVM's Java feature. Production
packages carry no test index.

A packager should call `ArchiveSeal.seal` on the final fat JAR or `ArchiveSeal.sealThin` on an
application JAR with an explicit launch classpath or a launcher manifest. A fat JAR contains its
whole linked classpath and must have an empty manifest `Class-Path`. The thin qualifier uses the
final launcher manifest and verifies its resolved order against the plan. Qualification checks
payload integrity and compares executable class bytes and generated outputs against linked
inputs. Qualify again after changing the archive.

The launch seal compares ZIP central-directory metadata for JARs and file contents for loose
classes. It replays recorded manifest edges without reading dependency manifest payloads. A
payload-only edit can leave JAR entry metadata intact. To enforce artifact integrity at deployment,
verify an independently trusted digest or signature before launch and keep the verified inputs
immutable for the lifetime of the process.
