package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.OrderStore;
import eai.flow.StoreException;
import eai.model.Order;
import eai.model.OrderContent;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 주문 DB의 ORDER_TB를 읽고 쓴다. 연결 하나를 닫을 때까지 쓴다. */
public final class JdbcOrderStore implements OrderStore {

    private static final String DB_NAME = "주문 DB";

    private static final String FIND_LAST_ID = "SELECT MAX(ORDER_ID) FROM ORDER_TB WHERE APPLICANT_KEY = ?";

    private static final String SELECT_MINE = """
            SELECT ORDER_ID, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE
            FROM ORDER_TB WHERE APPLICANT_KEY = ?
            """;
    private static final String FIND_BY_ID_RANGE = SELECT_MINE + "AND ORDER_ID BETWEEN ? AND ? ORDER BY ORDER_ID";
    private static final String FIND_RECEIVED = SELECT_MINE + "AND STATUS = 'RECEIVED' ORDER BY ORDER_ID";

    private static final String FIND_ALL = """
            SELECT ORDER_ID, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE, CREATE_TIME
            FROM ORDER_TB WHERE APPLICANT_KEY = ? ORDER BY ORDER_ID
            """;

    // CREATE_TIME을 넣으면 DB의 기본값이 적용되지 않는다.
    private static final String INSERT = """
            INSERT INTO ORDER_TB
              (ORDER_ID, APPLICANT_KEY, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE, STATUS)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED')
            """;

    private static final String MARK_SHIPPED = """
            UPDATE ORDER_TB SET STATUS = 'SHIPPED'
            WHERE ORDER_ID = ? AND APPLICANT_KEY = ? AND STATUS = 'RECEIVED'
            """;

    private final JdbcSession session;
    private final String applicantKey;

    private JdbcOrderStore(JdbcSession session, String applicantKey) {
        this.session = session;
        this.applicantKey = applicantKey;
    }

    public static JdbcOrderStore open(AppConfig.Database db, AppConfig.Timeouts timeouts, String applicantKey)
            throws StoreException {
        return new JdbcOrderStore(JdbcSession.open(DB_NAME, db, timeouts), applicantKey);
    }

    static JdbcOrderStore using(Connection connection, String applicantKey) throws StoreException {
        return new JdbcOrderStore(JdbcSession.using(DB_NAME, connection), applicantKey);
    }

    @Override
    public Optional<String> findLastOrderId() throws StoreException {
        try (PreparedStatement statement = session.prepare(FIND_LAST_ID)) {
            statement.setString(1, applicantKey);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return Optional.ofNullable(rows.getString(1));
            }
        } catch (SQLException e) {
            throw JdbcSession.failure("마지막 주문 번호를 조회할 수 없습니다.", e);
        }
    }

    @Override
    public List<Order> findByIdRange(String firstOrderId, String lastOrderId) throws StoreException {
        return find(FIND_BY_ID_RANGE, applicantKey, firstOrderId, lastOrderId);
    }

    @Override
    public List<Order> findReceived() throws StoreException {
        return find(FIND_RECEIVED, applicantKey);
    }

    private List<Order> find(String sql, String... parameters) throws StoreException {
        try (PreparedStatement statement = session.prepare(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            List<Order> orders = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    orders.add(new Order(rows.getString("ORDER_ID"), content(rows)));
                }
            }
            return orders;
        } catch (SQLException e) {
            throw JdbcSession.failure("주문을 조회할 수 없습니다.", e);
        }
    }

    @Override
    public List<Order> findAll() throws StoreException {
        try (PreparedStatement statement = session.prepare(FIND_ALL)) {
            statement.setString(1, applicantKey);
            List<Order> orders = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    orders.add(new Order(rows.getString("ORDER_ID"), content(rows),
                            rows.getObject("CREATE_TIME", LocalDateTime.class)));
                }
            }
            return orders;
        } catch (SQLException e) {
            throw JdbcSession.failure("주문을 조회할 수 없습니다.", e);
        }
    }

    private static OrderContent content(ResultSet rows) throws SQLException {
        return new OrderContent(
                rows.getString("USER_ID"), rows.getString("ITEM_ID"),
                rows.getString("NAME"), rows.getString("ADDRESS"),
                rows.getString("ITEM_NAME"), rows.getString("PRICE"));
    }

    @Override
    public void insertAll(List<Order> orders) throws StoreException {
        try (PreparedStatement statement = session.prepare(INSERT)) {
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
            session.rollback();
            throw JdbcSession.failure("주문을 저장할 수 없습니다.", e);
        }
        session.commit();
    }

    @Override
    public boolean markShipped(String orderId) throws StoreException {
        boolean changed;
        try (PreparedStatement statement = session.prepare(MARK_SHIPPED)) {
            statement.setString(1, orderId);
            statement.setString(2, applicantKey);
            changed = statement.executeUpdate() == 1;
        } catch (SQLException e) {
            session.rollback();
            throw JdbcSession.failure("주문 상태를 바꿀 수 없습니다.", e);
        }
        session.commit();
        return changed;
    }

    @Override
    public void close() {
        session.close();
    }
}
