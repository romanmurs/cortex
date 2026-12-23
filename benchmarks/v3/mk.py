"""Compile the unmodified or candidate Spring Kafka classes with minimal external APIs.

The probes run ordinary Java in a fresh directory, without Gradle, a broker or annotation
processors. Run only reviewed changes in a sandbox. A temporary directory is not a sandbox.
"""
from pathlib import Path
import subprocess
import tempfile


_ROOT = Path("spring-kafka/src/main/java/org/springframework/kafka")
_COMMON = {
    "org.jspecify.annotations.Nullable": """
        @java.lang.annotation.Target({java.lang.annotation.ElementType.TYPE_USE})
        public @interface Nullable {}
    """,
    "org.springframework.util.Assert": """
        public class Assert {
            public static void notNull(Object x, String msg) { isTrue(x != null, msg); }
            public static void noNullElements(Object[] xs, String msg) {
                for (Object x : xs) notNull(x, msg);
            }
            public static void isTrue(boolean ok, String msg) {
                if (!ok) throw new IllegalArgumentException(msg);
            }
            public static void hasText(String s, String msg) { isTrue(s != null && !s.isBlank(), msg); }
            public static void state(boolean ok, String msg) {
                if (!ok) throw new IllegalStateException(msg);
            }
        }
    """,
}
_CONSUMERS = {
    "org.apache.kafka.clients.consumer.Consumer": "public interface Consumer<K,V> {}",
    "org.apache.kafka.clients.consumer.ConsumerRecord": "public class ConsumerRecord<K,V> {}",
    "org.apache.kafka.clients.consumer.ConsumerRecords": "public class ConsumerRecords<K,V> {}",
}
_SERIALIZATION = {
    "org.apache.kafka.common.header.Headers": """
        public interface Headers { Headers add(String key, byte[] value); }
    """,
    "org.apache.kafka.common.serialization.Serializer": """
        import org.apache.kafka.common.header.Headers;
        public interface Serializer<T> {
            void configure(java.util.Map<String,?> c, boolean key);
            byte[] serialize(String t, T x);
            byte[] serialize(String t, Headers h, T x);
            default void close() {}
        }
    """,
    "org.apache.kafka.common.serialization.Deserializer": """
        import org.apache.kafka.common.header.Headers;
        public interface Deserializer<T> {
            void configure(java.util.Map<String,?> c, boolean key);
            T deserialize(String t, byte[] data);
            T deserialize(String t, Headers h, byte[] data);
            T deserialize(String t, Headers h, java.nio.ByteBuffer data);
            default void close() {}
        }
    """,
    "org.apache.kafka.common.serialization.Serde": """
        public interface Serde<T> {
            void configure(java.util.Map<String,?> c, boolean key);
            Serializer<T> serializer();
            Deserializer<T> deserializer();
            default void close() {}
        }
    """,
    "org.apache.kafka.common.utils.Utils": """
        public class Utils {
            public static byte[] toArray(java.nio.ByteBuffer input) {
                byte[] result = new byte[input.remaining()];
                input.duplicate().get(result);
                return result;
            }
        }
    """,
    "org.springframework.kafka.support.serializer.SerializationUtils": """
        import java.util.function.BiFunction;
        import org.apache.kafka.common.header.Headers;
        public class SerializationUtils {
            public static <P,T> BiFunction<P,Headers,T> propertyToMethodInvokingFunction(
                    String method, Class<P> type, ClassLoader loader) {
                throw new AssertionError("Replaced a supplied parser");
            }
        }
    """,
}

_LIFECYCLE = """
import java.util.*;
import org.apache.kafka.clients.consumer.*;
import org.springframework.kafka.listener.*;

class Probe {
    static final Consumer<String,String> consumer = new Consumer<>() {};
    static final List<String> calls = new ArrayList<>();
    static void event(String name, Consumer<?,?> c, Throwable failure) {
        if (c != consumer) throw new AssertionError("Consumer identity");
        calls.add(name);
        if (failure instanceof Error e) throw e;
        if (failure instanceof RuntimeException e) throw e;
    }
    static class Hook implements RecordInterceptor<String,String>, BatchInterceptor<String,String> {
        final String id;
        Throwable setup, clear;
        boolean skip;
        Hook(String name) { id = name; }
        public void setupThreadState(Consumer<?,?> c) { event("+" + id, c, setup); }
        public void clearThreadState(Consumer<?,?> c) { event("-" + id, c, clear); }
        public ConsumerRecord<String,String> intercept(ConsumerRecord<String,String> r, Consumer<String,String> c) {
            event("record" + id, c, null);
            return skip ? null : r;
        }
        public ConsumerRecords<String,String> intercept(ConsumerRecords<String,String> r, Consumer<String,String> c) {
            event("batch" + id, c, null);
            return skip ? null : r;
        }
    }
    static void order(String... expected) {
        if (!calls.equals(List.of(expected)))
            throw new AssertionError("Expected " + List.of(expected) + ", got " + calls);
        calls.clear();
    }
    static void suppressed(Throwable failure, List<Throwable> out) {
        for (Throwable other : failure.getSuppressed()) {
            out.add(other);
            suppressed(other, out);
        }
    }
    static void failure(Runnable action, Throwable primary, Throwable... others) {
        Throwable thrown = null;
        try { action.run(); } catch (Throwable ex) { thrown = ex; }
        if (thrown != primary) throw new AssertionError("Primary exception lost", thrown);
        var actual = new ArrayList<Throwable>();
        suppressed(thrown, actual);
        if (!actual.equals(List.of(others))) throw new AssertionError("Bad suppressed list " + actual);
    }
    static void helper() {
        var a = new Hook("a"); var b = new Hook("b"); var c = new Hook("c");
        var sequence = List.of(a,b,a,c);
        Iterable<Hook> items = sequence::iterator;
        ThreadStateProcessor.clearThreadStates(consumer, List.of());
        ThreadStateProcessor.clearThreadStates(consumer, items);
        order("-c","-a","-b","-a");
        c.clear = a.clear = new IllegalStateException("shared");
        b.clear = new AssertionError("later");
        failure(() -> ThreadStateProcessor.clearThreadStates(consumer, sequence), c.clear, b.clear);
        order("-c","-a","-b","-a");
    }
    static void chain(boolean batch) {
        var a = new Hook("a"); var b = new Hook("b"); var c = new Hook("c"); var d = new Hook("d");
        var records = new CompositeRecordInterceptor<String,String>(a,b,c);
        var batches = new CompositeBatchInterceptor<String,String>(a,b,c);
        records.addRecordInterceptor(d);
        batches.addBatchInterceptor(d);
        ThreadStateProcessor chain = batch ? batches : records;
        chain.setupThreadState(consumer);
        chain.clearThreadState(consumer);
        order("+a","+b","+c","+d","-d","-c","-b","-a");
        b.skip = true;
        Object result = batch ? batches.intercept(new ConsumerRecords<>(), consumer)
                              : records.intercept(new ConsumerRecord<>(), consumer);
        if (result != null) throw new AssertionError("Skipped record propagated");
        order(batch ? "batcha" : "recorda", batch ? "batchb" : "recordb");

        a.clear = new IllegalStateException("a");
        b.clear = new AssertionError("b");
        c.clear = new IllegalArgumentException("c");
        chain.setupThreadState(consumer);
        failure(() -> chain.clearThreadState(consumer), c.clear, b.clear, a.clear);
        order("+a","+b","+c","+d","-d","-c","-b","-a");

        a.clear = new IllegalArgumentException("a");
        b.clear = new AssertionError("b");
        c.setup = new IllegalStateException("c");
        failure(() -> chain.setupThreadState(consumer), c.setup, b.clear, a.clear);
        order("+a","+b","+c","-b","-a");
        a.setup = new AssertionError("first");
        failure(() -> chain.setupThreadState(consumer), a.setup);
        order("+a");
    }
    public static void main(String[] args) {
        helper();
        chain(false);
        chain(true);
        System.out.println("PASS");
    }
}
"""

_CHARSET = """
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.*;
import org.apache.kafka.common.header.Headers;
import org.springframework.kafka.support.serializer.*;

class Probe {
    static final String COMMON = "spring.message.charset";
    static final String KEY = "spring.message.key.charset";
    static final String VALUE = "spring.message.value.charset";
    static final String TEXT = "Июль 漢";
    static final class TestHeaders implements Headers {
        String key;
        public Headers add(String k, byte[] data) { key = k; return this; }
    }
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static void invalid(Runnable configure) {
        try { configure.run(); }
        catch (IllegalArgumentException ex) { return; }
        throw new AssertionError("Expected IllegalArgumentException");
    }
    static void constants(Class<?> type) throws Exception {
        for (var entry : Map.of("CHARSET", COMMON, "KEY_CHARSET", KEY, "VALUE_CHARSET", VALUE).entrySet()) {
            var field = type.getField(entry.getKey());
            check(java.lang.reflect.Modifier.isFinal(field.getModifiers()) && field.getType() == String.class
                    && entry.getValue().equals(field.get(null)), type + "." + field.getName());
        }
    }
    static void pair(ToStringSerializer<String> writer, ParseStringDeserializer<String> reader, Charset expected) {
        check(expected.equals(writer.getCharset()), "Writer should use " + expected);
        check(expected.equals(reader.getCharset()), "Reader should use " + expected);
        byte[] bytes = TEXT.getBytes(expected);
        check(Arrays.equals(writer.serialize("topic", TEXT), bytes), "Serialized bytes");
        check(TEXT.equals(reader.deserialize("topic", bytes)), "Decoded value");
    }
    public static void main(String[] args) throws Exception {
        constants(ToStringSerializer.class);
        constants(ParseStringDeserializer.class);
        var writer = new ToStringSerializer<String>();
        var headers = new TestHeaders();
        var reader = new ParseStringDeserializer<String>((value, h) -> {
            check(h == null || h == headers, "Unexpected headers");
            if (value == null) return "tombstone";
            return h == null ? value : "header:" + value;
        });
        var serde = new ToFromStringSerde<>(writer, reader);
        pair(writer, reader, UTF_8);
        serde.setCharset(UTF_16BE);
        invalid(() -> serde.setCharset(null));
        pair(writer, reader, UTF_16BE);
        writer.configure(Map.of(VALUE, 77), true);
        reader.configure(Map.of(VALUE, 77), true);
        pair(writer, reader, UTF_16BE);
        writer.configure(Map.of(COMMON, "UTF-16LE"), false);
        reader.configure(Map.of(COMMON, "UTF-16LE"), false);
        pair(writer, reader, UTF_16LE);

        var config = Map.of(COMMON, "invalid!", KEY, UTF_16BE, VALUE, "utf-8");
        writer.configure(config, true);
        reader.configure(config, true);
        pair(writer, reader, UTF_16BE);
        writer.configure(config, false);
        reader.configure(config, false);
        pair(writer, reader, UTF_8);

        serde.configure(Map.of(COMMON, UTF_8, KEY, "UTF-16LE"), true);
        pair(writer, reader, UTF_16LE);
        byte[] bytes = TEXT.getBytes(UTF_16LE);
        check(Arrays.equals(serde.serializer().serialize("topic", headers, TEXT), bytes), "Header overload");
        check(ToStringSerializer.KEY_TYPE.equals(headers.key), "Type header lost");
        check(("header:" + TEXT).equals(reader.deserialize("topic", headers, bytes)), "Parser lost headers");
        ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length + 3);
        direct.position(2).put(bytes).flip().position(2);
        check(("header:" + TEXT).equals(reader.deserialize("topic", headers, direct)), "Direct ByteBuffer");
        check(writer.serialize("topic", null) == null, "Tombstone serialized");
        check("tombstone".equals(reader.deserialize("topic", (byte[])null)), "Tombstone parser bypassed");
        serde.configure(Map.of(COMMON, UTF_8, VALUE, UTF_16BE, ToStringSerializer.ADD_TYPE_INFO_HEADERS, false), false);
        pair(writer, reader, UTF_16BE);
        check(!writer.isAddTypeInfo(), "Type header setting ignored");
        for (Object bad : new Object[] {null, "", "not-a-real-charset", 7}) {
            var props = new HashMap<String,Object>();
            props.put(COMMON, UTF_8);
            props.put(VALUE, bad);
            invalid(() -> writer.configure(props, false));
            invalid(() -> reader.configure(props, false));
            pair(writer, reader, UTF_16BE);
        }
        System.out.println("PASS");
    }
}
"""


def check(task_id: str, root: Path) -> tuple[bool, str]:
    """The runner checks the edited paths separately. Compile actual source units without rewriting."""
    if task_id == "mk1":
        directory = "listener"
        names = ("ThreadStateProcessor", "RecordInterceptor", "BatchInterceptor",
                 "CompositeRecordInterceptor", "CompositeBatchInterceptor")
        stubs, probe = _CONSUMERS, _LIFECYCLE
    elif task_id == "mk2":
        directory = "support/serializer"
        names = ("ToStringSerializer", "ParseStringDeserializer", "ToFromStringSerde")
        stubs, probe = _SERIALIZATION, _CHARSET
    else:
        return False, "Unknown Spring Kafka task"
    try:
        with tempfile.TemporaryDirectory(prefix="cortex-mk-") as tmp:
            cwd = Path(tmp)
            for name in names:
                file = name + ".java"
                (cwd / file).write_bytes((Path(root) / _ROOT / directory / file).read_bytes())
            for key, body in {**_COMMON, **stubs}.items():
                package, name = key.rsplit(".", 1)
                (cwd / (name + ".java")).write_text(f"package {package};\n{body}", encoding="utf-8")
            (cwd / "Probe.java").write_text(probe, encoding="utf-8")
            (cwd / "classes").mkdir()
            sources = sorted(f.name for f in cwd.glob("*.java"))
            for command in [
                ["javac", "-proc:none", "-encoding", "UTF-8", "-classpath", "classes", "-d", "classes", *sources],
                ["java", "-Xmx64m", "-classpath", "classes", "Probe"],
            ]:
                result = subprocess.run(command, cwd=cwd, capture_output=True, timeout=15,
                                        encoding="utf-8", errors="replace")
                if result.returncode:
                    return False, (result.stderr or result.stdout or f"{command[0]} failed").strip()[:650]
            if "PASS" not in result.stdout.splitlines():
                return False, "Probe did not complete"
            return True, "Spring Kafka behavioral probe passed"
    except (OSError, ValueError, subprocess.TimeoutExpired) as exc:
        return False, str(exc)[:650]
