package com.fudan.csp.dnotify;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.*;

/** Test-only loopback SMTP sink; never connects to an external mail system. */
final class TestSmtpServer implements AutoCloseable {
    final ServerSocket server;
    final ExecutorService workers = Executors.newCachedThreadPool();
    final List<String> recipients = new CopyOnWriteArrayList<>();
    final List<String> messages = new CopyOnWriteArrayList<>();
    volatile boolean reject;
    volatile Runnable onData = () -> { };
    TestSmtpServer() {
        try {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            workers.submit(() -> {
                while (!server.isClosed()) {
                    try { Socket socket = server.accept(); workers.submit(() -> receive(socket)); }
                    catch (IOException e) { if (!server.isClosed()) throw new IllegalStateException(e); }
                }
            });
        } catch (IOException e) { throw new IllegalStateException(e); }
    }
    int port() { return server.getLocalPort(); }
    private void receive(Socket socket) {
        try (socket;
             var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             var writer = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true)) {
            socket.setSoTimeout(5000);
            reply(writer, "220 localhost test SMTP");
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("EHLO") || line.startsWith("HELO")) reply(writer, "250 localhost");
                else if (line.startsWith("MAIL FROM")) reply(writer, "250 sender accepted");
                else if (line.startsWith("RCPT TO")) { recipients.add(line); reply(writer, "250 recipient accepted"); }
                else if (line.equals("DATA")) {
                    if (reject) { reply(writer, "451 test transport unavailable"); continue; }
                    reply(writer, "354 send data");
                    StringBuilder data = new StringBuilder();
                    while ((line = reader.readLine()) != null && !line.equals(".")) data.append(line).append("\r\n");
                    onData.run();
                    messages.add(data.toString());
                    reply(writer, "250 queued locally");
                } else if (line.equals("QUIT")) { reply(writer, "221 bye"); break; }
                else reply(writer, "250 ok");
            }
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    private void reply(PrintWriter writer, String line) { writer.print(line + "\r\n"); writer.flush(); }
    @Override public void close() throws IOException { server.close(); workers.shutdownNow(); }
}
