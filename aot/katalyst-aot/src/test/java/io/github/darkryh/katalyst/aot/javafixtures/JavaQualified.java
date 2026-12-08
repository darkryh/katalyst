package io.github.darkryh.katalyst.aot.javafixtures;

import io.github.darkryh.katalyst.di.injection.InjectNamed;

public class JavaQualified {
    public final JavaDep dep;
    public JavaQualified(@InjectNamed("primary") JavaDep dep) { this.dep = dep; }
}
