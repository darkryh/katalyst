package io.github.darkryh.katalyst.aotchecks;

import java.lang.annotation.*;
import java.util.List;
import java.util.Map;

public class RuleJava {
    @Retention(RetentionPolicy.CLASS)
    public @interface Mark {}

    @Mark public record Box<T>(List<T> items, Map<String, ? extends T[]> map) {}
    public record Leaf(String label) {}
    public static class Bean<T extends Comparable<T>> {
        @Mark private T id;
        public T getId() { return id; }
        public void setId(T id) { this.id = id; }
        public boolean isLive() { return true; }
        public static void setWrong(String ignored) {}
        public int setBad(int ignored) { return 1; }
    }
    public static class Root extends Bean<String> {
        private Root() {}
        public Box<Leaf> getValues() { return null; }
    }
    public interface Service {
        @Mark default Box<Leaf> handle(Bean<?> bean) { return null; }
    }
    public interface Left extends Service {}
    public interface Right extends Service {}
    public static class Child implements Left, Right {}
    public static class Replacement extends Child {
        @Override public Box<Leaf> handle(Bean<?> bean) { return null; }
        public static Leaf factory() { return null; }
    }
    public sealed interface Choice permits A, B {}
    public record A(int x) implements Choice {}
    public record B(Leaf leaf) implements Choice {}
    public @interface OnField {}
    public static class Registry {
        static final Registry FACTORY = new Registry();
        static final int OTHER = 1;
        void afterLoad(Leaf leaf) {}
        void beforeLoad() {}
    }
    public static class Marked { @OnField int value; }
    public static final class Immutable {
        private final Leaf leaf;
        public Immutable(Leaf leaf) { this.leaf = leaf; }
    }
    public static class Host {
        static { if (Boolean.parseBoolean("true")) throw new AssertionError("class initialized"); }
        @Mark protected static Box<Leaf> hidden() { return null; }
        @Mark private void internal() {}
        private void helper() {}
    }
}
