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
import java.util.Optional;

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

    // 해시는 RECEIVE 기록에만 있어 TX_ID로 그 요청의 예약을 찾는다.
    // 예약한 범위는 본문이 다르면 겹치지 않으므로, 같은 범위의 성공 기록은 같은 본문의 것이다.
    private static final String FIND_LAST_RESERVATION = """
            SELECT V.TX_ID, V.REF_VALUE, EXISTS (
                SELECT 1 FROM INTERFACE_HISTORY S
                WHERE S.REF_VALUE = V.REF_VALUE AND S.STEP = 'SAVE_ORDER'
                  AND S.RESULT = 'SUCCESS' AND S.ORDER_ID IS NULL
            ) AS FINISHED
            FROM INTERFACE_HISTORY R
            JOIN INTERFACE_HISTORY V ON V.TX_ID = R.TX_ID AND V.STEP = 'RESERVE_ID'
            WHERE R.REF_VALUE = ? AND R.STEP = 'RECEIVE'
            ORDER BY V.HISTORY_ID DESC
            LIMIT 1
            """;

    // 범위는 길이가 같고 서로 겹치지 않아 문자열로 비교해도 가장 큰 범위에 마지막 번호가 있다.
    private static final String FIND_LAST_RANGE =
            "SELECT MAX(REF_VALUE) AS LAST_RANGE FROM INTERFACE_HISTORY WHERE STEP = 'RESERVE_ID'";

    private static final String FLUSH_TO_DISK = "CHECKPOINT SYNC";

    private static final String SELECT = """
            SELECT TX_ID, STEP, RESULT, ORDER_ID, REF_VALUE, MESSAGE, CREATED_AT
            FROM INTERFACE_HISTORY
            """;
    private static final String FIND_BY_ORDER = SELECT + "WHERE ORDER_ID = ? ORDER BY HISTORY_ID";
    private static final String FIND_BY_RESULT = SELECT
            + "WHERE RESULT = ? AND CREATED_AT >= ? AND CREATED_AT < ? ORDER BY HISTORY_ID";

    // 자기 결과를 남겼거나, 다른 요청이 같은 번호로 저장을 끝낸 예약은 뺀다.
    private static final String FIND_INTERRUPTED_RESERVATIONS = SELECT + """
            V WHERE V.STEP = 'RESERVE_ID' AND NOT EXISTS (
                SELECT 1 FROM INTERFACE_HISTORY S
                WHERE S.REF_VALUE = V.REF_VALUE AND S.STEP = 'SAVE_ORDER' AND S.ORDER_ID IS NULL
                  AND (S.TX_ID = V.TX_ID OR S.RESULT = 'SUCCESS')
            ) ORDER BY V.HISTORY_ID
            """;

    // 재시도마다 파일명이 다르므로 거래 ID와 파일명을 함께 본다.
    private static final String FIND_INTERRUPTED_UPLOADS = SELECT + """
            V WHERE V.STEP = 'CREATE_FILE' AND V.RESULT = 'SUCCESS' AND V.REF_VALUE IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM INTERFACE_HISTORY S
                WHERE S.TX_ID = V.TX_ID AND S.STEP = 'UPLOAD_FTP' AND S.REF_VALUE = V.REF_VALUE
            ) ORDER BY V.HISTORY_ID
            """;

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
        recordAll(List.of(entry));
    }

    @Override
    public void recordAll(List<HistoryEntry> entries) throws HistoryException {
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement statement = connection.prepareStatement(INSERT);
             PreparedStatement flush = connection.prepareStatement(FLUSH_TO_DISK)) {
            // 커밋하기 전에 실패하면 연결이 닫히면서 모두 취소된다.
            connection.setAutoCommit(false);
            for (HistoryEntry entry : entries) {
                statement.setString(1, entry.txId());
                statement.setString(2, entry.step().ifId());
                statement.setString(3, entry.orderId());
                statement.setString(4, entry.step().name());
                statement.setString(5, entry.result().name());
                statement.setString(6, cut(entry.refValue(), REF_VALUE_LENGTH));
                statement.setString(7, cut(entry.message(), MESSAGE_LENGTH));
                statement.setObject(8, entry.createdAt());
                statement.executeUpdate();
            }
            connection.commit();
            // H2는 커밋한 내용을 늦게 쓴다. 그 사이에 멈추면 번호 예약이 사라져 같은 번호로 다시 저장할 수 없다.
            flush.execute();
        } catch (SQLException e) {
            throw new HistoryException("이력을 저장할 수 없습니다.", e);
        }
    }

    /**
     * 번호를 예약한 뒤 결과를 남기지 못하고 멈춘 요청을 UNKNOWN으로 남기고 그 수를 돌려준다.
     * 처리 중인 요청까지 멈춘 것으로 보지 않도록 요청을 받기 전에 부른다.
     */
    public int recordInterruptedReservations() throws HistoryException {
        List<HistoryEntry> unknown = new ArrayList<>();
        for (HistoryEntry reserved : find(FIND_INTERRUPTED_RESERVATIONS)) {
            unknown.add(HistoryEntry.now(reserved.txId(), Step.SAVE_ORDER, Result.UNKNOWN, null, reserved.refValue(),
                    "번호를 예약한 뒤 결과를 남기지 못했습니다. 같은 XML을 다시 보내면 이어서 처리합니다."));
        }
        if (!unknown.isEmpty()) {
            recordAll(unknown);
        }
        return unknown.size();
    }

    /** 회계 파일을 올리다 결과를 남기지 못하고 멈춘 시도를 UNKNOWN으로 남기고 그 수를 돌려준다. 역시 요청을 받기 전에 부른다. */
    public int recordInterruptedUploads() throws HistoryException {
        List<HistoryEntry> unknown = new ArrayList<>();
        for (HistoryEntry created : find(FIND_INTERRUPTED_UPLOADS)) {
            unknown.add(HistoryEntry.now(created.txId(), Step.UPLOAD_FTP, Result.UNKNOWN, null, created.refValue(),
                    "파일을 올린 결과를 남기지 못했습니다. FTP에 이 파일이 있는지 확인하세요. " + created.message()));
        }
        if (!unknown.isEmpty()) {
            recordAll(unknown);
        }
        return unknown.size();
    }

    @Override
    public Optional<Reservation> findLastReservation(String bodyHash) throws HistoryException {
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement statement = connection.prepareStatement(FIND_LAST_RESERVATION)) {
            statement.setString(1, bodyHash);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next()
                        ? Optional.of(Reservation.of(
                                rows.getString("REF_VALUE"), rows.getBoolean("FINISHED"), rows.getString("TX_ID")))
                        : Optional.empty();
            }
        } catch (SQLException e) {
            throw new HistoryException("이력을 조회할 수 없습니다.", e);
        }
    }

    @Override
    public Optional<String> findLastReservedOrderId() throws HistoryException {
        try (Connection connection = DriverManager.getConnection(url);
             PreparedStatement statement = connection.prepareStatement(FIND_LAST_RANGE);
             ResultSet rows = statement.executeQuery()) {
            rows.next();
            return Optional.ofNullable(rows.getString("LAST_RANGE")).map(Reservation::lastOrderIdOf);
        } catch (SQLException e) {
            throw new HistoryException("이력을 조회할 수 없습니다.", e);
        }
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
