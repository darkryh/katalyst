# Use libraries in a native image

**Experimental**, like [native images](build-native-image.md) themselves.

A native image contains only what the build can see. A library that finds your classes by reflection needs
to be told about. Describe how the library uses them, and Katalyst registers the exact members at build time.

```kotlin
katalyst {
    native {
        reflection {
            models(packages("com.example.dto"))
        }
    }
}
```

Enable the native plugin with `katalyst { native { enabled.set(true) } }` in application builds. Without it they do nothing, so JVM builds are not affected.

## Choose a rule

| Your library | Rule |
| --- | --- |
| creates and reads your data classes (Jackson, SnakeYAML, templates) | `models(...)` |
| reads and writes their fields directly (Gson) | `models(...) { fields() }` |
| calls your functions (Koog tools, plugins, callbacks) | `callable(...)` |
| only creates your classes (factories, plugins named in configuration) | `constructors(...)` |
| reads or writes single fields | `fields(...)` |

`models` registers constructors, getters, setters, record components and enum types. It also follows every type it
reaches: properties, constructor parameters, list and map elements, parents and sealed subclasses. Name the root
type and the rest is included.

`callable` registers the functions with their default arguments and annotations, and follows parameter and result
types like `models`. `constructors` and `fields` register only what they name.

Choose classes with:

- `classes("com.example.Order")`: exact JVM names. A nested class is `com.example.Order$Line`, written `\$` in Kotlin.
- `packages("com.example.dto")`: a package and its subpackages.
- `subtypesOf("com.example.Plugin")`: every implementation in the application and its dependencies.
- `annotatedWith("com.example.Stored")`: classes that carry the annotation.

Choose functions with `functionsAnnotatedWith(annotation, on = classes)`, `functionsNamed(name, on = classes)` or
`publicFunctionsOf(classes)`. Choose fields with `fieldsAnnotatedWith(annotation)` or `fieldsNamed(name, on = classes)`.
For one name you can pass the class selector positionally, as in `fieldsNamed("rows", classes("dto.Order"))`.
Both `Named` selectors also accept several names, and each one must match. In Kotlin, pass the selector
with `on =` after the names. In Groovy, pass the names as a `String[]` followed by the selector.

In a Groovy build script `native` is a reserved word. Write `katalyst { delegate.native { ... } }`.

## Check the result

A rule that matches nothing fails the build. `build/reports/katalyst/native-reflection.txt` lists what each rule
registered, why each type is included, and where a rule stopped.

```sh
./gradlew katalystNative
```

Two cases need another rule:

- **An interface that is not sealed.** Katalyst cannot know which implementation you use. The report lists it as an
  open interface. Add `models(subtypesOf("com.example.Shape"))`.
- **`Any`, or a type that exists only as a string.** Name the classes yourself.

The build cannot prove that a library works. Run the features you use against the native executable. A missing
registration stops with `MissingReflectionRegistrationError` and names the member.

## Recipes

Katalyst's CI builds these in a native image on Linux x86_64 and compares the output with the JVM. Only the operations
in [`harness/native-libraries`](https://github.com/darkryh/katalyst/tree/master/harness/native-libraries) and
[`harness/native-documents`](https://github.com/darkryh/katalyst/tree/master/harness/native-documents) are covered.

Put the rules inside `reflection { }`. "Metadata" below means GraalVM's own file, for what is not reflection on
classes: `src/main/resources/META-INF/native-image/<group>/<artifact>/reachability-metadata.json`.

### Koog tools

```kotlin
callable(
    functionsAnnotatedWith(
        "ai.koog.agents.core.tools.annotations.Tool",
        on = subtypesOf("ai.koog.agents.core.tools.reflect.ToolSet"),
    ),
)
```

This one rule covers every tool set, including those in other modules. Add this metadata:

```json
{
  "reflection": [{ "type": "ai.koog.agents.core.tools.reflect.ToolFromCallable" }],
  "resources": [{ "glob": "kotlinx-schema.properties" }]
}
```

### Jackson, SnakeYAML and Thymeleaf

```kotlin
models(packages("com.example.dto"))
```

SnakeYAML needs the class you load into. Thymeleaf needs the objects used in template expressions, and
`{ "glob": "views/*.html" }` in the metadata's `resources` for your templates. If a template calls a utility object or
uses operators, add these too:

```kotlin
callable(
    publicFunctionsOf(classes("org.thymeleaf.expression.Strings")), // #strings
    functionsNamed("isLeftAllowed", "isRightAllowed", on = packages("org.thymeleaf.standard.expression")),
)
```

### Gson

```kotlin
models(classes("com.example.dto.Route")) { fields() }
```

### MaxMind GeoIP2

```kotlin
models(classes("com.maxmind.geoip2.model.CityResponse", "com.maxmind.db.Metadata"))
```

Name the response class of each database you query.

### Caffeine

```kotlin
val caffeine = packages("com.github.benmanes.caffeine.cache")
fields(
    fieldsNamed(
        "FACTORY", "maximum", "weightedSize",
        "expiresAfterAccessNanos", "expiresAfterWriteNanos", "refreshAfterWriteNanos",
        on = caffeine,
    ),
)
constructors(subtypesOf("com.github.benmanes.caffeine.cache.NodeFactory"))
```

Caffeine picks generated classes for the cache and its entries from the builder's options. The harness builds
and uses caches with 720 combinations of those options.

### Firebase Cloud Messaging

```kotlin
fields(fieldsAnnotatedWith("com.google.api.client.util.Key"))
constructors(packages("com.google.firebase.internal", "com.google.firebase.messaging.internal"))
```

Add `{ "glob": "admin_sdk.properties" }` to `resources`. Firebase parses JSON with
`com.google.http-client:google-http-client-jackson2`, which arrives through Cloud Storage. If you exclude Cloud
Storage, add that dependency yourself. The test excludes Firestore and Cloud Storage, whose Netty
dependencies stopped the native build. Those two are not supported by this recipe.

### Apache POI

```kotlin
constructors(packages("org.openxmlformats.schemas"))
fields(
    fieldsNamed("table", on = packages("org.openxmlformats.schemas")),
    fieldsNamed("typeSystem", on = packages("org.apache.xmlbeans.metadata.system", "org.apache.poi.schemas")),
)
```

POI also needs its schema files as resources. Copy the POI and XMLBeans entries from the
[tested metadata](https://github.com/darkryh/katalyst/blob/master/harness/native-documents/src/main/resources/META-INF/native-image/com.example/native-documents/reachability-metadata.json).
The test creates and reads `.xlsx` and `.docx` files. Features it does not use, such as charts, are not covered.

### Flexmark and docx4j

JAXB needs several rules and metadata entries. Start from the
[tested build file](https://github.com/darkryh/katalyst/blob/master/harness/native-documents/build.gradle.kts).
It converts Markdown to a Word file and reads it back.

Next to Flexmark's Word converter, Gradle can select a newer Log4j API than Log4j Core. POI still works, but logs a
`NoSuchMethodError`, also on the JVM. Align the modules with the `log4j-api` version that POI brings:

```kotlin
implementation(platform("org.apache.logging.log4j:log4j-bom:2.26.1"))
```

### PDFBox

PDFBox needs no reflection rules. Add `{ "glob": "org/apache/pdfbox/resources/**" }` to `resources` and
`buildArgs.add("-H:+AddAllCharsets")`. Page rendering uses the JDK's graphics code, described next.

### Images and text

`ImageIO`, `BufferedImage` and `Graphics2D` need no rules and no metadata of yours, on Linux. Katalyst ships the
entries that the JDK's native code needs. An image that cannot reach this code does not grow. A CIO application with a
database grew by 0.8 %, because its libraries refer to these classes. GraalVM does not support this code on macOS.

- `nativeCompile` writes shared libraries (`.so`) next to the executable. Deploy them together.
- Text needs fontconfig, FreeType and at least one font on the machine, such as DejaVu Sans.
- Text also needs `java.home`. Katalyst sets it to `/usr` at startup when it is missing. If you draw text before
  `katalystApplication` starts, pass `-Djava.home=/usr -Dsun.font.layout.ffm=false` yourself.

The test compares exact pixels with the JVM, on the same machine, for:

- JPEG (gray, CMYK, progressive, with an ICC profile), PNG, GIF (animated), BMP, TIFF and WBMP, and damaged files
- scaling, rotation, blur, color conversion, gradients and clipping
- text with antialiasing, kerning and Arabic script

Windows on a screen, printing, sound, and ImageIO plug-ins from other libraries are not covered.

### ICU4J and RabbitMQ

The RabbitMQ client needed no rules, but the test only writes and reads a protocol frame. It never connects to a
broker, so check yours. ICU4J needs its data files:

```json
{ "glob": "com/ibm/icu/ICUConfig.properties" },
{ "glob": "com/ibm/icu/impl/data/icudata/*.icu" },
{ "glob": "com/ibm/icu/impl/data/icudata/*.res" }
```

## Other libraries

1. Look for metadata the library already provides. The GraalVM plugin downloads shared metadata by default.
2. Choose a rule from the table above and run `./gradlew katalystNative`.
3. Read the report, build the image and use the feature. Add the member that the error names.

Reflection rules cannot add runtime class generation. A library that writes new bytecode while it runs, such as a
mocking or proxy library, does not work in a native image.
