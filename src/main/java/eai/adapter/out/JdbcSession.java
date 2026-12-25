package eai.adapter.out;

import eai.config.AppConfig;
import eai.flow.StoreException;
import eai.flow.StoreException.Kind;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.Properties;
import java.util.logging.Logger;

/** DB 연결 하나. 시간 제한, 커밋, 오류 구분처럼 주문 DB와 운송 DB에서 똑같아야 하는 처리를 모았다. */
final class JdbcSession implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(JdbcSession.class.getName());

    private static final String H2_DUPLICATE_KEY = "23505";
    private static final int ORACLE_DUPLICATE_KEY = 1;

    private final String dbName;
    private final Connection connection;

    private JdbcSession(String dbName, Connection connection) {
        this.dbName = dbName;
        this.connection = connection;
    }

    static JdbcSession open(String dbName, AppConfig.Database db, AppConfig.Timeouts timeouts) throws StoreException {
        Properties properties = new Properties();
        properties.setProperty("user", db.user());
        properties.setProperty("password", db.password());
        // H2는 모르는 속성이 있으면 접속을 거부한다.
        if (db.url().startsWith("jdbc:oracle:")) {
            // 접속 제한은 TCP 연결까지만 적용된다. 연결만 받고 답하지 않는 DB는 응답 제한이 있어야 끝난다.
            properties.setProperty("oracle.net.CONNECT_TIMEOUT", String.valueOf(timeouts.connect().toMillis()));
            properties.setProperty("oracle.jdbc.ReadTimeout", String.valueOf(timeouts.response().toMillis()));
        }
        Connection connection;
        try {
            connection = DriverManager.getConnection(db.url(), properties);
        } catch (SQLException e) {
            // Oracle은 포트가 닫혀 있어도 SQLState 08을 쓰지 않는다. 여기서 난 오류는 코드와 관계없이 접속 실패다.
            throw new StoreException(Kind.CONNECTION, dbName + "에 접속할 수 없습니다. " + codes(e));
        }
        return using(dbName, connection);
    }

    static JdbcSession using(String dbName, Connection connection) throws StoreException {
        JdbcSession session = new JdbcSession(dbName, connection);
        try {
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            // 부른 쪽은 저장소를 받지 못해 닫을 수 없다. 여기서 닫지 않으면 DB 연결이 쌓인다.
            session.close();
            throw failure(dbName + " 연결을 준비할 수 없습니다.", e);
        }
        return session;
    }

    PreparedStatement prepare(String sql) throws SQLException {
        return connection.prepareStatement(sql);
    }

    void commit() throws StoreException {
        try {
            connection.commit();
        } catch (SQLException e) {
            // 커밋이 끝난 뒤 응답만 못 받았을 수 있어 실패라고 말할 수 없다.
            throw new StoreException(Kind.COMMIT_UNKNOWN, dbName + "에 커밋하다 오류가 났습니다. " + codes(e));
        }
    }

    void rollback() {
        try {
            connection.rollback();
        } catch (SQLException e) {
            // 연결이 끊기면 롤백도 실패한다. 이때는 DB가 스스로 롤백한다.
            LOG.warning(dbName + "를 롤백하지 못했습니다. " + codes(e));
        }
    }

    /** 어떤 예외도 던지지 않는다. */
    @Override
    public void close() {
        // Oracle은 커밋하지 않고 연결을 닫으면 자동으로 커밋한다. 저장하다 만 데이터가 남지 않게 먼저 롤백한다.
        try (connection) {
            connection.rollback();
        } catch (SQLException | RuntimeException e) {
            LOG.warning(dbName + " 연결을 정리하지 못했습니다. " + describe(e));
        }
    }

    static StoreException failure(String message, SQLException e) {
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
