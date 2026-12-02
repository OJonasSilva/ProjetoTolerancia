package imdtravel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

final class Sales {
    private final Path file;

    Sales(Path dir, String name) throws IOException {
        Files.createDirectories(dir);
        this.file = dir.resolve(name);
        if (!Files.exists(file)) Files.createFile(file);
    }

    synchronized void append(Map<String, Object> sale) throws IOException {
        Files.writeString(file, Json.write(sale) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND, StandardOpenOption.SYNC);
    }

    synchronized String asJsonArray() throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        return "[" + String.join(",", lines.stream().filter(l -> !l.isBlank()).toList()) + "]";
    }

    boolean writable() {
        return Files.isWritable(file);
    }
}
