package eai.flow;

import eai.adapter.out.JdbcOrderStore;
import eai.adapter.out.JdbcShipmentStore;
import eai.config.AppConfig;
import eai.flow.StoreException.Kind;
import eai.history.H2HistoryStore;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.history.HistoryException;
import eai.history.WrappedHistory;
import eai.local.LocalTables;
import eai.model.Order;
import eai.model.OrderContent;
import eai.model.Shipment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** docs/testing.md의 IF-03 항목. 주문 DB와 운송 DB를 서로 다른 H2 DB로 두고, 오류만 끼워 넣는다. */
class ShipmentFlowTest {

    private static final AppConfig.Database ORDER_DB =
            new AppConfig.Database("jdbc:h2:mem:shipment-flow-orders;MODE=Oracle", "tester", "test-password");
    private static final AppConfig.Database SHIPMENT_DB =
            new AppConfig.Database("jdbc:h2:mem:shipment-flow-shipments;MODE=Oracle", "tester", "test-password");
    private static final String KEY = "MY-KEY";

    @TempDir
    Path dir;

    /** 메모리 DB는 연결이 하나도 없으면 사라진다. */
    private Connection orderDb;
    private Connection shipmentDb;
    private H2HistoryStore history;
    private ShipmentFlow flow;

    @BeforeEach
    void open() throws Exception {
        orderDb = LocalTables.openOrders(ORDER_DB);
        shipmentDb = LocalTables.openShipments(SHIPMENT_DB);
        history = H2HistoryStore.open(dir.resolve("history"));
        flow = new ShipmentFlow(ShipmentFlowTest::openOrders, ShipmentFlowTest::openShipments, history);
    }

    @AfterEach
    void close() throws Exception {
        history.close();
        shipmentDb.close();
        orderDb.close();
    }

    @Test
    void 주문의_상품과_주소로_배송을_저장하고_상태를_바꾼다() throws Exception {
        saveOrders("A001", "A002");

        flow.deliver();

        assertEquals(List.of("A001/A001/item-A001/서울 A001", "A002/A002/item-A002/서울 A002"), shipments(KEY));
        assertEquals(List.of("A001 SHIPPED", "A002 SHIPPED"), statuses(KEY));
        assertEquals(List.of("SAVE_SHIPMENT/SUCCESS", "UPDATE_STATUS/SUCCESS"), steps("A001"));
        assertEquals("A001", history.findByOrderId("A001").getFirst().refValue());
    }

    @Test
    void 이미_전달한_주문은_다시_처리하지_않는다() throws Exception {
        saveOrders("A001");
        flow.deliver();
        flow.deliver();

        assertEquals(1, shipments(KEY).size());
        assertEquals(2, steps("A001").size());
    }

    @Test
    void 다른_지원자의_주문과_배송은_읽지도_바꾸지도_않는다() throws Exception {
        try (OrderStore other = JdbcOrderStore.open(ORDER_DB, LocalTables.TIMEOUTS, "OTHER-KEY")) {
            other.insertAll(List.of(order("A001"), order("A002")));
        }
        insertShipment("A001", "OTHER-KEY", "다른 상품", "다른 주소");
        saveOrders("A001");

        flow.deliver();

        assertEquals(List.of("A001 SHIPPED"), statuses(KEY));
        assertEquals(List.of("A001/A001/item-A001/서울 A001"), shipments(KEY));
        assertEquals(List.of("A001 RECEIVED", "A002 RECEIVED"), statuses("OTHER-KEY"));
        assertEquals(List.of("A001/A001/다른 상품/다른 주소"), shipments("OTHER-KEY"));
    }

    // 중단과 동시 실행

    @Test
    void 배송_커밋_결과를_모르면_UNKNOWN으로_끝내고_다음_실행에서_상태만_바꾼다() throws Exception {
        saveOrders("A001", "A002");
        new ShipmentFlow(ShipmentFlowTest::openOrders, () -> new WrappedShipments(openShipments()) {
            @Override
            public InsertResult insert(Shipment shipment) throws StoreException {
                super.insert(shipment);
                throw new StoreException(Kind.COMMIT_UNKNOWN, "만든 오류");
            }
        }, history).deliver();

        assertEquals(List.of("SAVE_SHIPMENT/UNKNOWN"), steps("A001"));
        assertEquals(List.of(), steps("A002"));
        assertEquals(List.of("A001 RECEIVED", "A002 RECEIVED"), statuses(KEY));

        flow.deliver();

        assertEquals(List.of("SAVE_SHIPMENT/UNKNOWN", "SAVE_SHIPMENT/SKIP", "UPDATE_STATUS/SUCCESS"), steps("A001"));
        assertEquals(2, shipments(KEY).size());
        assertEquals(List.of("A001 SHIPPED", "A002 SHIPPED"), statuses(KEY));
    }

    @Test
    void 상태_변경_결과를_모르면_UNKNOWN으로_끝내고_바뀐_주문은_다시_처리하지_않는다() throws Exception {
        saveOrders("A001", "A002");
        new ShipmentFlow(() -> new WrappedStore(openOrders()) {
            @Override
            public boolean markShipped(String orderId) throws StoreException {
                super.markShipped(orderId);
                throw new StoreException(Kind.COMMIT_UNKNOWN, "만든 오류");
            }
        }, ShipmentFlowTest::openShipments, history).deliver();
        flow.deliver();

        assertEquals(List.of("SAVE_SHIPMENT/SUCCESS", "UPDATE_STATUS/UNKNOWN"), steps("A001"));
        assertEquals(List.of("SAVE_SHIPMENT/SUCCESS", "UPDATE_STATUS/SUCCESS"), steps("A002"));
        assertEquals(2, shipments(KEY).size());
        assertEquals(List.of("A001 SHIPPED", "A002 SHIPPED"), statuses(KEY));
    }

    @Test
    void 같은_주문을_동시에_처리해도_배송은_한_건이고_하나는_SKIP이다() throws Exception {
        saveOrders("A001");
        // 둘 다 RECEIVED로 조회한 뒤에 저장하게 해야 진짜로 겹친다.
        CyclicBarrier bothRead = new CyclicBarrier(2);
        StoreFactory<ShipmentStore> overlapping = () -> new WrappedShipments(openShipments()) {
            @Override
            public InsertResult insert(Shipment shipment) throws StoreException {
                await(bothRead);
                return super.insert(shipment);
            }
        };
        // 프로그램이 두 개 떠 있는 것과 같게 흐름도 따로 만든다.
        ShipmentFlow one = new ShipmentFlow(ShipmentFlowTest::openOrders, overlapping, history);
        ShipmentFlow other = new ShipmentFlow(ShipmentFlowTest::openOrders, overlapping, history);

        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            List<Future<?>> runs = List.of(threads.submit(one::deliver), threads.submit(other::deliver));
            for (Future<?> run : runs) {
                run.get(30, TimeUnit.SECONDS);
            }
        }

        assertEquals(1, shipments(KEY).size());
        assertEquals(List.of("A001 SHIPPED"), statuses(KEY));
        assertEquals(List.of("SAVE_SHIPMENT/SKIP", "SAVE_SHIPMENT/SUCCESS", "UPDATE_STATUS/SKIP", "UPDATE_STATUS/SUCCESS"),
                steps("A001").stream().sorted().toList());
    }

    // 실패

    @Test
    void 같은_배송_ID에_내용이_다르면_실패로_남기고_상태를_바꾸지_않는다() throws Exception {
        saveOrders("A001", "A002");
        insertShipment("A001", KEY, "item-A001", "다른 주소");

        flow.deliver();

        assertEquals(List.of("SAVE_SHIPMENT/FAIL"), steps("A001"));
        String message = history.findByOrderId("A001").getFirst().message();
        assertTrue(message.contains("ADDRESS"), message);
        assertFalse(message.contains("ITEM_ID") || message.contains("서울") || message.contains("다른 주소"), message);
        assertEquals(List.of("A001 RECEIVED", "A002 SHIPPED"), statuses(KEY));
        assertEquals("A001/A001/item-A001/다른 주소", shipments(KEY).getFirst());
    }

    @Test
    void 세_건_중_한_건이_실패해도_나머지는_전달한다() throws Exception {
        saveOrders("A001", "A002", "A003");
        failingOn("A002", new StoreException(Kind.OTHER, "만든 오류")).deliver();

        assertEquals(List.of("A001 SHIPPED", "A002 RECEIVED", "A003 SHIPPED"), statuses(KEY));
        assertEquals(List.of("SAVE_SHIPMENT/FAIL"), steps("A002"));

        flow.deliver();
        assertEquals(List.of("A001 SHIPPED", "A002 SHIPPED", "A003 SHIPPED"), statuses(KEY));
        assertEquals(3, shipments(KEY).size());
    }

    /** 늘 예외가 나는 주문 하나 때문에 뒤의 주문이 계속 밀리면 안 된다. */
    @Test
    void 한_주문에서_예상하지_못한_예외가_나도_나머지는_전달한다() throws Exception {
        saveOrders("A001", "A002", "A003");
        failingOn("A002", new IllegalStateException("예상하지 못한 오류")).deliver();

        assertEquals(List.of("A001 SHIPPED", "A002 RECEIVED", "A003 SHIPPED"), statuses(KEY));
        assertEquals(List.of("SAVE_SHIPMENT/UNKNOWN"), steps("A002"));
    }

    @Test
    void 상태를_바꾸지_못하면_그_단계를_실패로_남기고_다음_실행에서_끝낸다() throws Exception {
        saveOrders("A001");
        new ShipmentFlow(() -> new WrappedStore(openOrders()) {
            @Override
            public boolean markShipped(String orderId) throws StoreException {
                throw new StoreException(Kind.OTHER, "만든 오류");
            }
        }, ShipmentFlowTest::openShipments, history).deliver();
        assertEquals(List.of("A001 RECEIVED"), statuses(KEY));

        flow.deliver();

        assertEquals(List.of("SAVE_SHIPMENT/SUCCESS", "UPDATE_STATUS/FAIL", "SAVE_SHIPMENT/SKIP", "UPDATE_STATUS/SUCCESS"),
                steps("A001"));
        assertEquals(1, shipments(KEY).size());
    }

    @Test
    void 운송_DB에_접속하지_못하면_이력에_한_번만_남기고_복구되면_빠짐없이_전달한다() throws Exception {
        saveOrders("A001", "A002");
        new ShipmentFlow(ShipmentFlowTest::openOrders, () -> {
            throw new StoreException(Kind.CONNECTION, "만든 오류");
        }, history).deliver();

        assertEquals(List.of("SAVE_SHIPMENT null"), failures());
        assertEquals(List.of("A001 RECEIVED", "A002 RECEIVED"), statuses(KEY));

        flow.deliver();
        assertEquals(List.of("A001 SHIPPED", "A002 SHIPPED"), statuses(KEY));
        assertEquals(2, shipments(KEY).size());
    }

    @Test
    void 주문_DB에_접속하지_못해도_이력에_남긴다() throws Exception {
        new ShipmentFlow(() -> {
            throw new StoreException(Kind.CONNECTION, "만든 오류");
        }, ShipmentFlowTest::openShipments, history).deliver();

        assertEquals(List.of("SAVE_SHIPMENT null"), failures());
    }

    @Test
    void 도중에_연결이_끊기면_남은_주문을_시도하지_않고_끝낸다() throws Exception {
        saveOrders("A001", "A002", "A003");
        failingOn("A002", new StoreException(Kind.CONNECTION, "만든 오류")).deliver();

        assertEquals(List.of("SAVE_SHIPMENT A002"), failures());
        assertEquals(List.of("A001 SHIPPED", "A002 RECEIVED", "A003 RECEIVED"), statuses(KEY));
    }

    /** 다른 세션이 행을 잠그면 그 주문만 매번 시간을 넘긴다. */
    @Test
    void 매번_연결이_끊기는_주문이_있어도_뒤의_주문은_다음_실행에서_전달한다() throws Exception {
        saveOrders("A001", "A002", "A003", "A004");
        Set<String> locked = new HashSet<>(Set.of("A001", "A002"));
        ShipmentFlow sameProgram = new ShipmentFlow(ShipmentFlowTest::openOrders,
                () -> new WrappedShipments(openShipments()) {
                    @Override
                    public InsertResult insert(Shipment shipment) throws StoreException {
                        if (locked.contains(shipment.orderId())) {
                            throw new StoreException(Kind.CONNECTION, "만든 시간 초과");
                        }
                        return super.insert(shipment);
                    }
                }, history);

        sameProgram.deliver();
        sameProgram.deliver();
        assertEquals(List.of("SAVE_SHIPMENT A001", "SAVE_SHIPMENT A002"), failures());

        sameProgram.deliver();
        assertEquals(List.of("A001 RECEIVED", "A002 RECEIVED", "A003 SHIPPED", "A004 SHIPPED"), statuses(KEY));

        locked.clear();
        sameProgram.deliver();
        assertEquals(List.of("A001 SHIPPED", "A002 SHIPPED", "A003 SHIPPED", "A004 SHIPPED"), statuses(KEY));
        assertEquals(4, shipments(KEY).size());
    }

    /** 이미 미뤄진 주문이 또 실패하면 다시 맨 뒤로 가야 한다. 그러지 않으면 먼저 풀린 주문이 그 뒤에서 계속 밀린다. */
    @Test
    void 잠긴_주문_둘_중_뒤의_것만_풀려도_그_주문을_전달한다() throws Exception {
        saveOrders("A001", "A002");
        Set<String> locked = new HashSet<>(Set.of("A001", "A002"));
        ShipmentFlow sameProgram = new ShipmentFlow(ShipmentFlowTest::openOrders,
                () -> new WrappedShipments(openShipments()) {
                    @Override
                    public InsertResult insert(Shipment shipment) throws StoreException {
                        if (locked.contains(shipment.orderId())) {
                            throw new StoreException(Kind.CONNECTION, "만든 시간 초과");
                        }
                        return super.insert(shipment);
                    }
                }, history);
        sameProgram.deliver();
        sameProgram.deliver();

        locked.remove("A002");
        sameProgram.deliver();
        sameProgram.deliver();

        assertEquals(List.of("A001 RECEIVED", "A002 SHIPPED"), statuses(KEY));
    }

    @Test
    void 계속_실패하는_주문의_같은_이력은_하루에_한_번만_남긴다() throws Exception {
        saveOrders("A001");
        insertShipment("A001", KEY, "item-A001", "다른 주소");

        for (int i = 0; i < 3; i++) {
            flow.deliver();
        }
        assertEquals(List.of("SAVE_SHIPMENT/FAIL"), steps("A001"));

        // 원인이 달라지면 새로 남긴다.
        insertedShipmentHasOtherItem("A001");
        flow.deliver();
        assertEquals(List.of("SAVE_SHIPMENT/FAIL", "SAVE_SHIPMENT/FAIL"), steps("A001"));

        LocalDateTime noon = LocalDateTime.of(2026, 12, 24, 12, 0);
        assertEquals(ShipmentFlow.withoutRun(failure("tx-1", noon)), ShipmentFlow.withoutRun(failure("tx-2", noon.plusHours(11))));
        assertNotEquals(ShipmentFlow.withoutRun(failure("tx-1", noon)), ShipmentFlow.withoutRun(failure("tx-1", noon.plusHours(12))));
    }

    @Test
    void 남기지_못한_실패_이력은_다음_실행에서_다시_남긴다() throws Exception {
        saveOrders("A001");
        insertShipment("A001", KEY, "item-A001", "다른 주소");
        boolean[] broken = {true};
        ShipmentFlow sameProgram = new ShipmentFlow(ShipmentFlowTest::openOrders, ShipmentFlowTest::openShipments,
                new WrappedHistory(history) {
                    @Override
                    public void recordAll(List<HistoryEntry> entries) throws HistoryException {
                        if (broken[0]) {
                            throw new HistoryException("만든 오류", null);
                        }
                        super.recordAll(entries);
                    }
                });

        sameProgram.deliver();
        assertEquals(List.of(), steps("A001"));
        broken[0] = false;
        sameProgram.deliver();
        assertEquals(List.of("SAVE_SHIPMENT/FAIL"), steps("A001"));
    }

    @Test
    void 이력을_남기지_못해도_배송은_전달한다() throws Exception {
        saveOrders("A001", "A002");
        new ShipmentFlow(ShipmentFlowTest::openOrders, ShipmentFlowTest::openShipments, new WrappedHistory(history) {
            @Override
            public void recordAll(List<HistoryEntry> entries) throws HistoryException {
                throw new HistoryException("이력을 저장할 수 없습니다.", null);
            }
        }).deliver();

        assertEquals(List.of("A001 SHIPPED", "A002 SHIPPED"), statuses(KEY));
        assertEquals(2, shipments(KEY).size());
    }

    // 종료

    @Test
    void 종료를_요청하면_처리_중인_주문까지만_끝낸다() throws Exception {
        saveOrders("A001", "A002");
        ShipmentFlow[] stopping = new ShipmentFlow[1];
        stopping[0] = new ShipmentFlow(ShipmentFlowTest::openOrders, () -> new WrappedShipments(openShipments()) {
            @Override
            public InsertResult insert(Shipment shipment) throws StoreException {
                stopping[0].requestStop();
                return super.insert(shipment);
            }
        }, history);

        stopping[0].deliver();

        assertEquals(List.of("A001 SHIPPED", "A002 RECEIVED"), statuses(KEY));
        assertEquals(1, shipments(KEY).size());
    }

    // 도우미

    private ShipmentFlow failingOn(String orderId, Exception error) {
        return new ShipmentFlow(ShipmentFlowTest::openOrders, () -> new WrappedShipments(openShipments()) {
            @Override
            public InsertResult insert(Shipment shipment) throws StoreException {
                if (!shipment.orderId().equals(orderId)) {
                    return super.insert(shipment);
                }
                if (error instanceof StoreException storeError) {
                    throw storeError;
                }
                throw (RuntimeException) error;
            }
        }, history);
    }

    private static OrderStore openOrders() throws StoreException {
        return JdbcOrderStore.open(ORDER_DB, LocalTables.TIMEOUTS, KEY);
    }

    private static ShipmentStore openShipments() throws StoreException {
        return JdbcShipmentStore.open(SHIPMENT_DB, LocalTables.TIMEOUTS, KEY);
    }

    private static Order order(String orderId) {
        return new Order(orderId, new OrderContent(
                "U1", "item-" + orderId, "홍길동", "서울 " + orderId, "티셔츠", "20000"));
    }

    private static void saveOrders(String... orderIds) throws StoreException {
        try (OrderStore store = openOrders()) {
            store.insertAll(Stream.of(orderIds).map(ShipmentFlowTest::order).toList());
        }
    }

    private void insertShipment(String id, String key, String itemId, String address) throws SQLException {
        try (PreparedStatement statement = shipmentDb.prepareStatement(
                "INSERT INTO SHIPMENT_TB (SHIPMENT_ID, APPLICANT_KEY, ORDER_ID, ITEM_ID, ADDRESS) VALUES (?, ?, ?, ?, ?)")) {
            statement.setString(1, id);
            statement.setString(2, key);
            statement.setString(3, id);
            statement.setString(4, itemId);
            statement.setString(5, address);
            statement.executeUpdate();
        }
    }

    private void insertedShipmentHasOtherItem(String id) throws SQLException {
        try (PreparedStatement statement = shipmentDb.prepareStatement(
                "UPDATE SHIPMENT_TB SET ITEM_ID = 'other' WHERE SHIPMENT_ID = ? AND APPLICANT_KEY = ?")) {
            statement.setString(1, id);
            statement.setString(2, KEY);
            assertEquals(1, statement.executeUpdate());
        }
    }

    private static HistoryEntry failure(String txId, LocalDateTime createdAt) {
        return new HistoryEntry(txId, Step.SAVE_SHIPMENT, Result.FAIL, "A001", null, "만든 오류", createdAt);
    }

    private List<String> statuses(String key) throws SQLException {
        return rows(orderDb, "SELECT ORDER_ID || ' ' || STATUS FROM ORDER_TB WHERE APPLICANT_KEY = ? ORDER BY ORDER_ID", key);
    }

    private List<String> shipments(String key) throws SQLException {
        return rows(shipmentDb, "SELECT SHIPMENT_ID || '/' || ORDER_ID || '/' || ITEM_ID || '/' || ADDRESS"
                + " FROM SHIPMENT_TB WHERE APPLICANT_KEY = ? AND CREATE_DATE IS NOT NULL ORDER BY SHIPMENT_ID", key);
    }

    private static List<String> rows(Connection connection, String sql, String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            List<String> values = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    values.add(rows.getString(1));
                }
            }
            return values;
        }
    }

    private List<String> steps(String orderId) throws HistoryException {
        return history.findByOrderId(orderId).stream().map(entry -> entry.step() + "/" + entry.result()).toList();
    }

    private List<String> failures() throws HistoryException {
        return history.findByResult(Result.FAIL, LocalDate.now(ZoneId.of("Asia/Seoul"))).stream()
                .map(entry -> entry.step() + " " + entry.orderId()).toList();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("두 실행이 겹치지 않았습니다.", e);
        }
    }
}
