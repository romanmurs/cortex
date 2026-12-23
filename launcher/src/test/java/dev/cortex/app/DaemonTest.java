package dev.cortex.app;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

@EnabledOnOs({OS.LINUX, OS.MAC})
class DaemonTest {
    private static final String INIT = "{\"jsonrpc\":\"2.0\",\"method\":\"initialize\",\"id\":1}\n";
    private static final String RESOLVE =
            "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"id\":2,\"params\":{\"name\":\"resolve_task\",\"arguments\":{\"task\":\"A.go\"}}}\n";

    private String run(Path root, String command) {
        var bytes = new ByteArrayOutputStream();
        assertEquals(
                0,
                Main.run(
                        new String[] {
                            command,
                            "--root",
                            root.toString(),
                            "--home",
                            root.resolve("cache").toString(),
                            "--lexical",
                            "--format",
                            "json"
                        },
                        InputStream.nullInputStream(),
                        new PrintStream(bytes)));
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private String query(Path socket, String message) throws IOException {
        var bytes = new ByteArrayOutputStream();
        Daemon.connect(
                socket,
                new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(bytes));
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    @Timeout(25)
    void daemonReusesWorkspaceButNotConnectionsOrStaleCode() throws Exception {
        Path dir =
                Files.createTempDirectory(
                        Path.of("/tmp"),
                        "cxd",
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        var socket = dir.resolve("s");
        var file = dir.resolve("src/main/java/A.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "class A { int go(){return 1;} }");
        run(dir, "index");
        var worker =
                Thread.ofPlatform()
                        .daemon()
                        .start(
                                () ->
                                        Main.run(
                                                new String[] {
                                                    "daemon",
                                                    "--socket",
                                                    socket.toString(),
                                                    "--root",
                                                    dir.toString(),
                                                    "--home",
                                                    dir.resolve("cache").toString(),
                                                    "--lexical"
                                                },
                                                InputStream.nullInputStream(),
                                                System.out));
        try {
            for (int i = 0; i < 200 && Files.notExists(socket) && worker.isAlive(); i++)
                Thread.sleep(20);
            assertTrue(Files.exists(socket));
            var first = query(socket, INIT + RESOLVE);
            assertTrue(first.contains("return 1;"), first);
            assertTrue(query(socket, RESOLVE).contains("Initialize first"));
            Files.writeString(file, "class A { int go(){return 2;} }");
            assertTrue(query(socket, INIT + RESOLVE).contains("STALE_INDEX"));
            run(dir, "index");
            var second = query(socket, INIT + RESOLVE);
            assertTrue(second.contains("return 2;"));
            assertFalse(second.contains("return 1;"));
            var clients = new ArrayList<java.nio.channels.SocketChannel>();
            try {
                for (int i = 0; i < 16; i++)
                    clients.add(
                            java.nio.channels.SocketChannel.open(
                                    java.net.UnixDomainSocketAddress.of(socket)));
                try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var waiting = pool.submit(() -> query(socket, INIT + RESOLVE));
                    try {
                        assertThrows(
                                java.util.concurrent.TimeoutException.class,
                                () -> waiting.get(200, java.util.concurrent.TimeUnit.MILLISECONDS));
                    } finally {
                        clients.getFirst().close();
                    }
                    assertTrue(
                            waiting.get(5, java.util.concurrent.TimeUnit.SECONDS)
                                    .contains("return 2;"));
                }
            } finally {
                for (var channel : clients) channel.close();
            }
        } finally {
            worker.interrupt();
            worker.join(3000);
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(path);
            }
        }
        assertFalse(worker.isAlive());
    }
}
