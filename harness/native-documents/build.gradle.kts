plugins {
    id("io.github.darkryh.katalyst") version "1.0.0-beta10"
    id("org.graalvm.buildtools.native") version "1.1.21"
}

group = "com.example"
application { mainClass = "com.example.documents.MainKt" }

dependencies {
    implementation(platform("io.github.darkryh.katalyst:katalyst-bom:1.0.0-beta10"))
    implementation("io.github.darkryh.katalyst:katalyst-starter-web")
    implementation("io.github.darkryh.katalyst:katalyst-starter-engine-cio")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    // POI selects a newer Log4j API than the Core and 1.2 bridge pulled in by flexmark.
    implementation(platform("org.apache.logging.log4j:log4j-bom:2.26.1"))
    implementation("org.apache.poi:poi-ooxml:6.0.0")
    implementation("com.vladsch.flexmark:flexmark-docx-converter:0.64.8")
    implementation("org.docx4j:docx4j-JAXB-ReferenceImpl:11.4.9")
}

katalyst {
    scanPackages = listOf("com.example.documents")
    native {
        reflection {
            // Apache POI: XMLBeans creates its schema types by name
            constructors(packages("org.openxmlformats.schemas"))
            fields(
                fieldsNamed("table", on = packages("org.openxmlformats.schemas")),
                fieldsNamed("typeSystem", on = packages("org.apache.xmlbeans.metadata.system", "org.apache.poi.schemas")),
            )
            // flexmark: BitFieldSet reads the constants of these enums as fields
            models(
                classes(
                    "com.vladsch.flexmark.util.ast.TextContainer\$Flags",
                    "com.vladsch.flexmark.util.format.TrackedOffset\$Flags",
                    "com.vladsch.flexmark.util.sequence.BasedOptionsHolder\$Options",
                    "com.vladsch.flexmark.util.sequence.LineAppendable\$Options",
                    "com.vladsch.flexmark.util.sequence.LineInfo\$Flags",
                    "com.vladsch.flexmark.util.sequence.builder.ISegmentBuilder\$Options",
                ),
            ) { fields() }
            // docx4j: JAXB binds annotated classes through their fields
            models(annotatedWith("jakarta.xml.bind.annotation.XmlType")) { fields() }
            callable(
                publicFunctionsOf(annotatedWith("jakarta.xml.bind.annotation.XmlRegistry")),
                publicFunctionsOf(packages("jakarta.xml.bind.annotation")),
                publicFunctionsOf(classes("org.glassfish.jaxb.runtime.v2.ContextFactory")),
                functionsNamed("getInstance", on = classes("org.glassfish.jaxb.core.v2.model.nav.ReflectionNavigator")),
                functionsNamed("afterUnmarshal", "beforeMarshal", on = packages("org.docx4j")),
            )
            constructors(
                subtypesOf("jakarta.xml.bind.annotation.adapters.XmlAdapter"),
                annotatedWith("jakarta.xml.bind.annotation.XmlRegistry"),
                packages("org.glassfish.jaxb.runtime.v2.runtime.property"),
            )
        }
    }
}

graalvmNative {
    binaries.named("main") {
        resources.autodetect()
        buildArgs.addAll("-Ob", "-H:+AddAllCharsets")
    }
}
