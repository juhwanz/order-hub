package eai.flow;

import eai.adapter.out.JdbcOrderStore;
import eai.config.AppConfig;
import eai.flow.OrderResult.Code;
import eai.flow.StoreException.Kind;
import eai.history.H2HistoryStore;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.history.HistoryException;
import eai.history.Reservation;
import eai.history.WrappedHistory;
import eai.local.LocalTables;
import eai.local.SampleOrders;
import eai.model.Order;
import eai.model.OrderContent;
import eai.transform.AssembledOrders.Excluded;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** docs/testing.md의 IF-01 항목 중 HTTP가 필요 없는 것. 주문 DB와 이력 DB는 H2를 쓰고, 오류만 끼워 넣는다. */
class OrderFlowTest {

    private static final Charset MS949 = Charset.forName("MS949");
    private static final AppConfig.Database DB =
            new AppConfig.Database("jdbc:h2:mem:order-flow;MODE=Oracle", "tester", "test-password");
    private static final String KEY = "MY-KEY";

    private static final String HONG = "<HEADER><USER_ID>U1</USER_ID><NAME>홍길동</NAME><ADDRESS>서울</ADDRESS></HEADER>";
    private static final byte[] TWO_ITEMS = xml(HONG + item("U1", "I1") + item("U1", "I2"));
    private static final byte[] ONE_ITEM = xml(HONG + item("U1", "I3"));

    @TempDir
    Path dir;

    /** 메모리 DB는 연결이 하나도 없으면 사라진다. */
    private Connection orderDb;
    private H2HistoryStore history;
    private OrderFlow flow;

    @BeforeEach
    void open() throws Exception {
        orderDb = LocalTables.openOrders(DB);
        history = H2HistoryStore.open(dir.resolve("history"));
        flow = new OrderFlow(OrderFlowTest::openStore, history);
    }

    @AfterEach
    void close() throws Exception {
        history.close();
        orderDb.close();
    }

    @Test
    void 샘플은_63건을_저장하고_제외한_상품과_상품_없는_주문자를_이력에_남긴다() throws Exception {
        OrderResult result = flow.receive(SampleOrders.eucKr(), false);

        assertEquals(Code.SAVED, result.code());
        assertEquals(63, result.orderIds().size());
        assertEquals("A001", result.orderIds().getFirst());
        assertEquals("A063", result.orderIds().getLast());
        assertEquals(7, result.excluded().size());
        assertEquals(63, savedCount());
        assertEquals(7, count(Step.VALIDATE, Result.FAIL));
        assertEquals(4, count(Step.VALIDATE, Result.SKIP));
        assertEquals(1, count(Step.RESERVE_ID, Result.SUCCESS));
        assertEquals(64, count(Step.SAVE_ORDER, Result.SUCCESS));
    }

    @Test
    void XML에_나온_순서대로_번호를_주고_한글이_깨지지_않는다() throws Exception {
        String header = "<HEADER><USER_ID>U1</USER_ID><NAME>똠방각하</NAME><ADDRESS>서울 뷁길</ADDRESS></HEADER>";
        flow.receive(xml(item("U1", "I2") + header + item("U1", "I1")), false);

        assertEquals(List.of(
                new Order("A001", new OrderContent("U1", "I2", "똠방각하", "서울 뷁길", "티셔츠", "20000")),
                new Order("A002", new OrderContent("U1", "I1", "똠방각하", "서울 뷁길", "티셔츠", "20000"))), savedOrders());
    }

    // 재전송

    @Test
    void 저장이_끝난_XML을_다시_보내면_저장하지_않고_기존_번호를_알려_준다() throws Exception {
        OrderResult first = flow.receive(TWO_ITEMS, false);
        OrderResult second = flow.receive(TWO_ITEMS, false);

        assertEquals(Code.DUPLICATE_REQUEST, second.code());
        assertEquals(List.of("A001", "A002"), second.orderIds());
        assertEquals(first.txId(), second.previousTxId());
        assertEquals(2, savedCount());
        assertEquals(1, count(Step.RECEIVE, Result.SKIP));
    }

    /** 첫 응답을 못 받은 쪽은 제외된 상품이 있었다는 것을 이 응답에서만 알 수 있다. */
    @Test
    void 저장이_끝난_XML을_다시_보내도_제외된_상품을_알려_준다() throws Exception {
        byte[] body = xml(HONG + item("U1", "I1") + item("U9", "I2"));
        OrderResult first = flow.receive(body, false);
        OrderResult second = flow.receive(body, false);

        assertEquals(Code.DUPLICATE_REQUEST, second.code());
        assertEquals(List.of(new Excluded("U9", "I2", "주문자 정보가 없습니다.")), second.excluded());
        assertEquals(first.excluded(), second.excluded());
        assertEquals(1, count(Step.VALIDATE, Result.FAIL));
    }

    /** 저장한 뒤에 검증 코드가 바뀐 경우다. 제외된 상품이 없었다고 잘못 알리면 안 된다. */
    @Test
    void 저장이_끝난_XML을_더는_읽지_못해도_기존_번호를_주고_제외_목록은_모른다고_알린다() throws Exception {
        byte[] unreadable = xml(HONG + "<ITEM>");
        history.record(HistoryEntry.now("old-tx", Step.RECEIVE, Result.SUCCESS, null, sha256(unreadable), null));
        history.record(HistoryEntry.now("old-tx", Step.RESERVE_ID, Result.SUCCESS, null, "A001~A002", null));
        history.record(HistoryEntry.now("old-tx", Step.SAVE_ORDER, Result.SUCCESS, null, "A001~A002", null));
        // 읽지 못하면 내용은 비교할 수 없고, 번호가 모두 있는지만 확인한다.
        assertEquals(Code.HISTORY_MISMATCH, flow.receive(unreadable, false).code());
        OrderContent content = new OrderContent("U1", "I1", "홍길동", "서울", "티셔츠", "20000");
        try (OrderStore store = openStore()) {
            store.insertAll(List.of(new Order("A001", content), new Order("A002", content)));
        }

        OrderResult result = flow.receive(unreadable, false);

        assertEquals(Code.DUPLICATE_REQUEST, result.code());
        assertEquals(List.of("A001", "A002"), result.orderIds());
        assertTrue(result.message().contains("제외된 상품"), result.message());
    }

    /** 이력 파일을 다른 주문 DB에 쓰거나 주문 DB가 비워진 경우다. 409로 답하면 저장된 줄 알고 주문이 빠진다. */
    @Test
    void 저장이_끝났다는_주문이_DB에_없으면_멈추고_force면_새_번호로_저장한다() throws Exception {
        OrderResult first = flow.receive(TWO_ITEMS, false);
        execute("DELETE FROM ORDER_TB");

        OrderResult mismatch = flow.receive(TWO_ITEMS, false);

        assertEquals(Code.HISTORY_MISMATCH, mismatch.code());
        assertEquals(List.of(), mismatch.orderIds());
        assertTrue(mismatch.message().contains(first.txId()), mismatch.message());
        assertEquals(0, savedCount());
        assertEquals(1, count(Step.SAVE_ORDER, Result.FAIL));
        assertEquals(0, count(Step.RECEIVE, Result.SKIP));

        assertSaved(flow.receive(TWO_ITEMS, true), "A003", "A004");
        assertEquals(Code.DUPLICATE_REQUEST, flow.receive(TWO_ITEMS, false).code());
    }

    @Test
    void 저장이_끝난_XML도_지원자_키가_바뀌면_내_주문이_없으므로_멈춘다() throws Exception {
        flow.receive(TWO_ITEMS, false);

        OrderFlow otherKey = new OrderFlow(() -> JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, "OTHER-KEY"), history);

        assertEquals(Code.HISTORY_MISMATCH, otherKey.receive(TWO_ITEMS, false).code());
    }

    @Test
    void 저장이_끝났다는_번호에_다른_주문이_있으면_멈추고_다른_컬럼만_알린다() throws Exception {
        flow.receive(TWO_ITEMS, false);
        execute("UPDATE ORDER_TB SET NAME = '김철수' WHERE APPLICANT_KEY = 'MY-KEY'");

        OrderResult mismatch = flow.receive(TWO_ITEMS, false);

        assertEquals(Code.HISTORY_MISMATCH, mismatch.code());
        assertTrue(mismatch.message().contains("NAME"), mismatch.message());
        assertFalse(mismatch.message().contains("김철수"));
    }

    /** 우리는 A999 다음에 B001을 주지만, 문자열 범위로 조회하면 B000도 나온다. 건수만 세면 없는 B001을 있다고 답한다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 예약하지_않은_번호의_주문을_예약한_주문으로_세지_않는다(boolean finished) throws Exception {
        reserveAcrossLetters(finished);
        OrderContent first = new OrderContent("U1", "I1", "홍길동", "서울", "티셔츠", "20000");
        OrderContent second = new OrderContent("U1", "I2", "홍길동", "서울", "티셔츠", "20000");
        try (OrderStore store = openStore()) {
            store.insertAll(List.of(new Order("A999", first), new Order("B000", second)));
        }

        OrderResult missing = flow.receive(TWO_ITEMS, false);

        assertEquals(Code.HISTORY_MISMATCH, missing.code());
        assertTrue(missing.message().contains("2개 중 1개"), missing.message());

        try (OrderStore store = openStore()) {
            store.insertAll(List.of(new Order("B001", second)));
        }
        OrderResult saved = flow.receive(TWO_ITEMS, false);

        assertEquals(finished ? Code.DUPLICATE_REQUEST : Code.SAVED, saved.code());
        assertTrue(saved.alreadySaved());
        assertEquals(List.of("A999", "B001"), saved.orderIds());
    }

    @Test
    void 저장이_끝난_주문을_확인하지_못하면_알_수_없음이고_다시_보내면_409다() throws Exception {
        flow.receive(TWO_ITEMS, false);
        List<StoreFactory<OrderStore>> broken = List.of(
                () -> {
                    throw new StoreException(Kind.CONNECTION, "만든 접속 오류");
                },
                () -> {
                    throw new IllegalStateException("만든 오류");
                });

        for (StoreFactory<OrderStore> stores : broken) {
            OrderResult unknown = new OrderFlow(stores, history).receive(TWO_ITEMS, false);
            assertEquals(Code.RESULT_UNKNOWN, unknown.code());
            assertTrue(unknown.message().contains("A001~A002"), unknown.message());
        }

        assertEquals(Code.DUPLICATE_REQUEST, flow.receive(TWO_ITEMS, false).code());
        assertEquals(2, savedCount());
    }

    /** 검증 코드가 바뀌어 상품 수가 달라졌으면 지금 검증한 제외 목록은 그때의 결과가 아니다. */
    @Test
    void 다시_검증한_상품_수가_저장한_수와_다르면_제외_목록은_모른다고_알린다() throws Exception {
        history.record(HistoryEntry.now("old-tx", Step.RECEIVE, Result.SUCCESS, null, sha256(TWO_ITEMS), null));
        history.record(HistoryEntry.now("old-tx", Step.RESERVE_ID, Result.SUCCESS, null, "A001~A001", null));
        history.record(HistoryEntry.now("old-tx", Step.SAVE_ORDER, Result.SUCCESS, null, "A001~A001", null));
        try (OrderStore store = openStore()) {
            store.insertAll(List.of(
                    new Order("A001", new OrderContent("U1", "I1", "홍길동", "서울", "티셔츠", "20000"))));
        }

        OrderResult result = flow.receive(TWO_ITEMS, false);

        assertEquals(Code.DUPLICATE_REQUEST, result.code());
        assertEquals(List.of("A001"), result.orderIds());
        assertTrue(result.message().contains("제외된 상품"), result.message());
    }

    @Test
    void 저장이_끝난_XML도_force면_새_번호로_저장한다() throws Exception {
        flow.receive(TWO_ITEMS, false);
        OrderResult forced = flow.receive(TWO_ITEMS, true);

        assertSaved(forced, "A003", "A004");
        assertEquals(4, savedCount());
        assertEquals(List.of("A003", "A004"), flow.receive(TWO_ITEMS, false).orderIds());
    }

    @Test
    void 같은_XML이_동시에_와도_한_번만_저장한다() throws Exception {
        try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
            List<Future<OrderResult>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(threads.submit(() -> flow.receive(TWO_ITEMS, false)));
            }
            List<Code> codes = new ArrayList<>();
            for (Future<OrderResult> future : futures) {
                codes.add(future.get(30, TimeUnit.SECONDS).code());
            }
            codes.sort(null);
            assertEquals(List.of(Code.SAVED, Code.DUPLICATE_REQUEST, Code.DUPLICATE_REQUEST, Code.DUPLICATE_REQUEST), codes);
        }
        assertEquals(2, savedCount());
    }

    // 저장 도중 오류

    @Test
    void 저장하다_실패하면_다시_보냈을_때_같은_번호로_저장한다() throws Exception {
        OrderResult failed = flowThatFailsOnInsert(Kind.CONNECTION, false).receive(TWO_ITEMS, false);

        assertEquals(Code.ORDER_SAVE_FAILED, failed.code());
        assertEquals(0, savedCount());
        assertEquals(1, count(Step.SAVE_ORDER, Result.FAIL));
        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
        assertEquals(2, savedCount());
    }

    @Test
    void 저장에_실패한_번호를_다른_XML이_받지_않는다() throws Exception {
        flowThatFailsOnInsert(Kind.OTHER, false).receive(TWO_ITEMS, false);

        assertSaved(flow.receive(ONE_ITEM, false), "A003");
        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
    }

    @Test
    void 커밋_결과를_모르면_UNKNOWN이고_다시_보내면_같은_번호로_끝난다() throws Exception {
        OrderResult unknown = flowThatFailsOnInsert(Kind.COMMIT_UNKNOWN, true).receive(TWO_ITEMS, false);

        assertEquals(Code.RESULT_UNKNOWN, unknown.code());
        assertTrue(unknown.message().contains("A001~A002"), unknown.message());
        assertEquals(1, count(Step.SAVE_ORDER, Result.UNKNOWN));

        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
        assertEquals(2, savedCount());
        assertEquals(2, count(Step.SAVE_ORDER, Result.SKIP));
        assertEquals(Code.DUPLICATE_REQUEST, flow.receive(TWO_ITEMS, false).code());
    }

    @Test
    void 커밋되지_않았는데_결과를_몰랐던_요청도_한_번만_저장된다() throws Exception {
        flowThatFailsOnInsert(Kind.COMMIT_UNKNOWN, false).receive(TWO_ITEMS, false);

        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
        assertEquals(2, savedCount());
    }

    @Test
    void 배송이_전달돼_상태가_바뀐_뒤에_다시_보내도_같은_주문으로_본다() throws Exception {
        flowThatFailsOnInsert(Kind.COMMIT_UNKNOWN, true).receive(TWO_ITEMS, false);
        execute("UPDATE ORDER_TB SET STATUS = 'SHIPPED' WHERE APPLICANT_KEY = 'MY-KEY'");

        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
        assertEquals(2, savedCount());
    }

    @Test
    void 예약한_뒤_예상하지_못한_예외가_나면_실패가_아니라_알_수_없음이다() throws Exception {
        OrderResult result = new OrderFlow(() -> new WrappedStore(openStore()) {
            @Override
            public void insertAll(List<Order> orders) {
                throw new IllegalStateException("예상하지 못한 오류");
            }
        }, history).receive(TWO_ITEMS, false);

        assertEquals(Code.RESULT_UNKNOWN, result.code());
        assertEquals(1, count(Step.SAVE_ORDER, Result.UNKNOWN));
        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
    }

    @Test
    void 이미_저장된_주문인지_확인하지_못하면_알_수_없음이다() throws Exception {
        flowThatFailsOnInsert(Kind.COMMIT_UNKNOWN, true).receive(TWO_ITEMS, false);

        OrderResult result = new OrderFlow(() -> new WrappedStore(openStore()) {
            @Override
            public List<Order> findByIdRange(String first, String last) throws StoreException {
                throw new StoreException(Kind.CONNECTION, "연결 끊김");
            }
        }, history).receive(TWO_ITEMS, false);

        assertEquals(Code.RESULT_UNKNOWN, result.code());
        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
        assertEquals(2, savedCount());
    }

    @Test
    void 주문_DB에_접속하지_못하면_번호를_예약하지_않는다() throws Exception {
        OrderResult result = new OrderFlow(() -> {
            throw new StoreException(Kind.CONNECTION, "주문 DB에 접속할 수 없습니다.");
        }, history).receive(TWO_ITEMS, false);

        assertEquals(Code.ORDER_SAVE_FAILED, result.code());
        assertEquals(0, count(Step.RESERVE_ID, Result.SUCCESS));
        assertEquals(1, count(Step.SAVE_ORDER, Result.FAIL));
        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
    }

    @Test
    void 예약하기_전에_예상하지_못한_예외가_나면_실패로_남기고_다시_보내면_저장한다() throws Exception {
        OrderResult result = new OrderFlow(() -> {
            throw new IllegalStateException("예상하지 못한 오류");
        }, history).receive(TWO_ITEMS, false);

        assertEquals(Code.INTERNAL_ERROR, result.code());
        assertEquals(1, count(Step.SAVE_ORDER, Result.FAIL));
        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
    }

    // 끝나지 않은 예약과 force=true

    @Test
    void 끝나지_않은_예약이_있으면_force여도_그_번호부터_끝낸다() throws Exception {
        flowThatFailsOnInsert(Kind.COMMIT_UNKNOWN, true).receive(TWO_ITEMS, false);

        assertSaved(flow.receive(TWO_ITEMS, true), "A001", "A002");
        assertEquals(2, savedCount());
    }

    @Test
    void 재등록이_중간에_끊기면_force_없이_다시_보내도_한_번만_끝낸다() throws Exception {
        flow.receive(TWO_ITEMS, false);
        flowThatFailsOnInsert(Kind.COMMIT_UNKNOWN, true).receive(TWO_ITEMS, true);

        assertSaved(flow.receive(TWO_ITEMS, false), "A003", "A004");
        assertEquals(4, savedCount());
        assertEquals(Code.DUPLICATE_REQUEST, flow.receive(TWO_ITEMS, false).code());
    }

    // 이력과 ORDER_TB가 맞지 않음

    @Test
    void 이력에_없는_주문이_ORDER_TB에_있으면_멈추고_force면_큰_번호_다음부터_저장한다() throws Exception {
        try (OrderStore store = openStore()) {
            store.insertAll(List.of(new Order("A010", new OrderContent("U9", "I9", "김철수", "부산", "모자", "1"))));
        }

        assertEquals(Code.HISTORY_MISMATCH, flow.receive(TWO_ITEMS, false).code());
        assertEquals(1, savedCount());
        assertEquals(0, count(Step.RESERVE_ID, Result.SUCCESS));

        assertSaved(flow.receive(TWO_ITEMS, true), "A011", "A012");
        assertSaved(flow.receive(ONE_ITEM, false), "A013");
    }

    @Test
    void 예약한_번호에_다른_주문이_있으면_멈추고_force면_새_번호로_저장한다() throws Exception {
        flowThatFailsOnInsert(Kind.CONNECTION, false).receive(TWO_ITEMS, false);
        try (OrderStore store = openStore()) {
            store.insertAll(List.of(
                    new Order("A001", new OrderContent("U1", "I1", "김철수", "서울", "티셔츠", "20000")),
                    new Order("A002", new OrderContent("U1", "I2", "홍길동", "서울", "티셔츠", "1"))));
        }

        OrderResult mismatch = flow.receive(TWO_ITEMS, false);
        assertEquals(Code.HISTORY_MISMATCH, mismatch.code());
        assertTrue(mismatch.message().contains("NAME, PRICE"), mismatch.message());
        assertFalse(mismatch.message().contains("김철수"));
        assertEquals(2, savedCount());

        assertSaved(flow.receive(TWO_ITEMS, true), "A003", "A004");
        assertEquals(Code.DUPLICATE_REQUEST, flow.receive(TWO_ITEMS, false).code());
    }

    @Test
    void 예약한_번호_중_일부만_저장되어_있으면_멈춘다() throws Exception {
        flowThatFailsOnInsert(Kind.CONNECTION, false).receive(TWO_ITEMS, false);
        try (OrderStore store = openStore()) {
            store.insertAll(List.of(new Order("A001", new OrderContent("U1", "I1", "홍길동", "서울", "티셔츠", "20000"))));
        }

        assertEquals(Code.HISTORY_MISMATCH, flow.receive(TWO_ITEMS, false).code());
        assertEquals(1, savedCount());
    }

    @Test
    void 예약한_개수와_상품_수가_다르면_멈추고_force면_새_번호로_저장한다() throws Exception {
        String hash = sha256(TWO_ITEMS);
        history.record(HistoryEntry.now("tx-old", Step.RECEIVE, Result.SUCCESS, null, hash, null));
        history.record(HistoryEntry.now("tx-old", Step.RESERVE_ID, Result.SUCCESS, null, "A001~A003", null));

        assertEquals(Code.HISTORY_MISMATCH, flow.receive(TWO_ITEMS, false).code());
        assertEquals(0, savedCount());

        assertSaved(flow.receive(TWO_ITEMS, true), "A004", "A005");
    }

    @Test
    void 저장이_끝난_뒤_이력을_쓰다_예상하지_못한_예외가_나도_실패로_답하지_않는다() throws Exception {
        OrderFlow historyFails = new OrderFlow(OrderFlowTest::openStore, new WrappedHistory(history) {
            @Override
            public void recordAll(List<HistoryEntry> entries) throws HistoryException {
                if (entries.getFirst().step() == Step.SAVE_ORDER) {
                    throw new IllegalStateException("드라이버 오류");
                }
                super.recordAll(entries);
            }
        });
        assertSaved(historyFails.receive(ONE_ITEM, false), "A001");

        assertEquals(1, savedCount());
        assertEquals(0, count(Step.SAVE_ORDER, Result.FAIL));
    }

    /** 새 주문이 들어간 줄 알면 주문이 빠진다. */
    @Test
    void 이전에_저장된_주문을_확인만_했으면_새로_저장한_것과_구분해_답한다() throws Exception {
        assertFalse(flowThatCannotRecord(Step.SAVE_ORDER).receive(TWO_ITEMS, false).alreadySaved());

        OrderResult confirmed = flow.receive(TWO_ITEMS, true);
        assertSaved(confirmed, "A001", "A002");
        assertTrue(confirmed.alreadySaved());
        assertEquals(2, savedCount());

        OrderResult registered = flow.receive(TWO_ITEMS, true);
        assertSaved(registered, "A003", "A004");
        assertFalse(registered.alreadySaved());
        assertEquals(4, savedCount());
    }

    /** 저장되지 않았다고 답하면 XML을 고쳐 보내 새 번호로 중복될 수 있다. */
    @Test
    void 이전_시도에서_저장됐을_수_있으면_다시_실패해도_저장_안_됨이라고_답하지_않는다() throws Exception {
        flowThatFailsOnInsert(Kind.COMMIT_UNKNOWN, true).receive(TWO_ITEMS, false);
        List<OrderFlow> failing = List.of(
                new OrderFlow(() -> {
                    throw new StoreException(Kind.CONNECTION, "주문 DB에 접속할 수 없습니다.");
                }, history),
                new OrderFlow(() -> {
                    throw new IllegalStateException("예상하지 못한 오류");
                }, history),
                flowThatFailsOnInsert(Kind.CONNECTION, false));

        for (OrderFlow flow : failing) {
            for (boolean force : new boolean[]{false, true}) {
                OrderResult result = flow.receive(TWO_ITEMS, force);
                assertEquals(Code.RESULT_UNKNOWN, result.code());
                assertTrue(result.message().contains("A001~A002"), result.message());
            }
        }
        assertEquals(0, count(Step.SAVE_ORDER, Result.FAIL));
        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
        assertEquals(2, savedCount());
    }

    /** 파서가 엄격해지면 전에 저장한 XML도 읽지 못할 수 있다. */
    @Test
    void 끝나지_않은_예약이_있는_XML을_읽지_못하면_잘못된_XML이라고_답하지_않는다() throws Exception {
        byte[] unreadable = xml(HONG + "<ITEM>");
        history.record(HistoryEntry.now("tx-old", Step.RECEIVE, Result.SUCCESS, null, sha256(unreadable), null));
        history.record(HistoryEntry.now("tx-old", Step.RESERVE_ID, Result.SUCCESS, null, "A001~A001", null));

        assertEquals(Code.HISTORY_MISMATCH, flow.receive(unreadable, false).code());
        assertEquals("A001~A001", entries(Result.FAIL).getLast().refValue());
        assertEquals(1, count(Step.RECEIVE, Result.FAIL));

        assertEquals(Code.INVALID_XML, flow.receive(unreadable, true).code());
    }

    /** 검증이 엄격해지면 전에 저장한 XML에서도 정상 상품이 0건이 될 수 있다. */
    @Test
    void 끝나지_않은_예약이_있는데_정상_상품이_없으면_저장할_상품이_없다고_답하지_않는다() throws Exception {
        byte[] noValidItem = xml(HONG + item("U2", "I1"));
        history.record(HistoryEntry.now("tx-old", Step.RECEIVE, Result.SUCCESS, null, sha256(noValidItem), null));
        history.record(HistoryEntry.now("tx-old", Step.RESERVE_ID, Result.SUCCESS, null, "A001~A001", null));

        OrderResult mismatch = flow.receive(noValidItem, false);
        assertEquals(Code.HISTORY_MISMATCH, mismatch.code());
        assertEquals("A001~A001", entries(Result.FAIL).getLast().refValue());

        // 사람이 확인하고 보냈다면 새로 저장할 것이 없다는 답이 맞다.
        assertEquals(Code.NO_VALID_ITEM, flow.receive(noValidItem, true).code());
        assertEquals(1, count(Step.RESERVE_ID, Result.SUCCESS));
    }

    @Test
    void 새로_예약한_번호를_다른_프로그램이_먼저_썼으면_한_번만_다시_시도한다() throws Exception {
        OrderFlow racing = new OrderFlow(() -> new WrappedStore(openStore()) {
            @Override
            public void insertAll(List<Order> orders) throws StoreException {
                try (OrderStore other = openStore()) {
                    other.insertAll(List.of(new Order(orders.getFirst().orderId(),
                            new OrderContent("U9", "I9", "김철수", "부산", "모자", "1"))));
                }
                super.insertAll(orders);
            }
        }, history);

        assertEquals(Code.HISTORY_MISMATCH, racing.receive(TWO_ITEMS, true).code());
        assertEquals(2, count(Step.RESERVE_ID, Result.SUCCESS));
        assertEquals(2, count(Step.SAVE_ORDER, Result.FAIL));
        assertEquals(2, savedCount());
    }

    @Test
    void 번호가_부족하면_예약도_저장도_하지_않는다() throws Exception {
        history.record(HistoryEntry.now("tx-old", Step.RESERVE_ID, Result.SUCCESS, null, "Z998~Z998", null));

        assertEquals(Code.ORDER_ID_EXHAUSTED, flow.receive(TWO_ITEMS, false).code());
        assertEquals(0, savedCount());
        assertEquals(1, count(Step.RESERVE_ID, Result.SUCCESS));

        assertSaved(flow.receive(ONE_ITEM, false), "Z999");
    }

    // 이력을 쓸 수 없음

    @Test
    void 이전_요청을_조회할_수_없으면_저장하지_않는다() throws Exception {
        assertEquals(Code.HISTORY_UNAVAILABLE, new OrderFlow(OrderFlowTest::openStore, new WrappedHistory(history) {
            @Override
            public Optional<Reservation> findLastReservation(String bodyHash) throws HistoryException {
                throw new HistoryException("이력을 조회할 수 없습니다.", null);
            }
        }).receive(TWO_ITEMS, false).code());
        assertEquals(0, savedCount());
    }

    @Test
    void 시작_기록이나_번호_예약을_남기지_못하면_저장하지_않는다() throws Exception {
        for (Step step : List.of(Step.RECEIVE, Step.RESERVE_ID)) {
            assertEquals(Code.HISTORY_UNAVAILABLE, flowThatCannotRecord(step).receive(TWO_ITEMS, false).code());
            assertEquals(0, savedCount());
        }
        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
    }

    @Test
    void 결과_이력을_남기지_못해도_저장은_성공이고_다시_보내면_PK로_확인한다() throws Exception {
        assertSaved(flowThatCannotRecord(Step.SAVE_ORDER).receive(TWO_ITEMS, false), "A001", "A002");

        assertSaved(flow.receive(TWO_ITEMS, false), "A001", "A002");
        assertEquals(2, savedCount());
    }

    // 맞지 않는 데이터

    @Test
    void 읽을_수_없는_본문은_시작_실패로_남기고_저장하지_않는다() throws Exception {
        for (byte[] body : List.of(
                xml(HONG + "<ITEM>"),
                xml("<!DOCTYPE a><ITEM></ITEM>"),
                (HONG + item("U1", "I1")).getBytes(StandardCharsets.UTF_8))) {
            assertEquals(Code.INVALID_XML, flow.receive(body, false).code());
        }
        assertEquals(3, count(Step.RECEIVE, Result.FAIL));
        assertEquals(0, savedCount());
    }

    @Test
    void 저장할_상품이_없으면_번호를_예약하지_않고_제외_목록을_돌려준다() throws Exception {
        OrderResult result = flow.receive(xml(HONG + item("U2", "I1")), false);

        assertEquals(Code.NO_VALID_ITEM, result.code());
        assertEquals(List.of(new Excluded("U2", "I1", "주문자 정보가 없습니다.")), result.excluded());
        assertEquals(0, count(Step.RESERVE_ID, Result.SUCCESS));
        assertEquals(1, count(Step.SAVE_ORDER, Result.FAIL));
    }

    @Test
    void 잘못된_주문자는_상품이_없어도_이력에_남긴다() throws Exception {
        String noName = "<HEADER><USER_ID>U2</USER_ID><ADDRESS>부산</ADDRESS></HEADER>";
        assertSaved(flow.receive(xml(HONG + noName + item("U1", "I1")), false), "A001");

        assertEquals(List.of("U2"), entries(Result.FAIL).stream().map(HistoryEntry::refValue).toList());
    }

    /** 제외 상품이 아주 많아도 이력을 한꺼번에 메모리에 만들지 않아야 한다. */
    @Test
    void 제외_이력은_나눠_쓰고_저장_결과는_한_번에_쓴다() throws Exception {
        List<Integer> validateSizes = new ArrayList<>();
        List<Integer> saveSizes = new ArrayList<>();
        OrderFlow counting = new OrderFlow(OrderFlowTest::openStore, new WrappedHistory(history) {
            @Override
            public void recordAll(List<HistoryEntry> entries) throws HistoryException {
                switch (entries.getFirst().step()) {
                    case VALIDATE -> validateSizes.add(entries.size());
                    case SAVE_ORDER -> saveSizes.add(entries.size());
                    default -> { }
                }
                super.recordAll(entries);
            }
        });

        assertEquals(Code.SAVED, counting.receive(
                xml(HONG + item("U1", "I1").repeat(1500) + "<ITEM/>".repeat(2500)), false).code());

        assertEquals(List.of(1000, 1000, 500), validateSizes);
        assertEquals(List.of(1501), saveSizes);
        assertEquals(2500, count(Step.VALIDATE, Result.FAIL));
    }

    @Test
    void 제외_이력을_남기지_못하면_나머지도_시도하지_않고_저장은_계속한다() throws Exception {
        List<Integer> attempts = new ArrayList<>();
        OrderFlow failing = new OrderFlow(OrderFlowTest::openStore, new WrappedHistory(history) {
            @Override
            public void recordAll(List<HistoryEntry> entries) throws HistoryException {
                if (entries.getFirst().step() == Step.VALIDATE) {
                    attempts.add(entries.size());
                    throw new HistoryException("이력을 저장할 수 없습니다.", null);
                }
                super.recordAll(entries);
            }
        });

        assertSaved(failing.receive(xml(HONG + item("U1", "I1") + "<ITEM/>".repeat(2500)), false), "A001");
        assertEquals(List.of(1000), attempts);
    }

    @Test
    void 이력에_이름과_주소를_남기지_않는다() throws Exception {
        flow.receive(xml(HONG + item("U1", "I1") + item("U2", "I2")), false);
        flowThatFailsOnInsert(Kind.COMMIT_UNKNOWN, false).receive(ONE_ITEM, false);

        for (Result result : Result.values()) {
            for (HistoryEntry entry : entries(result)) {
                assertFalse(entry.toString().contains("홍길동") || entry.toString().contains("서울"), entry.toString());
            }
        }
    }

    // 도우미

    /** 저장한 뒤(committed) 또는 저장하지 않고 kind 오류를 낸다. */
    private OrderFlow flowThatFailsOnInsert(Kind kind, boolean committed) {
        return new OrderFlow(() -> new WrappedStore(openStore()) {
            @Override
            public void insertAll(List<Order> orders) throws StoreException {
                if (committed) {
                    super.insertAll(orders);
                }
                throw new StoreException(kind, "만든 오류");
            }
        }, history);
    }

    private OrderFlow flowThatCannotRecord(Step step) {
        return new OrderFlow(OrderFlowTest::openStore, new WrappedHistory(history) {
            @Override
            public void recordAll(List<HistoryEntry> entries) throws HistoryException {
                if (entries.getFirst().step() == step) {
                    throw new HistoryException("이력을 저장할 수 없습니다.", null);
                }
                super.recordAll(entries);
            }
        });
    }

    private static OrderStore openStore() throws StoreException {
        return JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, KEY);
    }

    private static void assertSaved(OrderResult result, String... orderIds) {
        assertEquals(Code.SAVED, result.code(), result.message());
        assertEquals(List.of(orderIds), result.orderIds());
    }

    private List<Order> savedOrders() throws StoreException {
        try (OrderStore store = openStore()) {
            return store.findByIdRange("A001", "Z999");
        }
    }

    private int savedCount() throws StoreException {
        return savedOrders().size();
    }

    private long count(Step step, Result result) throws HistoryException {
        return entries(result).stream().filter(entry -> entry.step() == step).count();
    }

    private List<HistoryEntry> entries(Result result) throws HistoryException {
        return history.findByResult(result, LocalDate.now(ZoneId.of("Asia/Seoul")));
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(DB.url(), DB.user(), DB.password());
             PreparedStatement statement = connection.prepareStatement(sql)) {
            assertEquals(2, statement.executeUpdate());
        }
    }

    private void reserveAcrossLetters(boolean finished) throws Exception {
        history.record(HistoryEntry.now("old-tx", Step.RECEIVE, Result.SUCCESS, null, sha256(TWO_ITEMS), null));
        history.record(HistoryEntry.now("old-tx", Step.RESERVE_ID, Result.SUCCESS, null, "A999~B001", null));
        if (finished) {
            history.record(HistoryEntry.now("old-tx", Step.SAVE_ORDER, Result.SUCCESS, null, "A999~B001", null));
        }
    }

    private static String sha256(byte[] body) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    }

    private static byte[] xml(String text) {
        return text.getBytes(MS949);
    }

    private static String item(String userId, String itemId) {
        return "<ITEM><USER_ID>" + userId + "</USER_ID><ITEM_ID>" + itemId
                + "</ITEM_ID><ITEM_NAME>티셔츠</ITEM_NAME><PRICE>20000</PRICE></ITEM>";
    }
}
