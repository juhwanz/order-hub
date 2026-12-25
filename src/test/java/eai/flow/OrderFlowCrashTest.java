package eai.flow;

import eai.adapter.out.JdbcOrderStore;
import eai.config.AppConfig;
import eai.flow.OrderResult.Code;
import eai.flow.ReceiveAndDie.Point;
import eai.history.H2HistoryStore;
import eai.history.HistoryEntry.Result;
import eai.local.LocalTables;
import eai.local.SampleOrders;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 여러 시점에 프로세스를 강제로 끝낸 뒤 같은 XML을 다시 보내면 정확히 한 번 저장되는지 확인한다. */
class OrderFlowCrashTest {

    @TempDir
    Path dir;

    /** saved는 죽은 직후 저장되어 있어야 할 건수. 시점이 의도대로 만들어졌는지 확인한다. */
    @ParameterizedTest
    @CsvSource({
            "RESERVED,                0, 1, SAVED",
            "COMMITTED,              63, 1, SAVED",
            "WRITING_RESULT_HISTORY, 63, 1, SAVED",
            "FINISHED,               63, 0, DUPLICATE_REQUEST"})
    void 강제로_끝난_뒤_다시_보내면_정확히_한_번_저장된다(Point point, int saved, int interrupted, Code expected)
            throws Exception {
        Path historyFile = dir.resolve("history");
        // Oracle은 커밋을 마치면 남지만 H2는 늦게 써서 커밋한 주문도 사라진다. 바로 쓰게 해 Oracle과 맞춘다.
        AppConfig.Database orderDb = new AppConfig.Database(
                "jdbc:h2:file:" + dir.resolve("order").toAbsolutePath() + ";MODE=Oracle;WRITE_DELAY=0",
                "tester", "test-password");
        LocalTables.openOrders(orderDb).close();

        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                ReceiveAndDie.class.getName(), point.name(), historyFile.toString(), orderDb.url())
                .inheritIO().start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        assertEquals(saved, savedCount(orderDb));

        try (H2HistoryStore history = H2HistoryStore.open(historyFile)) {
            assertEquals(interrupted, history.recordInterruptedReservations());
            // 이력은 전부 남거나 전부 빠져야 한다.
            assertEquals(interrupted == 0 ? 1 : 0, history.findByOrderId("A001").size());

            OrderFlow flow = new OrderFlow(() -> JdbcOrderStore.open(orderDb, LocalTables.TIMEOUTS, "MY-KEY"), history);
            OrderResult resent = flow.receive(SampleOrders.eucKr(), false);

            assertEquals(expected, resent.code(), resent.message());
            assertEquals("A001", resent.orderIds().getFirst());
            assertEquals("A063", resent.orderIds().getLast());
            assertEquals(63, savedCount(orderDb));
            assertEquals(interrupted, history.findByResult(Result.UNKNOWN, LocalDate.now(ZoneId.of("Asia/Seoul"))).size());
            assertEquals(Code.DUPLICATE_REQUEST, flow.receive(SampleOrders.eucKr(), false).code());
        }
    }

    private static int savedCount(AppConfig.Database orderDb) throws StoreException {
        try (OrderStore store = JdbcOrderStore.open(orderDb, LocalTables.TIMEOUTS, "MY-KEY")) {
            return store.findByIdRange("A001", "Z999").size();
        }
    }
}
