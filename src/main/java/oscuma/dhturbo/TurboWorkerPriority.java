package oscuma.dhturbo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/** Best-effort native priority adjustment, inherited from the verified v0.2.7 binary. */
final class TurboWorkerPriority {
    private static final boolean LINUX = System.getProperty("os.name").equalsIgnoreCase("Linux");
    private static final Path THREAD = Path.of("/proc/thread-self");
    private static final AtomicBoolean WARNED = new AtomicBoolean();

    private TurboWorkerPriority() {}

    static void lowerNativePriority() {
        if (!LINUX || Thread.currentThread().isInterrupted()) return;
        Process renice = null;
        try {
            int current = nice(THREAD.resolve("stat"));
            int target = Math.min(19, nice(Path.of("/proc/self/stat")) + 4);
            if (current >= target) return;
            int tid = Integer.parseInt(Files.readSymbolicLink(THREAD).getFileName().toString());
            Path command = Path.of("/usr/bin/renice");
            if (!Files.isExecutable(command)) command = Path.of("/bin/renice");
            ProcessBuilder builder = new ProcessBuilder(command.toString(), "-n", Integer.toString(target),
                    "-p", Integer.toString(tid)).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().remove("POSIXLY_CORRECT");
            renice = builder.start();
            if (!renice.waitFor(1, TimeUnit.SECONDS) || renice.exitValue() != 0
                    || nice(THREAD.resolve("stat")) < target) warnUnavailable();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalArgumentException | SecurityException failure) {
            warnUnavailable();
        } finally {
            if (renice != null && renice.isAlive()) renice.destroyForcibly();
        }
    }

    private static int nice(Path statFile) throws IOException {
        String stat = Files.readString(statFile);
        String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
        if (fields.length <= 16) throw new IOException("Missing Linux nice value");
        return Integer.parseInt(fields[16]);
    }

    private static void warnUnavailable() {
        if (WARNED.compareAndSet(false, true)) Logger.getLogger("DHSupport").warning(
                "Turbo could not lower native Linux worker priority. Java priority and adaptive admission remain active.");
    }
}
