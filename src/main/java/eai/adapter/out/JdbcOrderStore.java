package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.OrderStore;
import eai.flow.StoreException;
import eai.flow.StoreException.Kind;
import eai.model.Order;
import eai.model.OrderContent;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

/** 주문 DB의 ORDER_TB를 읽고 쓴다. 연결 하나를 닫을 때까지 쓴다. */
public final class JdbcOrderStore implements OrderStore {

    private static final Logger LOG = Logger.getLogger(JdbcOrderStore.class.getName());

    private static final String H2_DUPLICATE_KEY = "23505";
    private static final int ORACLE_DUPLICATE_KEY = 1;

    private static final String FIND_LAST_ID = "SELECT MAX(ORDER_ID) FROM ORDER_TB WHERE APPLICANT_KEY = ?";

    private static final String FIND_BY_ID_RANGE = """
            SELECT ORDER_ID, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE
            FROM ORDER_TB WHERE APPLICANT_KEY = ? AND ORDER_ID BETWEEN ? AND ? ORDER BY ORDER_ID
            """;

    // CREATE_TIME을 넣으면 DB의 기본값이 적용되지 않는다.
    private static final String INSERT = """
            INSERT INTO ORDER_TB
              (ORDER_ID, APPLICANT_KEY, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE, STATUS)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED')
            """;

    private final Connection connection;
    private final String applicantKey;

    private JdbcOrderStore(Connection connection, String applicantKey) {
        this.connection = connection;
        this.applicantKey = applicantKey;
    }

    public static JdbcOrderStore open(AppConfig.Database db, String applicantKey) throws StoreException {
        Connection connection;
        try {
            connection = DriverManager.getConnection(db.url(), db.user(), db.password());
        } catch (SQLException e) {
            throw failure("주문 DB에 접속할 수 없습니다.", e);
        }
        return using(connection, applicantKey);
    }

    static JdbcOrderStore using(Connection connection, String applicantKey) throws StoreException {
        try {
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            // 부른 쪽은 저장소를 받지 못해 닫을 수 없다. 여기서 닫지 않으면 DB 연결이 쌓인다.
            new JdbcOrderStore(connection, applicantKey).close();
            throw failure("주문 DB 연결을 준비할 수 없습니다.", e);
        }
        return new JdbcOrderStore(connection, applicantKey);
    }

    @Override
    public Optional<String> findLastOrderId() throws StoreException {
        try (PreparedStatement statement = connection.prepareStatement(FIND_LAST_ID)) {
            statement.setString(1, applicantKey);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return Optional.ofNullable(rows.getString(1));
            }
        } catch (SQLException e) {
            throw failure("마지막 주문 번호를 조회할 수 없습니다.", e);
        }
    }

    @Override
    public List<Order> findByIdRange(String firstOrderId, String lastOrderId) throws StoreException {
        try (PreparedStatement statement = connection.prepareStatement(FIND_BY_ID_RANGE)) {
            statement.setString(1, applicantKey);
            statement.setString(2, firstOrderId);
            statement.setString(3, lastOrderId);
            List<Order> orders = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    orders.add(new Order(rows.getString("ORDER_ID"), new OrderContent(
                            rows.getString("USER_ID"), rows.getString("ITEM_ID"),
                            rows.getString("NAME"), rows.getString("ADDRESS"),
                            rows.getString("ITEM_NAME"), rows.getString("PRICE"))));
                }
            }
            return orders;
        } catch (SQLException e) {
            throw failure("주문을 조회할 수 없습니다.", e);
        }
    }

    @Override
    public void insertAll(List<Order> orders) throws StoreException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT)) {
            for (Order order : orders) {
                OrderContent content = order.content();
                statement.setString(1, order.orderId());
                statement.setString(2, applicantKey);
                statement.setString(3, content.userId());
                statement.setString(4, content.itemId());
                statement.setString(5, content.name());
                statement.setString(6, content.address());
                statement.setString(7, content.itemName());
                statement.setString(8, content.price());
                statement.addBatch();
            }
            statement.executeBatch();
        } catch (SQLException e) {
            rollback();
            throw failure("주문을 저장할 수 없습니다.", e);
        }
        try {
            connection.commit();
        } catch (SQLException e) {
            // 커밋이 끝난 뒤 응답만 못 받았을 수 있어 실패라고 말할 수 없다.
            throw new StoreException(Kind.COMMIT_UNKNOWN, "주문 저장을 커밋하다 오류가 났습니다. " + codes(e));
        }
    }

    @Override
    public void close() {
        // Oracle은 커밋하지 않고 연결을 닫으면 자동으로 커밋한다. 저장하다 만 주문이 남지 않게 먼저 롤백한다.
        try (connection) {
            connection.rollback();
        } catch (SQLException | RuntimeException e) {
            LOG.warning("주문 DB 연결을 정리하지 못했습니다. " + describe(e));
        }
    }

    private void rollback() {
        try {
            connection.rollback();
        } catch (SQLException e) {
            // 연결이 끊기면 롤백도 실패한다. 이때는 DB가 스스로 롤백한다.
            LOG.warning("주문 DB를 롤백하지 못했습니다. " + codes(e));
        }
    }

    private static StoreException failure(String message, SQLException e) {
        return new StoreException(kindOf(e), message + " " + codes(e));
    }

    private static Kind kindOf(SQLException e) {
        if (H2_DUPLICATE_KEY.equals(e.getSQLState()) || e.getErrorCode() == ORACLE_DUPLICATE_KEY) {
            return Kind.DUPLICATE_KEY;
        }
        boolean disconnected = e instanceof SQLRecoverableException
                || e instanceof SQLNonTransientConnectionException
                || e instanceof SQLTransientConnectionException
                || (e.getSQLState() != null && e.getSQLState().startsWith("08"));
        return disconnected ? Kind.CONNECTION : Kind.OTHER;
    }

    private static String describe(Exception e) {
        return e instanceof SQLException sql ? codes(sql) : e.getClass().getName();
    }

    /** 드라이버의 메시지에는 저장하려던 값이 들어갈 수 있어 코드만 옮긴다. */
    private static String codes(SQLException e) {
        return "(SQLState " + e.getSQLState() + ", 오류 코드 " + e.getErrorCode() + ")";
    }
}
