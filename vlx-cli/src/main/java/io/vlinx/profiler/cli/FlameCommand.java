package io.vlinx.profiler.cli;

import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.SnapshotReader;
import io.vlinx.profiler.snapshot.StackTree;

import java.io.BufferedWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Export CPU samples in collapsed-stack format.
 *
 * <p>Each line follows {@code bottom;middle;top weight}, the de facto interchange format for Flame
 * Graphs accepted by Brendan Gregg's {@code flamegraph.pl}, speedscope, and online viewers.
 *
 * <p>Decoupling folded stack data from rendering lets the same output feed different visualization
 * tools and facilitates direct comparison with other profilers.
 */
final class FlameCommand {

    private FlameCommand() {
    }

    static void run(String[] args) throws Exception {
        String path = VlxCli.positional(args, "-o");
        if (path == null) {
            System.err.println("Missing snapshot file");
            System.exit(1);
        }
        String output = VlxCli.option(args, "-o", null);

        try (SnapshotReader reader = SnapshotReader.open(Path.of(path))) {
            var cpu = reader.cpuSamples();
            if (cpu.size() == 0) {
                System.out.println("No CPU samples in this snapshot");
                return;
            }

            MethodTable methods = reader.methods();
            StackTree stacks = reader.stacks();

            // Identical stacks recur frequently; aggregate weights per unique path first to cut line count.
            Map<String, Long> folded = new HashMap<>();
            StringBuilder line = new StringBuilder(512);

            cpu.reset();
            while (cpu.next()) {
                int stackId = cpu.stackId();
                if (stackId < 0) {
                    continue;
                }
                int[] frames = stacks.walkStack(stackId);
                if (frames.length == 0) {
                    continue;
                }

                line.setLength(0);
                // walkStack returns frames top-to-bottom; collapsed format expects bottom-to-top.
                for (int i = frames.length - 1; i >= 0; i--) {
                    if (line.length() > 0) {
                        line.append(';');
                    }
                    int m = frames[i];
                    line.append(methods.className(m).replace('/', '.'))
                        .append('.')
                        .append(methods.methodName(m));
                }
                folded.merge(line.toString(), cpu.weightNanos(), Long::sum);
            }

            if (output == null) {
                PrintWriter out = new PrintWriter(System.out);
                folded.forEach((stack, weight) -> out.println(stack + " " + weight));
                out.flush();
            } else {
                Path file = Path.of(output);
                try (BufferedWriter writer = Files.newBufferedWriter(file,
                        StandardCharsets.UTF_8)) {
                    for (Map.Entry<String, Long> entry : folded.entrySet()) {
                        writer.write(entry.getKey());
                        writer.write(' ');
                        writer.write(Long.toString(entry.getValue()));
                        writer.newLine();
                    }
                }
                System.out.println("Wrote " + file.toAbsolutePath()
                        + " (" + folded.size() + " unique stacks)");
                System.out.println();
                System.out.println("Render Flame Graph: flamegraph.pl " + output + " > flame.svg");
                System.out.println("Or drag the file into https://www.speedscope.app");
            }
        }
    }
}
