package eai.adapter.in;

import eai.adapter.out.JdbcOrderStore;
import eai.adapter.out.JdbcShipmentStore;
import eai.config.AppConfig;
import eai.flow.OrderStore;
import eai.flow.ShipmentFlow;
import eai.flow.ShipmentStore;
import eai.flow.StoreException;
import eai.flow.WrappedShipments;
import eai.history.H2HistoryStore;
import eai.history.HistoryEntry.Result;
import eai.local.LocalTables;
import eai.model.Order;
import eai.model.OrderContent;
import eai.model.Shipment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShipmentSchedulerTest {

    private static final AppConfig.Database ORDER_DB =
            new AppConfig.Database("jdbc:h2:mem:scheduler-orders;MODE=Oracle", "tester", "test-password");
    private static final AppConfig.Database SHIPMENT_DB =
            new AppConfig.Database("jdbc:h2:mem:scheduler-shipments;MODE=Oracle", "tester", "test-password");
    private static final Duration SOON = Duration.ofMillis(50);
    private static final Duration LIMIT = Duration.ofSeconds(30);

    @TempDir
    Path dir;

    /** 메모리 DB는 연결이 하나도 없으면 사라진다. */
    private Connection orderDb;
    private Connection shipmentDb;
    private H2HistoryStore history;
    private ShipmentScheduler scheduler;

    @BeforeEach
    void open() throws Exception {
        orderDb = LocalTables.openOrders(ORDER_DB);
        shipmentDb = LocalTables.openShipments(SHIPMENT_DB);
        history = H2HistoryStore.open(dir.resolve("history"));
        try (OrderStore store = openOrders()) {
            store.insertAll(List.of(new Order("A001", new OrderContent("U1", "I1", "홍길동", "서울", "티셔츠", "20000"))));
        }
    }

    @AfterEach
    void close() throws Exception {
        scheduler.close(LIMIT);
        history.close();
        shipmentDb.close();
        orderDb.close();
    }

    @Test
    void 시작하면_주기를_기다리지_않고_바로_실행한다() throws Exception {
        scheduler = ShipmentScheduler.start(
                new ShipmentFlow(ShipmentSchedulerTest::openOrders, ShipmentSchedulerTest::openShipments, history),
                Duration.ofHours(1));

        waitUntilShipped();
    }

    /** 밖으로 나간 예외 하나면 이후 실행이 모두 취소된다. RuntimeException이 아닌 Error도 마찬가지다. */
    @Test
    void 예외나_Error가_난_뒤에도_다음_주기에_실행된다() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        scheduler = ShipmentScheduler.start(new ShipmentFlow(ShipmentSchedulerTest::openOrders, () -> {
            switch (runs.incrementAndGet()) {
                case 1 -> throw new IllegalStateException("만든 예외");
                case 2 -> throw new NoClassDefFoundError("만든 Error");
                default -> {
                    return openShipments();
                }
            }
        }, history), SOON);

        waitUntilShipped();
        assertEquals(1, history.findByResult(Result.FAIL, LocalDate.now(ZoneId.of("Asia/Seoul"))).size());
    }

    @Test
    void 운송_DB가_응답하지_않아도_시간_제한_뒤에_다음_주기가_실행된다() throws Exception {
        CountDownLatch connectedTwice = new CountDownLatch(2);
        List<Socket> sockets = new ArrayList<>();
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            // 접속만 받고 아무것도 보내지 않는다.
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        sockets.add(silent.accept());
                        connectedTwice.countDown();
                    }
                } catch (IOException closed) {
                    // 테스트가 끝나 소켓을 닫았다.
                }
            });
            AppConfig.Database oracle = new AppConfig.Database(
                    "jdbc:oracle:thin:@//127.0.0.1:" + silent.getLocalPort() + "/none", "tester", "test-password");
            AppConfig.Timeouts short1s = new AppConfig.Timeouts(Duration.ofSeconds(1), Duration.ofSeconds(1));
            scheduler = ShipmentScheduler.start(new ShipmentFlow(ShipmentSchedulerTest::openOrders,
                    () -> JdbcShipmentStore.open(oracle, short1s, "MY-KEY"), history), SOON);

            assertTrue(connectedTwice.await(20, TimeUnit.SECONDS));
        }
        assertFalse(history.findByResult(Result.FAIL, LocalDate.now(ZoneId.of("Asia/Seoul"))).isEmpty());
    }

    @Test
    void 닫으면_처리_중인_주문이_이력을_남길_때까지_기다린다() throws Exception {
        CountDownLatch saving = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        scheduler = ShipmentScheduler.start(new ShipmentFlow(ShipmentSchedulerTest::openOrders,
                () -> new WrappedShipments(openShipments()) {
                    @Override
                    public InsertResult insert(Shipment shipment) throws StoreException {
                        saving.countDown();
                        await(resume);
                        return super.insert(shipment);
                    }
                }, history), SOON);
        await(saving);

        CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> scheduler.close(LIMIT));
        Thread.sleep(300);
        assertFalse(closing.isDone());
        resume.countDown();

        closing.get(30, TimeUnit.SECONDS);
        assertEquals(2, history.findByOrderId("A001").size());
    }

    @Test
    void 정한_시간이_지나면_더_기다리지_않는다() throws Exception {
        CountDownLatch saving = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        scheduler = ShipmentScheduler.start(new ShipmentFlow(ShipmentSchedulerTest::openOrders, () -> {
            saving.countDown();
            await(resume);
            return openShipments();
        }, history), SOON);
        await(saving);

        long startedAt = System.nanoTime();
        scheduler.close(Duration.ofMillis(200));
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        resume.countDown();

        assertTrue(waited >= 200 && waited < 10_000, waited + "ms");
    }

    private void waitUntilShipped() throws Exception {
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (true) {
            try (OrderStore store = openOrders()) {
                if (store.findReceived().isEmpty()) {
                    return;
                }
            }
            assertTrue(System.nanoTime() < deadline, "배송이 전달되지 않았습니다.");
            Thread.sleep(20);
        }
    }

    private static OrderStore openOrders() throws StoreException {
        return JdbcOrderStore.open(ORDER_DB, LocalTables.TIMEOUTS, "MY-KEY");
    }

    private static ShipmentStore openShipments() throws StoreException {
        return JdbcShipmentStore.open(SHIPMENT_DB, LocalTables.TIMEOUTS, "MY-KEY");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
