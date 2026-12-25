package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.ShipmentStore;
import eai.flow.StoreException;
import eai.flow.StoreException.Kind;
import eai.model.Shipment;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** 운송 DB의 SHIPMENT_TB에 쓴다. 연결 하나를 닫을 때까지 쓴다. */
public final class JdbcShipmentStore implements ShipmentStore {

    private static final String DB_NAME = "운송 DB";

    // CREATE_DATE를 넣으면 DB의 기본값이 적용되지 않는다.
    private static final String INSERT = """
            INSERT INTO SHIPMENT_TB (SHIPMENT_ID, APPLICANT_KEY, ORDER_ID, ITEM_ID, ADDRESS)
            VALUES (?, ?, ?, ?, ?)
            """;

    private static final String FIND_BY_ID =
            "SELECT ORDER_ID, ITEM_ID, ADDRESS FROM SHIPMENT_TB WHERE SHIPMENT_ID = ? AND APPLICANT_KEY = ?";

    private final JdbcSession session;
    private final String applicantKey;

    private JdbcShipmentStore(JdbcSession session, String applicantKey) {
        this.session = session;
        this.applicantKey = applicantKey;
    }

    public static JdbcShipmentStore open(AppConfig.Database db, AppConfig.Timeouts timeouts, String applicantKey)
            throws StoreException {
        return new JdbcShipmentStore(JdbcSession.open(DB_NAME, db, timeouts), applicantKey);
    }

    static JdbcShipmentStore using(Connection connection, String applicantKey) throws StoreException {
        return new JdbcShipmentStore(JdbcSession.using(DB_NAME, connection), applicantKey);
    }

    @Override
    public InsertResult insert(Shipment shipment) throws StoreException {
        // 먼저 조회하지 않고 저장부터 한다. 조회와 저장 사이에 다른 실행이 저장할 수 있어 PK에 맡긴다.
        try (PreparedStatement statement = session.prepare(INSERT)) {
            statement.setString(1, shipment.shipmentId());
            statement.setString(2, applicantKey);
            statement.setString(3, shipment.orderId());
            statement.setString(4, shipment.itemId());
            statement.setString(5, shipment.address());
            statement.executeUpdate();
        } catch (SQLException e) {
            session.rollback();
            StoreException failure = JdbcSession.failure("배송을 저장할 수 없습니다.", e);
            if (failure.kind() != Kind.DUPLICATE_KEY) {
                throw failure;
            }
            requireSameAsSaved(shipment);
            return InsertResult.ALREADY_SAVED;
        }
        session.commit();
        return InsertResult.SAVED;
    }

    private void requireSameAsSaved(Shipment shipment) throws StoreException {
        try (PreparedStatement statement = session.prepare(FIND_BY_ID)) {
            statement.setString(1, shipment.shipmentId());
            statement.setString(2, applicantKey);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new StoreException(Kind.OTHER, "PK가 중복인데 저장된 배송을 찾을 수 없습니다.");
                }
                Shipment saved = new Shipment(shipment.shipmentId(),
                        rows.getString("ORDER_ID"), rows.getString("ITEM_ID"), rows.getString("ADDRESS"));
                List<String> differentColumns = shipment.differentColumns(saved);
                if (!differentColumns.isEmpty()) {
                    throw new StoreException(Kind.DUPLICATE_KEY,
                            "같은 배송 ID에 내용이 다른 배송이 있습니다. 다른 컬럼: " + String.join(", ", differentColumns));
                }
            }
        } catch (SQLException e) {
            throw JdbcSession.failure("이미 저장된 배송을 조회할 수 없습니다.", e);
        }
    }

    @Override
    public void close() {
        session.close();
    }
}
