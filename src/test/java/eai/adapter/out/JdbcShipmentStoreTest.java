package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.ShipmentStore.InsertResult;
import eai.flow.StoreException;
import eai.flow.StoreException.Kind;
import eai.local.LocalTables;
import eai.model.Shipment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcShipmentStoreTest {

    private static final AppConfig.Database DB =
            new AppConfig.Database("jdbc:h2:mem:shipment-store;MODE=Oracle", "tester", "test-password");
    private static final Shipment SHIPMENT = new Shipment("A001", "A001", "I1", "서울");

    /** 메모리 DB는 연결이 하나도 없으면 사라진다. */
    private Connection kept;
    private JdbcShipmentStore mine;

    @BeforeEach
    void open() throws Exception {
        kept = LocalTables.openShipments(DB);
        mine = JdbcShipmentStore.open(DB, LocalTables.TIMEOUTS, "MY-KEY");
    }

    @AfterEach
    void close() throws Exception {
        mine.close();
        kept.close();
    }

    @Test
    void 내용까지_같은_배송이_있으면_이미_저장된_것으로_본다() throws Exception {
        assertEquals(InsertResult.SAVED, mine.insert(SHIPMENT));
        assertEquals(InsertResult.ALREADY_SAVED, mine.insert(SHIPMENT));
        assertEquals(1, count());
    }

    @Test
    void 내용이_다르면_다른_컬럼의_이름만_알린다() throws Exception {
        mine.insert(SHIPMENT);

        StoreException error = assertThrows(StoreException.class,
                () -> mine.insert(new Shipment("A001", "A001", "I2", "부산")));

        assertEquals(Kind.DUPLICATE_KEY, error.kind());
        assertTrue(error.getMessage().contains("ITEM_ID, ADDRESS"), error.getMessage());
        assertFalse(error.getMessage().contains("서울") || error.getMessage().contains("부산"), error.getMessage());
    }

    /** 다른 프로그램이 저장한 행에는 빈 값이 있을 수 있다. */
    @Test
    void 저장된_배송에_빈_값이_있어도_다른_것으로_본다() throws Exception {
        try (PreparedStatement statement = kept.prepareStatement(
                "INSERT INTO SHIPMENT_TB (SHIPMENT_ID, APPLICANT_KEY) VALUES ('A001', 'MY-KEY')")) {
            statement.executeUpdate();
        }

        StoreException error = assertThrows(StoreException.class, () -> mine.insert(SHIPMENT));

        assertEquals(Kind.DUPLICATE_KEY, error.kind());
        assertTrue(error.getMessage().contains("ORDER_ID, ITEM_ID, ADDRESS"), error.getMessage());
    }

    @Test
    void 저장_오류_뒤에도_같은_연결로_다음_배송을_저장한다() throws Exception {
        StoreException error = assertThrows(StoreException.class,
                () -> mine.insert(new Shipment("wrong-id", "A001", "I1", "서울")));

        assertEquals(Kind.OTHER, error.kind());
        assertFalse(error.getMessage().contains("서울") || error.getMessage().contains("INSERT"), error.getMessage());
        assertEquals(InsertResult.SAVED, mine.insert(SHIPMENT));
    }

    @Test
    void 커밋하다_오류가_나면_실패가_아니라_알_수_없음이다() throws Exception {
        Connection real = DriverManager.getConnection(DB.url(), DB.user(), DB.password());
        Connection broken = (Connection) Proxy.newProxyInstance(JdbcShipmentStoreTest.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(real, args);
                        if (method.getName().equals("commit")) {
                            throw new SQLException("연결 끊김", "08006");
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        try (JdbcShipmentStore store = JdbcShipmentStore.using(broken, "MY-KEY")) {
            assertEquals(Kind.COMMIT_UNKNOWN, assertThrows(StoreException.class, () -> store.insert(SHIPMENT)).kind());
        }
        assertEquals(InsertResult.ALREADY_SAVED, mine.insert(SHIPMENT));
    }

    // Oracle 드라이버. 이 컴퓨터의 소켓에만 접속한다.

    /** 접속은 받지만 아무 응답도 하지 않는 DB. 접속 제한만으로는 끝나지 않고 응답 제한이 있어야 끝난다. */
    @Test
    void 응답하지_않는_Oracle은_시간_제한_뒤에_CONNECTION으로_끝난다() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            StoreException error = assertTimeoutPreemptively(Duration.ofSeconds(20),
                    () -> assertThrows(StoreException.class, () -> openOracle(silent.getLocalPort())));

            assertEquals(Kind.CONNECTION, error.kind());
        }
    }

    /** Oracle 드라이버는 이때 접속 오류를 뜻하는 SQLState 08을 쓰지 않는다. */
    @Test
    void Oracle_포트가_닫혀_있어도_CONNECTION이고_주소를_남기지_않는다() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }

        StoreException error = assertThrows(StoreException.class, () -> openOracle(closedPort));

        assertEquals(Kind.CONNECTION, error.kind());
        assertFalse(error.getMessage().contains("127.0.0.1"), error.getMessage());
    }

    private static void openOracle(int port) throws StoreException {
        JdbcShipmentStore.open(
                new AppConfig.Database("jdbc:oracle:thin:@//127.0.0.1:" + port + "/none", "tester", "test-password"),
                new AppConfig.Timeouts(Duration.ofSeconds(1), Duration.ofSeconds(1)), "MY-KEY").close();
    }

    private int count() throws SQLException {
        try (PreparedStatement statement = kept.prepareStatement(
                "SELECT COUNT(*) FROM SHIPMENT_TB WHERE APPLICANT_KEY = 'MY-KEY'");
             ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
