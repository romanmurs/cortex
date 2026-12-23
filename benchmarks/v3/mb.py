"""Isolated API and behavior probes for the Spring Batch snapshots.

Run reviewed candidates inside a sandbox. The harness compiles the entire three-file
change, plus real adjacent stream interfaces for mb2. Stubbed imports are limited to
small utility APIs, nullability metadata and a type referenced by Javadoc. The probes
do not launch a Spring context. Concurrency checks coordinate competing operations
across a finite observation window and cannot prove all possible interleavings.
"""

import json
from pathlib import Path
import subprocess
import tempfile


_FILES = {t["id"]: t["files"] for t in json.loads(
    Path(__file__).with_name("mb.json").read_text(encoding="utf-8")
)}
_STUBS = {
    "Nullable.java": """
        package org.jspecify.annotations;
        import java.lang.annotation.*;
        @Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})
        public @interface Nullable {}
    """,
    "JobInstance.java": """
        package org.springframework.batch.core.job;
        public class JobInstance {}
    """,
    "StringUtils.java": """
        package org.springframework.util;
        public class StringUtils {
            public static boolean hasText(String s) { return s != null && !s.isBlank(); }
            public static boolean hasLength(String s) { return s != null && !s.isEmpty(); }
        }
    """,
    "Assert.java": """
        package org.springframework.util;
        import java.util.function.Supplier;
        public class Assert {
            public static void isTrue(boolean test, String message) {
                if (!test) throw new IllegalArgumentException(message);
            }
            public static void isTrue(boolean test, Supplier<String> message) {
                if (!test) throw new IllegalArgumentException(message.get());
            }
            public static void notNull(Object value, String message) { isTrue(value != null, message); }
            public static void notNull(Object value, Supplier<String> message) { isTrue(value != null, message); }
            public static void isNull(Object value, String message) { isTrue(value == null, message); }
            public static void isNull(Object value, Supplier<String> message) { isTrue(value == null, message); }
            public static void hasText(String s, String message) { isTrue(StringUtils.hasText(s), message); }
            public static void hasText(String s, Supplier<String> message) { isTrue(StringUtils.hasText(s), message); }
            public static void hasLength(String s, String message) { isTrue(StringUtils.hasLength(s), message); }
        }
    """,
}

_RENAME = r"""
import org.springframework.batch.core.job.parameters.*;

public class Probe {
    static void require(boolean value, String hint) {
        if (!value) throw new AssertionError(hint);
    }
    static void invalid(Runnable f) {
        try { f.run(); }
        catch (IllegalArgumentException right) { return; }
        throw new AssertionError("Expected IllegalArgumentException");
    }
    static void verify(JobParameters params, String key) {
        require(params.parameters().size() == 2, "cardinality changed");
        require("admin".equals(params.getString("owner")), "unrelated parameter lost");
        require(params.getIdentifyingParameters().size() == 1
                && params.getParameter("owner").identifying(), "incorrect identifying parameters");
        var p = params.getParameter(key);
        require(p != null && p.name().equals(key), "missing " + key);
        require(p.type() == Long.class && p.value().equals(42L) && !p.identifying(), "metadata changed");
    }
    public static void main(String[] args) {
        var source = new JobParameter<>("window", 42L, Long.class, false);
        JobParameter<Long> copy = source.withName("period");
        require(copy.type() == Long.class && copy.value() == 42L && !copy.identifying()
                && "period".equals(copy.name()) && "window".equals(source.name()), "individual rename");
        var builder = new JobParametersBuilder().addJobParameter(source).addString("owner", "admin");
        JobParameters before = builder.toJobParameters();
        for (String invalidName : new String[]{null, "", " \t "}) {
            invalid(() -> source.withName(invalidName));
            invalid(() -> before.renameParameter(invalidName, "valid"));
            invalid(() -> before.renameParameter("missing", invalidName));
            invalid(() -> builder.renameParameter(invalidName, "valid"));
            invalid(() -> builder.renameParameter("window", invalidName));
        }
        invalid(() -> before.renameParameter("window", "owner"));
        invalid(() -> builder.renameParameter("window", "owner"));
        verify(builder.toJobParameters(), "window");
        verify(before.renameParameter("absent", "owner"), "window");
        verify(before.renameParameter("window", "window"), "window");
        require(builder.renameParameter("WINDOW", "owner") == builder, "wrong case or fluent return");
        require(builder.renameParameter("window", "window") == builder, "same-name return");
        verify(builder.toJobParameters(), "window");
        JobParameters renamed = before.renameParameter("window", "WINDOW");
        verify(renamed, "WINDOW");
        require(renamed.getParameter("window") == null, "old key still present");
        require(builder.renameParameter("window", "period") == builder, "builder must return itself");
        verify(builder.toJobParameters(), "period");
        verify(before, "window");
        var shifted = builder.toJobParameters().renameParameter("owner", "partner");
        require(shifted.getParameter("partner").identifying()
                && "admin".equals(shifted.getString("partner")), "lost identifying string");
        builder.addString("period", "replacement");
        require("replacement".equals(builder.toJobParameters().getString("period")), "replacement broken");
        verify(renamed, "WINDOW");
        System.out.println("PASS");
    }
}
"""

_BATCH = r"""
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.springframework.batch.infrastructure.item.*;
import org.springframework.batch.infrastructure.item.support.*;

public class Probe {
    static void require(boolean value, String hint) {
        if (!value) throw new AssertionError(hint);
    }
    static void defaults() throws Exception {
        var count = new AtomicInteger();
        Integer[] input = {7, 9, 3, null, null};
        ItemReader<Integer> reader = () -> input[count.getAndIncrement()];
        for (int bad : new int[]{0, -3}) {
            try { reader.readBatch(bad); throw new AssertionError("invalid batch size accepted"); }
            catch (IllegalArgumentException expected) {}
        }
        require(count.get() == 0, "invalid limit consumed data");
        require(List.of(7, 9).equals(reader.readBatch(2)) && count.get() == 2, "read ahead or wrong order");
        require(List.of(3).equals(reader.readBatch(3)) && count.get() == 4, "incomplete final batch");
        require(List.of().equals(reader.readBatch(3)) && count.get() == 5, "empty batch");
        var cause = new Exception("failure during partial read");
        ItemReader<Integer> broken = () -> {
            if (count.incrementAndGet() == 6) return 7;
            throw cause;
        };
        try { broken.readBatch(2); throw new AssertionError("partial failure swallowed"); }
        catch (Exception e) { require(e == cause, "partial failure changed"); }
    }

    static class Source implements ItemStreamReader<Integer> {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger batches = new AtomicInteger();
        final AtomicInteger singles = new AtomicInteger();
        final AtomicInteger updates = new AtomicInteger();
        final Exception cause = new Exception("deliberate delegate failure");
        boolean pause;
        public Integer read() { singles.incrementAndGet(); return 17; }
        public List<Integer> readBatch(int n) throws Exception {
            int invocation = batches.incrementAndGet();
            if (pause && invocation == 1) {
                entered.countDown();
                require(release.await(4, TimeUnit.SECONDS), "blocked delegate timed out");
            }
            if (n == 8) throw cause;
            return List.of(100 + n);
        }
        public void update(ExecutionContext context) { updates.incrementAndGet(); }
    }

    static ItemReader<Integer> wrap(Source s, boolean stream) {
        return stream ? new SynchronizedItemStreamReader<>(s) : new SynchronizedItemReader<>(s);
    }

    static <T> FutureTask<T> async(Callable<T> call) {
        var work = new FutureTask<T>(call);
        var thread = new Thread(work);
        thread.setDaemon(true);
        thread.start();
        return work;
    }

    static void delegation(boolean stream) throws Exception {
        var s = new Source();
        var wrapper = wrap(s, stream);
        require(List.of(104).equals(wrapper.readBatch(4)), "delegate batch override ignored");
        require(s.batches.get() == 1 && s.singles.get() == 0, "unexpected calls to delegate");
        try { wrapper.readBatch(8); throw new AssertionError("batch exception swallowed"); }
        catch (Exception e) { require(e == s.cause, "wrong delegate exception"); }
        require(async(() -> wrapper.read()).get(2, TimeUnit.SECONDS) == 17, "reader unavailable after failure");
        if (stream) {
            var next = new Source();
            ((SynchronizedItemStreamReader<Integer>) wrapper).setDelegate(next);
            require(List.of(103).equals(wrapper.readBatch(3)) && next.batches.get() == 1, "stale delegate");
        }
    }

    static void exclusion(boolean stream) throws Exception {
        var s = new Source();
        s.pause = true;
        var wrapper = wrap(s, stream);
        var first = async(() -> wrapper.readBatch(2));
        require(s.entered.await(2, TimeUnit.SECONDS), "no batch entry");
        var ready = new CountDownLatch(stream ? 3 : 2);
        var second = async(() -> { ready.countDown(); return wrapper.readBatch(3); });
        var single = async(() -> { ready.countDown(); return wrapper.read(); });
        var update = stream ? async(() -> {
            ready.countDown();
            ((ItemStream) wrapper).update(new ExecutionContext());
            return true;
        }) : null;
        try {
            require(ready.await(2, TimeUnit.SECONDS), "competition not scheduled");
            Thread.sleep(150);
            require(s.batches.get() == 1 && s.singles.get() == 0 && s.updates.get() == 0,
                    "delegate entered during active batch");
        } finally {
            s.release.countDown();
        }
        require(first.get(2, TimeUnit.SECONDS).equals(List.of(102)), "first batch lost");
        require(second.get(2, TimeUnit.SECONDS).equals(List.of(103)), "second batch lost");
        require(single.get(2, TimeUnit.SECONDS) == 17, "single read lost");
        if (stream) require(update.get(2, TimeUnit.SECONDS) && s.updates.get() == 1, "update lost");
        require(s.batches.get() == 2 && s.singles.get() == 1, "incorrect delegate calls");
    }

    public static void main(String[] args) throws Exception {
        defaults();
        for (boolean stream : new boolean[]{false, true}) {
            delegation(stream);
            exclusion(stream);
        }
        System.out.println("PASS");
    }
}
"""


def check(task_id: str, root: Path) -> tuple[bool, str]:
    targets = [Path(root) / name for name in _FILES[task_id]]
    if task_id == "mb2":
        package = targets[0].parent
        targets += [package / f"{name}.java" for name in
                    ("ItemStreamReader", "ItemStream", "ItemStreamException", "ExecutionContext")]
    try:
        with tempfile.TemporaryDirectory(prefix="cortex-batch-") as directory:
            tmp = Path(directory)
            for path in targets:
                (tmp / path.name).write_bytes(path.read_bytes())
            for name, body in _STUBS.items():
                (tmp / name).write_text(body, encoding="utf-8")
            (tmp / "Probe.java").write_text(_RENAME if task_id == "mb1" else _BATCH, encoding="utf-8")
            files = sorted(path.name for path in tmp.glob("*.java"))
            for cmd in [
                ["javac", "-proc:none", "-encoding", "UTF-8", "-classpath", ".", "-sourcepath", "none", "-d", ".", *files],
                ["java", "-Xmx64m", "-classpath", ".", "Probe"],
            ]:
                result = subprocess.run(cmd, cwd=tmp, capture_output=True, timeout=10,
                                        encoding="utf-8", errors="replace")
                if result.returncode:
                    return False, (result.stderr or result.stdout or f"{cmd[0]} failed").strip()[:700]
            if result.stdout.strip() != "PASS":
                return False, "Probe did not complete"
            return True, "Validated rename semantics" if task_id == "mb1" else "Validated batch reads and exclusion"
    except (OSError, ValueError, subprocess.TimeoutExpired) as exc:
        return False, str(exc)[:500]
