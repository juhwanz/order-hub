package eai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @TempDir
    Path emptyDir;

    @Test
    void 로컬_설정으로_시작한다() {
        assertEquals(0, run(Path.of("")));
        assertTrue(text(out).contains("프로필: local"), text(out));
    }

    @Test
    void 설정이_잘못되면_이유를_알리고_시작하지_않는다() {
        assertEquals(1, run(emptyDir));
        assertTrue(text(err).contains("local.properties"), text(err));
    }

    private int run(Path baseDir, String... args) {
        return Main.run(args, baseDir,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private static String text(ByteArrayOutputStream stream) {
        return stream.toString(StandardCharsets.UTF_8);
    }
}
