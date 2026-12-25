package eai.local;

import eai.config.AppConfig;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;

/** 제공 DB에서 확인한 구조로 로컬 테이블을 만든다. 정본은 docs/configuration.md에 있다. */
public final class LocalTables {

    /** 저장소를 여는 테스트가 함께 쓴다. H2에는 적용되지 않는다. */
    public static final AppConfig.Timeouts TIMEOUTS =
            new AppConfig.Timeouts(Duration.ofSeconds(10), Duration.ofSeconds(30));

    private static final String MEMORY_URL_PREFIX = "jdbc:h2:mem:";

    private static final String ORDER_TB = """
            CREATE TABLE IF NOT EXISTS ORDER_TB (
                ORDER_ID      VARCHAR2(100) NOT NULL,
                APPLICANT_KEY VARCHAR2(100) NOT NULL,
                USER_ID       VARCHAR2(100),
                ITEM_ID       VARCHAR2(100),
                NAME          VARCHAR2(100),
                ADDRESS       VARCHAR2(100),
                ITEM_NAME     VARCHAR2(100),
                PRICE         VARCHAR2(100),
                STATUS        VARCHAR2(100),
                CREATE_TIME   TIMESTAMP(6) DEFAULT SYSDATE,
                PRIMARY KEY (ORDER_ID, APPLICANT_KEY),
                CHECK (REGEXP_LIKE(ORDER_ID, '^[A-Z][0-9]{3}$'))
            )
            """;

    private static final String SHIPMENT_TB = """
            CREATE TABLE IF NOT EXISTS SHIPMENT_TB (
                SHIPMENT_ID   VARCHAR2(100) NOT NULL,
                APPLICANT_KEY VARCHAR2(100) NOT NULL,
                ORDER_ID      VARCHAR2(100),
                ITEM_ID       VARCHAR2(100),
                ADDRESS       VARCHAR2(100),
                CREATE_DATE   TIMESTAMP(6) DEFAULT SYSDATE,
                PRIMARY KEY (SHIPMENT_ID, APPLICANT_KEY),
                CHECK (REGEXP_LIKE(SHIPMENT_ID, '^[A-Z][0-9]{3}$'))
            )
            """;

    private LocalTables() {
    }

    public static Connection openOrders(AppConfig.Database db) throws SQLException {
        return open(db, ORDER_TB);
    }

    public static Connection openShipments(AppConfig.Database db) throws SQLException {
        return open(db, SHIPMENT_TB);
    }

    private static Connection open(AppConfig.Database db, String sql) throws SQLException {
        boolean inMemory = db.url().startsWith(MEMORY_URL_PREFIX);
        if (inMemory && db.url().split(";", 2)[0].equals(MEMORY_URL_PREFIX)) {
            throw new SQLException("로컬 메모리 DB URL에 이름을 지정하세요.");
        }

        Connection connection = DriverManager.getConnection(db.url(), db.user(), db.password());
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.execute();
            return connection;
        } catch (SQLException | RuntimeException failure) {
            try (connection) {
                throw failure;
            }
        }
    }
}
