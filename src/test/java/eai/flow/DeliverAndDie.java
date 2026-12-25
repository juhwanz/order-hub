package eai.flow;

import eai.adapter.out.JdbcOrderStore;
import eai.adapter.out.JdbcShipmentStore;
import eai.config.AppConfig;
import eai.history.H2HistoryStore;
import eai.local.LocalTables;
import eai.model.Shipment;

import java.nio.file.Path;

/** 첫 주문의 배송을 전달하다가 정한 시점에 프로세스가 죽는 상황을 만든다. */
final class DeliverAndDie {

    enum Point {
        BEFORE_SHIPMENT, SHIPMENT_COMMITTED, STATUS_COMMITTED
    }

    private DeliverAndDie() {
    }

    /** 인자: 죽을 시점, 이력 DB 파일, 주문 DB 주소, 운송 DB 주소 */
    public static void main(String[] args) throws Exception {
        Point point = Point.valueOf(args[0]);
        H2HistoryStore history = H2HistoryStore.open(Path.of(args[1]));
        AppConfig.Database orderDb = new AppConfig.Database(args[2], "tester", "test-password");
        AppConfig.Database shipmentDb = new AppConfig.Database(args[3], "tester", "test-password");

        new ShipmentFlow(
                () -> new WrappedStore(JdbcOrderStore.open(orderDb, LocalTables.TIMEOUTS, "MY-KEY")) {
                    @Override
                    public boolean markShipped(String orderId) throws StoreException {
                        boolean changed = super.markShipped(orderId);
                        dieIf(point == Point.STATUS_COMMITTED);
                        return changed;
                    }
                },
                () -> new WrappedShipments(JdbcShipmentStore.open(shipmentDb, LocalTables.TIMEOUTS, "MY-KEY")) {
                    @Override
                    public InsertResult insert(Shipment shipment) throws StoreException {
                        dieIf(point == Point.BEFORE_SHIPMENT);
                        InsertResult result = super.insert(shipment);
                        dieIf(point == Point.SHIPMENT_COMMITTED);
                        return result;
                    }
                }, history).deliver();
        // 여기까지 오면 정한 시점에 죽지 않은 것이다.
        System.exit(1);
    }

    /** 종료 처리를 하지 않고 바로 끝낸다. kill -9와 같다. */
    private static void dieIf(boolean now) {
        if (now) {
            Runtime.getRuntime().halt(0);
        }
    }
}
