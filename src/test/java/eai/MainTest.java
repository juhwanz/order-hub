package eai;

import eai.history.H2HistoryStore;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @TempDir
    Path dir;

    @Test
    void 로컬_설정으로_시작하고_이력_DB를_준비한다() throws Exception {
        copyLocalConfig();

        assertEquals(0, run());
        assertTrue(text(out).contains("프로필: local"), text(out));
        assertTrue(Files.exists(dir.resolve("data/local/history.mv.db")));
    }

    @Test
    void 시작할_때_결과_없이_멈춘_요청을_UNKNOWN으로_남긴다() throws Exception {
        copyLocalConfig();
        Path file = dir.resolve("data/local/history");
        try (H2HistoryStore history = H2HistoryStore.open(file)) {
            history.record(HistoryEntry.now("tx-1", Step.RESERVE_ID, Result.SUCCESS, null, "A001~A002", null));
        }

        assertEquals(0, run());

        try (H2HistoryStore history = H2HistoryStore.open(file)) {
            assertEquals(List.of("tx-1"), history.findByResult(Result.UNKNOWN, LocalDate.now(ZoneId.of("Asia/Seoul")))
                    .stream().map(HistoryEntry::txId).toList());
        }
    }

    @Test
    void 설정이_잘못되면_이유를_알리고_시작하지_않는다() {
        assertEquals(1, run());
        assertTrue(text(err).contains("local.properties"), text(err));
    }

    @Test
    void 같은_이력_파일을_쓰는_두_번째_프로그램은_시작하지_않고_로그를_남긴다() throws Exception {
        copyLocalConfig();
        try (H2HistoryStore first = H2HistoryStore.open(dir.resolve("data/local/history"))) {
            // 잠금은 프로세스 단위라 실제로 프로그램을 하나 더 띄워야 확인할 수 있다.
            Path output = dir.resolve("second.txt");
            Process second = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Dstderr.encoding=UTF-8",
                    "-cp", System.getProperty("java.class.path"),
                    Main.class.getName())
                    .directory(dir.toFile())
                    .redirectErrorStream(true).redirectOutput(output.toFile())
                    .start();
            assertTrue(second.waitFor(30, TimeUnit.SECONDS));

            assertEquals(1, second.exitValue());
            assertTrue(Files.readString(output).contains("이미 실행 중인지"), Files.readString(output));
            assertTrue(Files.readString(dir.resolve("logs/order-hub-0.log")).contains("이력 DB 오류"));
        }
    }

    private void copyLocalConfig() throws IOException {
        Files.createDirectories(dir.resolve("config"));
        Files.copy(Path.of("config/local.properties"), dir.resolve("config/local.properties"));
    }

    private int run(String... args) {
        return Main.run(args, dir,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private static String text(ByteArrayOutputStream stream) {
        return stream.toString(StandardCharsets.UTF_8);
    }
}
