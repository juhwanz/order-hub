package eai.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

class LogFilesTest {

    @TempDir
    Path dir;

    @Test
    void 종료하는_중에_남긴_로그도_파일에_남는다() throws Exception {
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                LogWhileStopping.class.getName(), dir.toString())
                .redirectErrorStream(true).redirectOutput(dir.resolve("console.txt").toFile())
                .start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));

        String log = Files.readString(dir.resolve("order-hub-0.log"));
        assertTrue(log.contains("마무리 로그"), log);
    }
}
