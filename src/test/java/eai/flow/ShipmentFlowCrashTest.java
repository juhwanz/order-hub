package eai.flow;

import eai.adapter.out.JdbcOrderStore;
import eai.adapter.out.JdbcShipmentStore;
import eai.config.AppConfig;
import eai.flow.DeliverAndDie.Point;
import eai.history.H2HistoryStore;
import eai.local.LocalTables;
import eai.model.Order;
import eai.model.OrderContent;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** docs/interfaces.md의 "멈춘 시점" 표를 확인한다. 프로세스를 강제로 끝낸 뒤 다시 실행한다. */
class ShipmentFlowCrashTest {

    private static final OrderContent CONTENT = new OrderContent("U1", "I1", "홍길동", "서울", "티셔츠", "20000");

    @TempDir
    Path dir;

    /** shipments와 received는 죽은 직후의 상태. 시점이 의도대로 만들어졌는지 확인한다. */
    @ParameterizedTest
    @CsvSource({
            "BEFORE_SHIPMENT,    0, 2, SAVE_SHIPMENT/SUCCESS UPDATE_STATUS/SUCCESS",
            "SHIPMENT_COMMITTED, 1, 2, SAVE_SHIPMENT/SKIP UPDATE_STATUS/SUCCESS",
            "STATUS_COMMITTED,   1, 1, SAVE_SHIPMENT/SUCCESS"})
    void 강제로_끝난_뒤_다시_실행하면_배송이_정확히_한_건씩이다(
            Point point, int shipments, int received, String firstOrderSteps) throws Exception {
        Path historyFile = dir.resolve("history");
        AppConfig.Database orders = database("order");
        AppConfig.Database deliveries = database("shipment");
        LocalTables.openOrders(orders).close();
        LocalTables.openShipments(deliveries).close();
        try (OrderStore store = JdbcOrderStore.open(orders, LocalTables.TIMEOUTS, "MY-KEY")) {
            store.insertAll(List.of(new Order("A001", CONTENT), new Order("A002", CONTENT)));
        }

        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                DeliverAndDie.class.getName(), point.name(), historyFile.toString(), orders.url(), deliveries.url())
                .inheritIO().start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        try (Connection orderDb = LocalTables.openOrders(orders);
             Connection shipmentDb = LocalTables.openShipments(deliveries)) {
            assertEquals(shipments, count(shipmentDb, "SHIPMENT_TB WHERE APPLICANT_KEY = 'MY-KEY'"));
            assertEquals(received, count(orderDb, "ORDER_TB WHERE APPLICANT_KEY = 'MY-KEY' AND STATUS = 'RECEIVED'"));

            try (H2HistoryStore history = H2HistoryStore.open(historyFile)) {
                new ShipmentFlow(
                        () -> JdbcOrderStore.open(orders, LocalTables.TIMEOUTS, "MY-KEY"),
                        () -> JdbcShipmentStore.open(deliveries, LocalTables.TIMEOUTS, "MY-KEY"), history).deliver();

                assertEquals(firstOrderSteps, String.join(" ", history.findByOrderId("A001").stream()
                        .map(entry -> entry.step() + "/" + entry.result()).toList()));
            }
            assertEquals(2, count(shipmentDb, "SHIPMENT_TB WHERE APPLICANT_KEY = 'MY-KEY'"));
            assertEquals(2, count(orderDb, "ORDER_TB WHERE APPLICANT_KEY = 'MY-KEY' AND STATUS = 'SHIPPED'"));
        }
    }

    /** Oracle은 커밋을 마치면 남지만 H2는 늦게 써서 커밋한 데이터도 사라진다. 바로 쓰게 해 Oracle과 맞춘다. */
    private AppConfig.Database database(String name) {
        return new AppConfig.Database(
                "jdbc:h2:file:" + dir.resolve(name).toAbsolutePath() + ";MODE=Oracle;WRITE_DELAY=0",
                "tester", "test-password");
    }

    private static int count(Connection connection, String fromWhere) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + fromWhere);
             ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
