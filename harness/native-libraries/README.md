# Native libraries

Checks Katalyst's reflection rules against real third-party libraries. Each job runs one library on the JVM and in the
native image, in its own process, and both must print the same output. `harness/native-documents` does the same for
ImageIO, PDFBox, Apache POI, flexmark and docx4j, whose image takes much longer to build.

Run from the repository root with JDK 25, GraalVM 25 in `GRAALVM_HOME` and Python 3.9+.

```sh
export NATIVE_M2="$(mktemp -d)"
./gradlew --no-daemon "-Dmaven.repo.local=$NATIVE_M2" publishToMavenLocal
harness/native-libraries/run.sh
harness/native-documents/run.sh
```

- `gson-unregistered` uses a class that no rule covers. It must fail in the native image.
- `pdfbox` and `images` run in the native image only on Linux. Keep the generated shared libraries alongside the
  executable and install fontconfig, FreeType and a font such as DejaVu Sans. `images` prints a SHA-256 of the pixels
  and samples of every image, so one different pixel fails it. The native-documents server draws text in a request,
  because a Katalyst boot prepares the image for text.
- The verifier checks provider errors in each job and requires logged readiness on both server launches.
- `tools` is a separate module, so the Koog rule also crosses a module boundary. One of its tool sets is a Java class.
- Firebase talks to a local server with a key made for the run. The only download is MaxMind's public test database.

The rules are in each `build.gradle.kts`, and `docs/how-to/use-libraries-in-native-images.md` explains them.
When you change one, change both.
