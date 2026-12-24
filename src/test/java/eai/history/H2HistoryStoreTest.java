package eai.history;

import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.history.RequestState.Status;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class H2HistoryStoreTest {

    private static final String HASH = "hash-1";

    @TempDir
    Path dir;

    private H2HistoryStore store;

    @BeforeEach
    void open() throws Exception {
        store = H2HistoryStore.open(dir.resolve("history"));
    }

    @AfterEach
    void close() throws Exception {
        store.close();
    }

    @Test
    void 기록한_내용은_다시_열어도_그대로_남아_있다() throws Exception {
        HistoryEntry saved = HistoryEntry.now("tx-1", Step.SAVE_SHIPMENT, Result.FAIL, "A001", "A001", "운송 DB 접속 실패");
        store.record(saved);

        store.close();
        open();

        assertEquals(List.of(saved), store.findByOrderId("A001"));
    }

    @Test
    void 기록하자마자_프로세스가_죽어도_시작_기록이_남는다() throws Exception {
        Path file = dir.resolve("crash");
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                RecordAndDie.class.getName(), file.toString(), HASH)
                .inheritIO().start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());

        try (H2HistoryStore reopened = H2HistoryStore.open(file)) {
            assertEquals(new RequestState(Status.UNKNOWN, "tx-1"), reopened.findRequestState(HASH));
        }
    }

    /** 전원을 끊어 볼 수는 없으므로, 기록마다 디스크 쓰기를 요청했는지 Java의 이벤트 기록기(JFR)로 확인한다. */
    @Test
    void 기록할_때마다_디스크에_쓰기를_요청한다() throws Exception {
        Path events = dir.resolve("events.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("jdk.FileForce").withoutThreshold();
            recording.start();
            record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A001");
            record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A002");
            recording.stop();
            recording.dump(events);
        }

        long flushes = RecordingFile.readAllEvents(events).stream()
                .filter(event -> event.getString("path").endsWith("history.mv.db"))
                .count();
        assertTrue(flushes >= 2, "디스크 쓰기 요청 횟수: " + flushes);
    }

    @Test
    void 주문_하나의_기록만_남긴_순서대로_조회한다() throws Exception {
        record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A001");
        record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A002");
        record("tx-2", Step.SAVE_SHIPMENT, Result.SUCCESS, "A001");
        record("tx-2", Step.UPDATE_STATUS, Result.SUCCESS, "A001");

        assertEquals(List.of(Step.SAVE_ORDER, Step.SAVE_SHIPMENT, Step.UPDATE_STATUS),
                store.findByOrderId("A001").stream().map(HistoryEntry::step).toList());
        assertTrue(store.findByOrderId("Z999").isEmpty());
    }

    @Test
    void 결과별_조회는_그날_0시부터_다음_날_0시_전까지다() throws Exception {
        LocalDate day = LocalDate.of(2026, 1, 2);
        recordAt("전날", Result.FAIL, day.atStartOfDay().minusNanos(1000));
        recordAt("시작", Result.FAIL, day.atStartOfDay());
        recordAt("끝", Result.FAIL, day.plusDays(1).atStartOfDay().minusNanos(1000));
        recordAt("다음 날", Result.FAIL, day.plusDays(1).atStartOfDay());
        recordAt("성공", Result.SUCCESS, day.atTime(12, 0));

        assertEquals(List.of("시작", "끝"),
                store.findByResult(Result.FAIL, day).stream().map(HistoryEntry::message).toList());
    }

    @Test
    void 긴_값은_잘라서_저장한다() throws Exception {
        store.record(HistoryEntry.now("tx-1", Step.VALIDATE, Result.FAIL, "A001", "가".repeat(201), "나".repeat(501)));

        HistoryEntry saved = store.findByOrderId("A001").getFirst();
        assertEquals("가".repeat(200), saved.refValue());
        assertEquals("나".repeat(500), saved.message());
    }

    @Test
    void 저장할_수_없으면_기록한_척하지_않고_오류를_알린다() {
        HistoryEntry noTxId = HistoryEntry.now(null, Step.RECEIVE, Result.SUCCESS, null, "비밀값", null);

        HistoryException error = assertThrows(HistoryException.class, () -> store.record(noTxId));

        assertFalse(error.getMessage().contains("비밀값"));
        assertFalse(error.getMessage().contains("INSERT"));
    }

    // 아래는 같은 본문이 다시 왔을 때의 판단이다. docs/interfaces.md의 "재전송" 표와 짝을 이룬다.

    @Test
    void 이전_요청이_없으면_새_요청이다() throws Exception {
        receive("tx-1", Result.SUCCESS, "다른 해시");
        record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A001");

        assertState(Status.NEW, null);
    }

    @Test
    void 모두_실패했으면_다시_받는다() throws Exception {
        receive("tx-1", Result.FAIL, HASH);
        receive("tx-2", Result.SUCCESS, HASH);
        record("tx-2", Step.SAVE_ORDER, Result.FAIL, null);

        assertState(Status.NEW, null);
    }

    @Test
    void 성공한_뒤_재등록이_실패해도_완료로_본다() throws Exception {
        receive("tx-1", Result.SUCCESS, HASH);
        record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A001");
        receive("tx-2", Result.SUCCESS, HASH);
        record("tx-2", Step.SAVE_ORDER, Result.FAIL, null);

        assertState(Status.COMPLETED, "tx-1");
    }

    @Test
    void 결과가_불확실하거나_없으면_불확실로_본다() throws Exception {
        receive("tx-1", Result.SUCCESS, HASH);
        record("tx-1", Step.SAVE_ORDER, Result.UNKNOWN, null);
        assertState(Status.UNKNOWN, "tx-1");

        receive("tx-2", Result.SUCCESS, HASH);
        assertState(Status.UNKNOWN, "tx-2");
    }

    @Test
    void 성공과_불확실이_함께_있으면_완료로_본다() throws Exception {
        receive("tx-1", Result.SUCCESS, HASH);
        record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A001");
        receive("tx-2", Result.SUCCESS, HASH);

        assertState(Status.COMPLETED, "tx-1");
    }

    @Test
    void 막은_요청과_상품_하나의_실패는_판단에_넣지_않는다() throws Exception {
        receive("tx-1", Result.SKIP, HASH);
        assertState(Status.NEW, null);

        receive("tx-2", Result.SUCCESS, HASH);
        record("tx-2", Step.VALIDATE, Result.FAIL, null);
        assertState(Status.UNKNOWN, "tx-2");
    }

    private void assertState(Status status, String txId) throws HistoryException {
        assertEquals(new RequestState(status, txId), store.findRequestState(HASH));
    }

    private void receive(String txId, Result result, String hash) throws HistoryException {
        store.record(HistoryEntry.now(txId, Step.RECEIVE, result, null, hash, null));
    }

    private void record(String txId, Step step, Result result, String orderId) throws HistoryException {
        store.record(HistoryEntry.now(txId, step, result, orderId, null, null));
    }

    private void recordAt(String message, Result result, LocalDateTime createdAt) throws HistoryException {
        store.record(new HistoryEntry("tx-1", Step.VALIDATE, result, null, null, message, createdAt));
    }
}
