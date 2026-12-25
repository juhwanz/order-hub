package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.StoreException;
import eai.flow.StoreException.Kind;
import eai.local.LocalTables;
import eai.model.Order;
import eai.model.OrderContent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcOrderStoreTest {

    private static final AppConfig.Database DB =
            new AppConfig.Database("jdbc:h2:mem:order-store;MODE=Oracle", "tester", "test-password");
    private static final OrderContent SHIRT = new OrderContent("U1", "I1", "홍길동", "서울", "티셔츠", "20000");

    /** 메모리 DB는 연결이 하나도 없으면 사라진다. */
    private Connection kept;
    private JdbcOrderStore mine;

    @BeforeEach
    void open() throws Exception {
        kept = LocalTables.openOrders(DB);
        mine = JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, "MY-KEY");
    }

    @AfterEach
    void close() throws Exception {
        mine.close();
        kept.close();
    }

    @Test
    void 저장한_주문을_번호_순서로_조회하고_상태와_생성_일시도_채운다() throws Exception {
        Order first = new Order("A001", SHIRT);
        Order second = new Order("A002", new OrderContent("U2", "I2", "똠방각하", "부산", "모자", "5000"));
        mine.insertAll(List.of(second, first));

        assertEquals(List.of(first, second), mine.findByIdRange("A001", "A002"));
        assertEquals(List.of(second), mine.findByIdRange("A002", "A009"));
        assertEquals(Optional.of("A002"), mine.findLastOrderId());
        assertEquals(2, count("STATUS = 'RECEIVED' AND CREATE_TIME IS NOT NULL"));
    }

    @Test
    void 다른_지원자의_주문은_보이지_않고_번호도_겹치지_않는다() throws Exception {
        try (JdbcOrderStore other = JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, "OTHER-KEY")) {
            other.insertAll(List.of(new Order("A001", SHIRT), new Order("Z999", SHIRT)));
        }

        assertEquals(Optional.empty(), mine.findLastOrderId());
        assertEquals(List.of(), mine.findByIdRange("A001", "Z999"));
        mine.insertAll(List.of(new Order("A001", SHIRT)));
        assertEquals(Optional.of("A001"), mine.findLastOrderId());
    }

    @Test
    void 아직_전달하지_않은_내_주문만_번호_순서로_조회한다() throws Exception {
        try (JdbcOrderStore other = JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, "OTHER-KEY")) {
            other.insertAll(List.of(new Order("A001", SHIRT)));
            mine.insertAll(List.of(new Order("A003", SHIRT), new Order("A002", SHIRT), new Order("A001", SHIRT)));

            assertTrue(mine.markShipped("A002"));

            assertEquals(List.of(new Order("A001", SHIRT), new Order("A003", SHIRT)), mine.findReceived());
            assertTrue(mine.markShipped("A001"));
            assertEquals(1, other.findReceived().size());
        }
    }

    @Test
    void 전달_여부와_관계없이_내_주문_전체를_생성_일시와_함께_번호_순서로_조회한다() throws Exception {
        try (JdbcOrderStore other = JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, "OTHER-KEY")) {
            other.insertAll(List.of(new Order("A003", SHIRT)));
        }
        mine.insertAll(List.of(new Order("A002", SHIRT), new Order("A001", SHIRT)));
        mine.markShipped("A001");
        LocalDateTime created = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        try (PreparedStatement update = kept.prepareStatement("UPDATE ORDER_TB SET CREATE_TIME = ?")) {
            update.setObject(1, created);
            update.executeUpdate();
        }

        assertEquals(List.of(new Order("A001", SHIRT, created), new Order("A002", SHIRT, created)), mine.findAll());
    }

    @Test
    void 이미_전달한_주문이나_없는_주문의_상태는_바꾸지_않는다() throws Exception {
        mine.insertAll(List.of(new Order("A001", SHIRT)));
        assertTrue(mine.markShipped("A001"));

        assertFalse(mine.markShipped("A001"));
        assertFalse(mine.markShipped("A002"));
        assertEquals(1, count("STATUS = 'SHIPPED'"));
    }

    @Test
    void 하나라도_번호가_겹치면_모두_저장하지_않는다() throws Exception {
        mine.insertAll(List.of(new Order("A002", SHIRT)));

        StoreException error = assertThrows(StoreException.class, () -> mine.insertAll(
                List.of(new Order("A001", SHIRT), new Order("A002", SHIRT), new Order("A003", SHIRT))));

        assertEquals(Kind.DUPLICATE_KEY, error.kind());
        assertEquals(1, count("1 = 1"));
    }

    @Test
    void 저장_오류에_이름과_SQL을_남기지_않는다() throws Exception {
        String longName = "홍길동".repeat(40);
        OrderContent tooLong = new OrderContent("U1", "I1", longName, "서울", "티셔츠", "20000");

        StoreException error = assertThrows(StoreException.class,
                () -> mine.insertAll(List.of(new Order("A001", SHIRT), new Order("A002", tooLong))));

        assertEquals(Kind.OTHER, error.kind());
        assertFalse(error.getMessage().contains("홍길동"), error.getMessage());
        assertFalse(error.getMessage().contains("INSERT"), error.getMessage());
        assertNull(error.getCause());
        assertEquals(0, count("1 = 1"));
    }

    @Test
    void 접속하지_못하면_CONNECTION이고_주소를_남기지_않는다() {
        AppConfig.Database closedPort = new AppConfig.Database("jdbc:h2:tcp://127.0.0.1:1/none", "tester", "x");

        StoreException error = assertThrows(StoreException.class, () -> JdbcOrderStore.open(closedPort, LocalTables.TIMEOUTS, "MY-KEY"));

        assertEquals(Kind.CONNECTION, error.kind());
        assertFalse(error.getMessage().contains("127.0.0.1"), error.getMessage());
    }

    @Test
    void 커밋하다_오류가_나면_실패가_아니라_알_수_없음이다() throws Exception {
        try (JdbcOrderStore store = JdbcOrderStore.using(intercept("commit", new ArrayList<>()), "MY-KEY")) {
            StoreException error = assertThrows(StoreException.class,
                    () -> store.insertAll(List.of(new Order("A001", SHIRT))));

            assertEquals(Kind.COMMIT_UNKNOWN, error.kind());
        }
        assertEquals(1, count("1 = 1"));
    }

    /** Oracle은 연결을 닫을 때 자동으로 커밋한다. H2는 그렇지 않아 호출 순서로 확인한다. */
    @Test
    void 닫기_전에_항상_롤백한다() throws Exception {
        List<String> calls = new ArrayList<>();
        JdbcOrderStore.using(intercept("없음", calls), "MY-KEY").close();

        assertEquals(List.of("setAutoCommit", "rollback", "close"), calls);
    }

    @Test
    void 연결을_준비하지_못하면_연결을_닫고_알린다() throws Exception {
        List<String> calls = new ArrayList<>();
        Connection broken = intercept("setAutoCommit", calls);

        StoreException error = assertThrows(StoreException.class, () -> JdbcOrderStore.using(broken, "MY-KEY"));

        assertEquals(Kind.CONNECTION, error.kind());
        assertEquals(List.of("setAutoCommit", "rollback", "close"), calls);
    }

    @Test
    void 롤백에서_예상하지_못한_예외가_나도_연결을_닫고_예외를_던지지_않는다() throws Exception {
        List<String> calls = new ArrayList<>();
        Connection real = intercept("없음", calls);
        Connection broken = (Connection) Proxy.newProxyInstance(JdbcOrderStoreTest.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("rollback")) {
                        throw new IllegalStateException("드라이버 오류");
                    }
                    return method.invoke(real, args);
                });

        JdbcOrderStore.using(broken, "MY-KEY").close();

        assertTrue(calls.contains("close"));
    }

    @Test
    void 연결을_닫지_못해도_예외를_던지지_않는다() throws Exception {
        List<String> calls = new ArrayList<>();
        JdbcOrderStore.using(intercept("close", calls), "MY-KEY").close();

        assertTrue(calls.contains("close"));
    }

    /** 실제로 실행한 뒤 failing 메서드만 연결이 끊긴 것처럼 예외를 던진다. */
    private static Connection intercept(String failing, List<String> calls) throws SQLException {
        Connection real = DriverManager.getConnection(DB.url(), DB.user(), DB.password());
        return (Connection) Proxy.newProxyInstance(JdbcOrderStoreTest.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    calls.add(method.getName());
                    try {
                        Object result = method.invoke(real, args);
                        if (method.getName().equals(failing)) {
                            throw new SQLException("연결 끊김", "08006");
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private int count(String condition) throws SQLException {
        String sql = "SELECT COUNT(*) FROM ORDER_TB WHERE APPLICANT_KEY = 'MY-KEY' AND " + condition;
        try (PreparedStatement statement = kept.prepareStatement(sql); ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
