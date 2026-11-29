package io.github.mamir1998.commerceflow.e2e;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** A service jar running as a separate JVM on a free loopback port, logging to a file. */
final class ServiceProcess implements AutoCloseable {

  static final Path REPO = Path.of("..").toAbsolutePath().normalize();
  private static final String VERSION = "0.1.0-SNAPSHOT";
  private static final Path LOGS = Path.of("target", "e2e-logs");

  final String name;
  final int port;
  private final int probePort;
  private final Process process;

  private ServiceProcess(String name, int port, int probePort, Process process) {
    this.name = name;
    this.port = port;
    this.probePort = probePort;
    this.process = process;
  }

  /** Reserves a port; call before {@link #launch} when other services need the address early. */
  static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  static ServiceProcess launch(String name, String module, int port, Map<String, String> env)
      throws IOException {
    Path jar =
        REPO.resolve("services")
            .resolve(module)
            .resolve("target")
            .resolve(module + "-" + VERSION + ".jar");
    if (!Files.exists(jar)) {
      throw new IllegalStateException("Build the services first (./mvnw package): missing " + jar);
    }
    Files.createDirectories(LOGS);
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    ProcessBuilder pb =
        new ProcessBuilder(java.toString(), "-Xmx256m", "-XX:+UseSerialGC", "-jar", jar.toString());
    pb.environment().putAll(env);
    pb.environment().put("SERVER_PORT", Integer.toString(port));
    pb.redirectErrorStream(true);
    pb.redirectOutput(LOGS.resolve(name + ".log").toFile());
    // A process with its actuator on a separate management port (the gateway) is probed there.
    int probePort = Integer.parseInt(env.getOrDefault("MANAGEMENT_PORT", Integer.toString(port)));
    return new ServiceProcess(name, port, probePort, pb.start());
  }

  boolean isAlive() {
    return process.isAlive();
  }

  /** Immediate termination (no shutdown hooks), then wait until the process is gone. */
  void kill() {
    process.destroyForcibly();
    try {
      if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
        throw new IllegalStateException(name + " did not terminate");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  String base() {
    return "http://127.0.0.1:" + port;
  }

  void awaitReady() throws InterruptedException {
    HttpClient http = HttpClient.newHttpClient();
    long deadline = System.nanoTime() + Duration.ofSeconds(180).toNanos(); // slow or busy machines
    while (System.nanoTime() < deadline) {
      if (!process.isAlive()) {
        throw new IllegalStateException(name + " exited; see target/e2e-logs/" + name + ".log");
      }
      try {
        HttpResponse<String> r =
            http.send(
                HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + probePort + "/actuator/health/readiness"))
                    .timeout(Duration.ofSeconds(5))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 200) {
          return;
        }
      } catch (IOException notYet) {
        // not listening yet
      }
      Thread.sleep(500);
    }
    throw new IllegalStateException(
        name + " not ready in time; see target/e2e-logs/" + name + ".log");
  }

  @Override
  public void close() {
    process.destroy();
    try {
      if (!process.waitFor(20, TimeUnit.SECONDS)) {
        process.destroyForcibly();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
    }
  }
}
