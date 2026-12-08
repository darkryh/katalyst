package io.github.darkryh.katalyst.aot.javafixtures;

public class JavaMulti {
    public final String which;
    public JavaMulti(JavaDep a, JavaDep b) { which = "two"; }
    public JavaMulti(JavaDep a) { which = "one-a"; }
    public JavaMulti(String s) { which = "one-s"; }
}
