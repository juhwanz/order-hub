package eai.history;

import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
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
    void 기록하자마자_프로세스가_죽어도_번호_예약이_남는다() throws Exception {
        Path file = dir.resolve("crash");
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                RecordAndDie.class.getName(), file.toString(), HASH)
                .inheritIO().start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());

        try (H2HistoryStore reopened = H2HistoryStore.open(file)) {
            assertEquals(Optional.of(new Reservation("A001", "A002", false, "tx-1")), reopened.findLastReservation(HASH));
        }
    }

    /** 전원을 끊어 볼 수는 없으므로, 기록마다 디스크 쓰기를 요청했는지 Java의 이벤트 기록기(JFR)로 확인한다. */
    @Test
    void 기록할_때마다_디스크에_쓰기를_요청한다() throws Exception {
        long flushes = countFlushes(() -> {
            record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A001");
            record("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A002");
        });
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

    @Test
    void 여러_줄을_함께_저장하다_실패하면_한_줄도_남지_않는다() throws Exception {
        HistoryEntry valid = HistoryEntry.now("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A001", null, null);
        HistoryEntry noTxId = HistoryEntry.now(null, Step.SAVE_ORDER, Result.SUCCESS, "A001", null, null);

        assertThrows(HistoryException.class, () -> store.recordAll(List.of(valid, noTxId)));
        assertEquals(List.of(), store.findByOrderId("A001"));

        store.recordAll(List.of(valid, valid));
        assertEquals(List.of(valid, valid), store.findByOrderId("A001"));
    }

    /** 제외된 상품이 많아도 디스크를 한 번만 기다려야 다른 주문을 오래 막지 않는다. */
    @Test
    void 여러_줄을_함께_저장하면_줄마다_디스크에_쓰지_않는다() throws Exception {
        HistoryEntry entry = HistoryEntry.now("tx-1", Step.VALIDATE, Result.FAIL, null, "U1/I1", null);
        long one = countFlushes(() -> store.record(entry));
        long hundred = countFlushes(() -> store.recordAll(Collections.nCopies(100, entry)));

        assertTrue(one >= 1, "한 줄: " + one);
        assertTrue(hundred >= 1 && hundred < 50, "백 줄: " + hundred);
    }

    // 아래는 같은 본문이 다시 왔을 때의 판단이다. docs/interfaces.md의 "번호 예약" 표와 짝을 이룬다.

    @Test
    void 같은_본문의_예약이_없으면_빈_값이다() throws Exception {
        receive("tx-1", Result.SUCCESS, "다른 해시");
        reserve("tx-1", "A001~A002");
        receive("tx-2", Result.FAIL, HASH);
        receive("tx-3", Result.SUCCESS, HASH);
        finish("tx-3", Result.FAIL, null);

        assertEquals(Optional.empty(), store.findLastReservation(HASH));
    }

    @Test
    void 요청_전체의_성공_기록이_있어야_끝난_예약이다() throws Exception {
        receive("tx-1", Result.SUCCESS, HASH);
        reserve("tx-1", "A001~A002");
        assertReservation("A001", "A002", false, "tx-1");

        // 주문 하나의 성공이나 실패, 불확실한 결과로는 끝나지 않는다.
        store.record(HistoryEntry.now("tx-1", Step.SAVE_ORDER, Result.SUCCESS, "A001", null, null));
        finish("tx-1", Result.FAIL, "A001~A002");
        finish("tx-1", Result.UNKNOWN, "A001~A002");
        assertReservation("A001", "A002", false, "tx-1");

        finish("tx-1", Result.SUCCESS, "A001~A002");
        assertReservation("A001", "A002", true, "tx-1");
    }

    @Test
    void 같은_번호를_다시_예약한_요청_중_하나라도_끝났으면_끝난_예약이다() throws Exception {
        receive("tx-1", Result.SUCCESS, HASH);
        reserve("tx-1", "A001~A002");
        receive("tx-2", Result.SUCCESS, HASH);
        reserve("tx-2", "A001~A002");
        assertReservation("A001", "A002", false, "tx-2");

        finish("tx-1", Result.SUCCESS, "A001~A002");
        assertReservation("A001", "A002", true, "tx-2");
    }

    @Test
    void 예약이_여러_개면_마지막_것만_본다() throws Exception {
        receive("tx-1", Result.SUCCESS, HASH);
        reserve("tx-1", "A001~A002");
        finish("tx-1", Result.SUCCESS, "A001~A002");
        receive("tx-2", Result.SUCCESS, HASH);
        reserve("tx-2", "A003~A004");
        assertReservation("A003", "A004", false, "tx-2");

        // 한 요청이 force=true로 번호를 두 번 예약한 경우
        finish("tx-2", Result.FAIL, "A003~A004");
        reserve("tx-2", "A005~A006");
        finish("tx-2", Result.SUCCESS, "A005~A006");
        assertReservation("A005", "A006", true, "tx-2");
    }

    @Test
    void 마지막_예약_번호는_본문과_관계없이_가장_큰_번호다() throws Exception {
        assertEquals(Optional.empty(), store.findLastReservedOrderId());

        reserve("tx-1", "A998~B003");
        reserve("tx-2", "A001~A002");

        assertEquals(Optional.of("B003"), store.findLastReservedOrderId());
    }

    @Test
    void 결과_없이_멈춘_예약만_UNKNOWN으로_한_번_남긴다() throws Exception {
        reserve("끝남", "A001~A001");
        finish("끝남", Result.SUCCESS, "A001~A001");
        reserve("실패", "A002~A002");
        finish("실패", Result.FAIL, "A002~A002");
        // 결과를 못 남겼지만 다른 요청이 같은 번호로 끝냈다.
        reserve("이어짐", "A003~A003");
        reserve("이어서 끝냄", "A003~A003");
        finish("이어서 끝냄", Result.SUCCESS, "A003~A003");
        // 첫 예약은 실패로 끝났고, 다시 예약한 뒤 멈췄다.
        reserve("멈춤", "A004~A004");
        finish("멈춤", Result.FAIL, "A004~A004");
        reserve("멈춤", "A005~A006");

        assertEquals(1, store.recordInterruptedReservations());
        assertEquals(0, store.recordInterruptedReservations());

        List<HistoryEntry> unknown = store.findByResult(Result.UNKNOWN, LocalDate.now(ZoneId.of("Asia/Seoul")));
        assertEquals(1, unknown.size());
        assertEquals("멈춤", unknown.getFirst().txId());
        assertEquals(Step.SAVE_ORDER, unknown.getFirst().step());
        assertEquals("A005~A006", unknown.getFirst().refValue());
    }

    @Test
    void 결과_없이_멈춘_업로드만_파일명과_함께_UNKNOWN으로_한_번_남긴다() throws Exception {
        for (Result result : List.of(Result.SUCCESS, Result.FAIL, Result.UNKNOWN)) {
            createFile(result.name(), "끝남.csv");
            store.record(HistoryEntry.now(result.name(), Step.UPLOAD_FTP, result, null, "끝남.csv", null));
        }
        // 첫 시도는 실패로 끝났고, 새 이름으로 다시 올리다 멈췄다.
        createFile("멈춤", "첫째.csv");
        store.record(HistoryEntry.now("멈춤", Step.UPLOAD_FTP, Result.FAIL, null, "첫째.csv", null));
        createFile("멈춤", "둘째.csv");
        // 파일명을 남기지 않던 때의 기록이다. 어떤 파일인지 알 수 없다.
        createFile("옛 기록", null);
        store.record(HistoryEntry.now("주문 없음", Step.CREATE_FILE, Result.SKIP, null, null, null));

        assertEquals(1, store.recordInterruptedUploads());
        assertEquals(0, store.recordInterruptedUploads());

        HistoryEntry unknown = store.findByResult(Result.UNKNOWN, LocalDate.now(ZoneId.of("Asia/Seoul"))).getLast();
        assertEquals("멈춤", unknown.txId());
        assertEquals(Step.UPLOAD_FTP, unknown.step());
        assertEquals("둘째.csv", unknown.refValue());
        assertTrue(unknown.message().contains("123바이트"), unknown.message());
    }

    private void createFile(String txId, String fileName) throws HistoryException {
        store.record(HistoryEntry.now(txId, Step.CREATE_FILE, Result.SUCCESS, null, fileName, "123바이트"));
    }

    private void assertReservation(String first, String last, boolean finished, String txId) throws HistoryException {
        assertEquals(Optional.of(new Reservation(first, last, finished, txId)), store.findLastReservation(HASH));
    }

    private void reserve(String txId, String range) throws HistoryException {
        store.record(HistoryEntry.now(txId, Step.RESERVE_ID, Result.SUCCESS, null, range, null));
    }

    private void finish(String txId, Result result, String range) throws HistoryException {
        store.record(HistoryEntry.now(txId, Step.SAVE_ORDER, result, null, range, null));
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

    private interface Action {
        void run() throws HistoryException;
    }

    private long countFlushes(Action action) throws Exception {
        Path events = Files.createTempFile(dir, "events", ".jfr");
        try (Recording recording = new Recording()) {
            recording.enable("jdk.FileForce").withoutThreshold();
            recording.start();
            action.run();
            recording.stop();
            recording.dump(events);
        }
        return RecordingFile.readAllEvents(events).stream()
                .filter(event -> event.getString("path").endsWith("history.mv.db"))
                .count();
    }
}
