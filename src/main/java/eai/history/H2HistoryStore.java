package eai.history;

import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 로컬 H2 파일에 이력을 저장한다. */
public final class H2HistoryStore implements HistoryStore, AutoCloseable {

    private static final int REF_VALUE_LENGTH = 200;
    private static final int MESSAGE_LENGTH = 500;
    private static final int H2_ALREADY_OPEN = 90020;

    private static final List<String> SCHEMA = List.of(
            """
            CREATE TABLE IF NOT EXISTS INTERFACE_HISTORY (
                HISTORY_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                TX_ID      VARCHAR(36)  NOT NULL,
                IF_ID      VARCHAR(5)   NOT NULL,
                ORDER_ID   VARCHAR(100),
                STEP       VARCHAR(20)  NOT NULL,
                RESULT     VARCHAR(10)  NOT NULL,
                REF_VALUE  VARCHAR(200),
                MESSAGE    VARCHAR(500),
                CREATED_AT TIMESTAMP    NOT NULL
            )
            """,
            "CREATE INDEX IF NOT EXISTS IX_HISTORY_ORDER  ON INTERFACE_HISTORY (ORDER_ID, CREATED_AT)",
            "CREATE INDEX IF NOT EXISTS IX_HISTORY_RESULT ON INTERFACE_HISTORY (RESULT, CREATED_AT)",
            "CREATE INDEX IF NOT EXISTS IX_HISTORY_REF    ON INTERFACE_HISTORY (REF_VALUE)",
            "CREATE INDEX IF NOT EXISTS IX_HISTORY_TX     ON INTERFACE_HISTORY (TX_ID)");

    private static final String INSERT = """
            INSERT INTO INTERFACE_HISTORY
              (TX_ID, IF_ID, ORDER_ID, STEP, RESULT, REF_VALUE, MESSAGE, CREATED_AT)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    // 해시는 RECEIVE 기록에만 있다. 같은 TX_ID의 SAVE_ORDER 기록을 붙여 그 요청의 결과를 본다.
    private static final String FIND_REQUESTS = """
            SELECT R.TX_ID, R.RESULT AS RECEIVE_RESULT, S.RESULT AS SAVE_RESULT
            FROM INTERFACE_HISTORY R
            LEFT JOIN INTERFACE_HISTORY S ON S.TX_ID = R.TX_ID AND S.STEP = 'SAVE_ORDER'
            WHERE R.REF_VALUE = ? AND R.STEP = 'RECEIVE'
            ORDER BY R.HISTORY_ID
            """;

    private static final String FLUSH_TO_DISK = "CHECKPOINT SYNC";

    private static final String SELECT = """
            SELECT TX_ID, STEP, RESULT, ORDER_ID, REF_VALUE, MESSAGE, CREATED_AT
            FROM INTERFACE_HISTORY
            """;
    private static final String FIND_BY_ORDER = SELECT + "WHERE ORDER_ID = ? ORDER BY HISTORY_ID";
    private static final String FIND_BY_RESULT = SELECT
            + "WHERE RESULT = ? AND CREATED_AT >= ? AND CREATED_AT < ? ORDER BY HISTORY_ID";

    private final String url;
    private final Connection fileLock;

    private H2HistoryStore(String url, Connection fileLock) {
        this.url = url;
        this.fileLock = fileLock;
    }

    /** 파일을 열고 테이블을 준비한다. 다른 프로그램이 같은 파일을 쓰고 있으면 실패한다. */
    public static H2HistoryStore open(Path file) throws HistoryException {
        // H2는 상대 경로를 거부한다.
        // DB_CLOSE_ON_EXIT=FALSE: 종료 신호를 받아도 처리 중인 작업이 이력을 남길 때까지 닫지 않는다.
        String url = "jdbc:h2:file:" + file.toAbsolutePath() + ";DB_CLOSE_ON_EXIT=FALSE";
        Connection connection;
        try {
            connection = DriverManager.getConnection(url);
        } catch (SQLException e) {
            throw new HistoryException(e.getErrorCode() == H2_ALREADY_OPEN
                    ? "이력 DB를 다른 프로그램이 쓰고 있습니다. 이미 실행 중인지 확인하세요."
                    : "이력 DB를 열 수 없습니다.", e);
        }
        try {
            for (String sql : SCHEMA) {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.execute();
                }
            }
        } catch (SQLException e) {
            HistoryException failure = new HistoryException("이력 테이블을 준비할 수 없습니다.", e);
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
        // 마지막 연결이 닫히면 H2가 파일 잠금을 푼다. 두 번째 프로그램이 끼어들지 못하게 하나를 계속 열어 둔다.
        return new H2HistoryStore(url, connection);
    }

    @Override
    public void record(HistoryEntry entry) throws HistoryException {
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement statement = connection.prepareStatement(INSERT);
             PreparedStatement flush = connection.prepareStatement(FLUSH_TO_DISK)) {
            statement.setString(1, entry.txId());
            statement.setString(2, entry.step().ifId());
            statement.setString(3, entry.orderId());
            statement.setString(4, entry.step().name());
            statement.setString(5, entry.result().name());
            statement.setString(6, cut(entry.refValue(), REF_VALUE_LENGTH));
            statement.setString(7, cut(entry.message(), MESSAGE_LENGTH));
            statement.setObject(8, entry.createdAt());
            statement.executeUpdate();
            // H2는 커밋한 내용을 늦게 쓴다. 그 사이에 멈추면 시작 기록이 사라져 재전송을 막지 못한다.
            flush.execute();
        } catch (SQLException e) {
            throw new HistoryException("이력을 저장할 수 없습니다.", e);
        }
    }

    @Override
    public RequestState findRequestState(String bodyHash) throws HistoryException {
        String completed = null;
        String unknown = null;
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement statement = connection.prepareStatement(FIND_REQUESTS)) {
            statement.setString(1, bodyHash);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String txId = rows.getString("TX_ID");
                    boolean received = Result.valueOf(rows.getString("RECEIVE_RESULT")) == Result.SUCCESS;
                    String saved = rows.getString("SAVE_RESULT");
                    if (Result.SUCCESS.name().equals(saved)) {
                        completed = txId;
                    } else if (received && !Result.FAIL.name().equals(saved)) {
                        // 결과가 UNKNOWN이거나, 시작 기록만 남기고 멈춘 요청이다. 409로 막은 요청(SKIP)은 여기 오지 않는다.
                        unknown = txId;
                    }
                }
            }
        } catch (SQLException e) {
            throw new HistoryException("이력을 조회할 수 없습니다.", e);
        }
        if (completed != null) {
            return new RequestState(RequestState.Status.COMPLETED, completed);
        }
        if (unknown != null) {
            return new RequestState(RequestState.Status.UNKNOWN, unknown);
        }
        return new RequestState(RequestState.Status.NEW, null);
    }

    @Override
    public List<HistoryEntry> findByOrderId(String orderId) throws HistoryException {
        return find(FIND_BY_ORDER, orderId);
    }

    @Override
    public List<HistoryEntry> findByResult(Result result, LocalDate date) throws HistoryException {
        return find(FIND_BY_RESULT, result.name(), date.atStartOfDay(), date.plusDays(1).atStartOfDay());
    }

    @Override
    public void close() throws HistoryException {
        try {
            fileLock.close();
        } catch (SQLException e) {
            throw new HistoryException("이력 DB를 닫을 수 없습니다.", e);
        }
    }

    private List<HistoryEntry> find(String sql, Object... parameters) throws HistoryException {
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            List<HistoryEntry> entries = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    entries.add(new HistoryEntry(
                            rows.getString("TX_ID"),
                            Step.valueOf(rows.getString("STEP")),
                            Result.valueOf(rows.getString("RESULT")),
                            rows.getString("ORDER_ID"),
                            rows.getString("REF_VALUE"),
                            rows.getString("MESSAGE"),
                            rows.getObject("CREATED_AT", LocalDateTime.class)));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new HistoryException("이력을 조회할 수 없습니다.", e);
        }
    }

    /** 제외된 상품의 ID처럼 길이를 믿을 수 없는 값 때문에 이력 저장이 실패하지 않게 한다. */
    private static String cut(String value, int maxLength) {
        return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
