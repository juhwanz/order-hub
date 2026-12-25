package eai.flow;

import eai.adapter.out.JdbcOrderStore;
import eai.config.AppConfig;
import eai.history.H2HistoryStore;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Step;
import eai.history.HistoryException;
import eai.history.HistoryStore;
import eai.history.Reservation;
import eai.local.LocalTables;
import eai.local.SampleOrders;
import eai.model.Order;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.AbstractList;
import java.util.List;
import java.util.Optional;

/** 샘플 주문을 받다가 정한 시점에 프로세스가 죽는 상황을 만든다. */
final class ReceiveAndDie {

    enum Point {
        RESERVED, COMMITTED, WRITING_RESULT_HISTORY, FINISHED
    }

    private ReceiveAndDie() {
    }

    /** 인자: 죽을 시점, 이력 DB 파일, 주문 DB 주소 */
    public static void main(String[] args) throws Exception {
        Point point = Point.valueOf(args[0]);
        H2HistoryStore history = H2HistoryStore.open(Path.of(args[1]));
        AppConfig.Database orderDb = new AppConfig.Database(args[2], "tester", "test-password");

        new OrderFlow(() -> new DyingStore(JdbcOrderStore.open(orderDb, LocalTables.TIMEOUTS, "MY-KEY"), point), new DyingHistory(history, point))
                .receive(SampleOrders.eucKr(), false);
        die();
    }

    /** 종료 처리를 하지 않고 바로 끝낸다. kill -9와 같다. */
    private static void die() {
        Runtime.getRuntime().halt(0);
    }

    private record DyingStore(OrderStore store, Point point) implements OrderStore {

        @Override
        public Optional<String> findLastOrderId() throws StoreException {
            return store.findLastOrderId();
        }

        @Override
        public List<Order> findByIdRange(String first, String last) throws StoreException {
            return store.findByIdRange(first, last);
        }

        @Override
        public void insertAll(List<Order> orders) throws StoreException {
            if (point == Point.RESERVED) {
                die();
            }
            store.insertAll(orders);
            if (point == Point.COMMITTED) {
                die();
            }
        }

        @Override
        public List<Order> findReceived() throws StoreException {
            return store.findReceived();
        }

        @Override
        public List<Order> findAll() throws StoreException {
            return store.findAll();
        }

        @Override
        public boolean markShipped(String orderId) throws StoreException {
            return store.markShipped(orderId);
        }

        @Override
        public void close() {
            store.close();
        }
    }

    private record DyingHistory(HistoryStore history, Point point) implements HistoryStore {

        @Override
        public void record(HistoryEntry entry) throws HistoryException {
            history.record(entry);
        }

        @Override
        public void recordAll(List<HistoryEntry> entries) throws HistoryException {
            boolean dying = point == Point.WRITING_RESULT_HISTORY && entries.getFirst().step() == Step.SAVE_ORDER;
            history.recordAll(dying ? dieHalfway(entries) : entries);
        }

        /** 이력 저장소가 절반을 쓰고 다음 줄을 꺼내는 순간 죽는다. */
        private static List<HistoryEntry> dieHalfway(List<HistoryEntry> entries) {
            return new AbstractList<>() {
                @Override
                public HistoryEntry get(int index) {
                    if (index == entries.size() / 2) {
                        die();
                    }
                    return entries.get(index);
                }

                @Override
                public int size() {
                    return entries.size();
                }
            };
        }

        @Override
        public Optional<Reservation> findLastReservation(String bodyHash) throws HistoryException {
            return history.findLastReservation(bodyHash);
        }

        @Override
        public Optional<String> findLastReservedOrderId() throws HistoryException {
            return history.findLastReservedOrderId();
        }

        @Override
        public List<HistoryEntry> findByOrderId(String orderId) throws HistoryException {
            return history.findByOrderId(orderId);
        }

        @Override
        public List<HistoryEntry> findByResult(HistoryEntry.Result result, LocalDate date) throws HistoryException {
            return history.findByResult(result, date);
        }
    }
}
