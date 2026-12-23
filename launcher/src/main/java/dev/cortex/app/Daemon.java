package dev.cortex.app;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.concurrent.Semaphore;

/** Per-workspace Unix socket. Each connection owns a separate MCP conversation. */
final class Daemon {
    private Daemon() {}

    private static Path endpoint(Path file) throws IOException {
        var absolute = file.toAbsolutePath().normalize();
        if (absolute.getParent() == null) throw Tools.invalid("Expected a socket file.");
        Path parent = absolute.getParent().toRealPath();
        var attrs =
                Files.readAttributes(parent, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        var me =
                parent.getFileSystem()
                        .getUserPrincipalLookupService()
                        .lookupPrincipalByName(System.getProperty("user.name"));
        if (!attrs.isDirectory()
                || !attrs.owner().equals(me)
                || !attrs.permissions().equals(PosixFilePermissions.fromString("rwx------")))
            throw Tools.invalid("Use a socket directory owned by you with permissions 0700.");
        Path path = parent.resolve(absolute.getFileName());
        if (Files.isSymbolicLink(path)) throw Tools.invalid("Socket must not be a symlink.");
        return path;
    }

    private static void remove(Path path, Object key) {
        try {
            if (key != null
                    && key.equals(
                            Files.readAttributes(
                                            path,
                                            BasicFileAttributes.class,
                                            LinkOption.NOFOLLOW_LINKS)
                                    .fileKey())) Files.deleteIfExists(path);
        } catch (IOException ignored) {
            /* Already removed or replaced. */
        }
    }

    static void listen(Path file, Cortex cortex) throws IOException {
        Path path = endpoint(file);
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(path));
            Object key = Files.readAttributes(path, BasicFileAttributes.class).fileKey();
            Thread cleanup = new Thread(() -> remove(path, key));
            Runtime.getRuntime().addShutdownHook(cleanup);
            try {
                var slots = new Semaphore(16);
                while (server.isOpen()) {
                    // Leave excess connections in the socket backlog instead of dropping a
                    // client that is still waiting for its initialization response.
                    try {
                        slots.acquire();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    var client = server.accept();
                    Thread.startVirtualThread(
                            () -> {
                                try (client;
                                        var out =
                                                new PrintStream(
                                                        Channels.newOutputStream(client),
                                                        true,
                                                        java.nio.charset.StandardCharsets.UTF_8)) {
                                    new Mcp(cortex).serve(Channels.newInputStream(client), out);
                                } catch (IOException ignored) {
                                    /* Client disconnected. */
                                } finally {
                                    slots.release();
                                }
                            });
                }
            } finally {
                remove(path, key);
                try {
                    Runtime.getRuntime().removeShutdownHook(cleanup);
                } catch (IllegalStateException ignored) {
                    /* VM shutdown in progress. */
                }
            }
        }
    }

    static void connect(Path file, InputStream in, PrintStream out) throws IOException {
        try (var socket = SocketChannel.open(UnixDomainSocketAddress.of(endpoint(file)))) {
            // Read and write the socket concurrently. Half-close at stdin EOF to drain replies.
            Thread.startVirtualThread(
                    () -> {
                        byte[] bytes = new byte[8192];
                        try {
                            for (int count; (count = in.read(bytes)) != -1; ) {
                                ByteBuffer chunk = ByteBuffer.wrap(bytes, 0, count);
                                while (chunk.hasRemaining()) socket.write(chunk);
                            }
                            socket.shutdownOutput();
                        } catch (IOException e) {
                            try {
                                socket.close();
                            } catch (IOException ignored) {
                            }
                        }
                    });
            var buffer = ByteBuffer.allocate(8192);
            while (socket.read(buffer) != -1) {
                out.write(buffer.array(), 0, buffer.position());
                out.flush();
                if (out.checkError()) break;
                buffer.clear();
            }
        }
    }
}
