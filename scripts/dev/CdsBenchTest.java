import java.nio.file.*;
import java.util.List;

public class CdsBenchTest {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("cds-bench-test");
        Path flags = dir.resolve("flags");
        Files.writeString(flags, "  # comment\n\n-Xms64m # heap\n-Xmx128m\n");
        if (!CdsBench.readFlags(flags).equals(List.of("-Xms64m", "-Xmx128m"))) throw new AssertionError("flags");
        Path logs = CdsBench.applicationLog(dir);
        if (!logs.equals(dir.resolve("data/unidrive"))) throw new AssertionError("log directory");
        if (CdsBench.ready(logs)) throw new AssertionError("missing log directory");
        // the old signature handed ready() the log file; a regular file is not a log directory
        Path file = Files.createTempFile("cds-bench-test", "log");
        if (CdsBench.ready(file)) throw new AssertionError("regular file is not a log directory");
        Files.createDirectories(logs);
        Path profileLog = logs.resolve("unidrive-bench.log");
        Files.writeString(profileLog, "daemon ready, pid 1\n");
        if (CdsBench.ready(logs)) throw new AssertionError("no marker yet");
        // the shared request log shares the directory but never owns the startup lines
        Files.writeString(logs.resolve("requests.2026-12-08.log"), "INFO IPC: transport pool size=2\n");
        if (CdsBench.ready(logs)) throw new AssertionError("request log must not count");
        // since #897 the daemon leaves the dated file for unidrive-<profile>.log; the marker lands there
        Files.writeString(profileLog, "INFO IPC: transport pool size=2\n");
        if (!CdsBench.ready(logs)) throw new AssertionError("per-profile log readiness");
    }
}
